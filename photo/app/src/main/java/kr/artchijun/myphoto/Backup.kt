package kr.artchijun.myphoto

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.PowerManager
import android.provider.MediaStore
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 자동 백업 — 안정성이 먼저:
 *   1) 휴대폰 사진·동영상마다 상태를 이 휴대폰의 작은 DB 에 적음 (기다림·완료·실패). 앱이 꺼져도 어디까지 했는지 안 잊음
 *   2) 새것부터 올림. 올리기 전 그 폴더에 같은 이름·크기가 이미 있으면 올리지 않고 '완료'로 (예전 시놀로지 포토 앱이 올린 것)
 *   3) 끊기면(망·서버) 그 자리에서 멈추고 나중에 이어서. 한 파일이 계속 실패해도 다른 파일은 계속
 *   4) 원본 그대로: 위치(GPS) 정보를 지우지 않음 (ACCESS_MEDIA_LOCATION + setRequireOriginal)
 *   올릴 곳: 공유 공간의 "/<기기 폴더>/<휴대폰 안 경로>"  예) /JUN PHONE/DCIM/Camera  (선택: 연/월 폴더 더하기)
 */
object Backup {
    const val WAIT = 0; const val DONE = 1; const val FAIL = 2
    /** 백업에서 뺌: 휴대폰에는 그대로 두고 올리지 않음 (다시 넣을 수 있음) */
    const val EXCLUDED = 3

    /** 올리던 중이라도 그만둘 파일 (백업에서 뺐거나 휴대폰에서 지움) — 일꾼이 보고 그 파일만 멈춤 */
    private val cancelKeys: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    fun exclude(ctx: Context, keys: Collection<Long>) {
        cancelKeys += keys
        val d = db(ctx); keys.forEach { d.execSQL("UPDATE media SET state=$EXCLUDED WHERE id=$it AND state<>$DONE") }
    }
    /** 다시 백업에 넣기 · 실패한 것 다시 시도 (고른 것만) */
    fun requeue(ctx: Context, keys: Collection<Long>) {
        cancelKeys -= keys.toSet()
        val d = db(ctx); keys.forEach { d.execSQL("UPDATE media SET state=$WAIT, tries=0 WHERE id=$it AND state<>$DONE") }
    }
    private const val MAX_TRIES = 6

    class Settings(ctx: Context) {
        private val pf = Prefs(ctx)
        var on: Boolean get() = pf.bool("bk_on", false); set(v) = pf.putBool("bk_on", v)
        /** 공유 공간 안 기기 폴더 이름 (예: JUN PHONE) */
        var root: String get() = pf.str("bk_root", ""); set(v) = pf.putStr("bk_root", v.trim().trim('/'))
        /** 올릴 휴대폰 폴더들: "DCIM/Camera/" = 그 폴더와 아래 하위 폴더 전부, "=DCIM/" = 그 폴더에 바로 있는 파일만, "=" = 맨 위 파일 */
        var buckets: Set<String> get() = pf.str("bk_buckets", "DCIM/Camera/").split('\n').filter { it.isNotEmpty() }.toSet()
            set(v) = pf.putStr("bk_buckets", v.joinToString("\n"))
        /** 휴대폰에서 사진을 다른 폴더로 옮기면 서버에 올라가 있던 사진도 같은 폴더로 옮김 (기기 폴더 아래에 있는 것만) */
        var followMoves: Boolean get() = pf.bool("bk_follow", true); set(v) = pf.putBool("bk_follow", v)
        var wifiOnly: Boolean get() = pf.bool("bk_wifi", true); set(v) = pf.putBool("bk_wifi", v)
        var chargingOnly: Boolean get() = pf.bool("bk_charge", false); set(v) = pf.putBool("bk_charge", v)
        var videos: Boolean get() = pf.bool("bk_video", true); set(v) = pf.putBool("bk_video", v)
        var byMonth: Boolean get() = pf.bool("bk_month", false); set(v) = pf.putBool("bk_month", v)
        var lastRun: Long get() = pf.long("bk_last", 0); set(v) = pf.putLong("bk_last", v)
        var lastOk: Long get() = pf.long("bk_lastok", 0); set(v) = pf.putLong("bk_lastok", v)
        var lastMsg: String get() = pf.str("bk_msg", ""); set(v) = pf.putStr("bk_msg", v)
        /** 한번에 몇 개씩 올릴지 (1~4) */
        var parallel: Int get() = pf.int("bk_par", 3).coerceIn(1, 4); set(v) = pf.putInt("bk_par", v.coerceIn(1, 4))
        /** [멈추기] 를 누르면 이때까지 자동 백업을 쉼 ([지금 백업] 을 누르면 바로 풀림) */
        var pausedUntil: Long get() = pf.long("bk_pause", 0); set(v) = pf.putLong("bk_pause", v)
        /** 올릴 것을 정하는 규칙 — 이것이 바뀌면 돌고 있던 백업도 바로 다시 셈 */
        val rules: String get() = listOf(root, buckets.sorted().joinToString(","), videos, byMonth).joinToString("|")
    }

    /** [멈추기]: 지금 도는 백업(앱에서 시작한 것이든 배경에서 저절로 시작한 것이든)을 바로 멈추고, 1시간 동안 자동 백업을 쉼 */
    @Volatile var stopAsked = false
    fun requestStop(ctx: Context) {
        stopAsked = true
        Settings(ctx).apply { pausedUntil = System.currentTimeMillis() + 3600_000L; lastMsg = "멈춤 — 1시간 뒤 자동 백업이 다시 시작됩니다 ([지금 백업]을 누르면 바로)" }
        log(ctx, "멈추기를 눌러 멈춤")
    }

    // ---------- DB ----------
    class Db(ctx: Context) : SQLiteOpenHelper(ctx, "backup.db", null, 5) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE media(id INTEGER PRIMARY KEY, video INTEGER, rel TEXT, name TEXT, size INTEGER, mtime INTEGER, taken INTEGER,
                state INTEGER DEFAULT 0, tries INTEGER DEFAULT 0, err TEXT, at INTEGER DEFAULT 0)""")
            db.execSQL("CREATE INDEX media_state ON media(state, taken)")
            db.execSQL("CREATE TABLE log(t INTEGER, msg TEXT)")
            onUpgrade(db, 1, 5)
        }
        // 2: 서버에서 확인한 자리 (공간 확보가 씀) — srv_folder: 공유 공간 폴더 번호, srv_at: 서버에 있음을 확인한 때
        override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) {
            if (o < 2) {
                db.execSQL("ALTER TABLE media ADD COLUMN srv_folder INTEGER DEFAULT 0"); db.execSQL("ALTER TABLE media ADD COLUMN srv_at INTEGER DEFAULT 0")
                db.execSQL("UPDATE media SET state=0 WHERE state=1")   // 예전 완료는 다음 백업 때 서버 자리를 다시 확인 (이미 있으면 올리지 않고 바로 완료)
            }
            // 3: 어떻게 끝났는지 (how: 1 올림 · 2 이미 있어 건너뜀) 와 서버 경로 — 백업 기록 화면이 보여 줌
            if (o < 3) { db.execSQL("ALTER TABLE media ADD COLUMN how INTEGER DEFAULT 0"); db.execSQL("ALTER TABLE media ADD COLUMN srv_path TEXT") }
            // 4: 휴대폰에서 다른 폴더로 옮긴 사진 — 서버의 사진도 같은 폴더로 따라 옮길 것 (follow: 0 아님 · 1~3 해 본 횟수)
            if (o < 4) db.execSQL("ALTER TABLE media ADD COLUMN follow INTEGER DEFAULT 0")
            // 5: 서버 자리가 휴대폰과 같다고 확인한 때의 표 ("기기 폴더|달 나누기|휴대폰 폴더") — 맞추기 때 바뀐 것만 다시 봄
            if (o < 5) { db.execSQL("ALTER TABLE media ADD COLUMN ok TEXT"); db.execSQL("CREATE INDEX IF NOT EXISTS media_name ON media(name)") }
        }
    }
    @Volatile private var db: Db? = null
    fun db(ctx: Context): SQLiteDatabase = (db ?: synchronized(this) { db ?: Db(ctx.applicationContext).also { db = it } }).writableDatabase

    fun log(ctx: Context, msg: String) {
        val d = db(ctx)
        d.insert("log", null, ContentValues().apply { put("t", System.currentTimeMillis()); put("msg", msg) })
        d.execSQL("DELETE FROM log WHERE rowid NOT IN (SELECT rowid FROM log ORDER BY t DESC LIMIT 300)")
    }
    fun recentLog(ctx: Context, n: Int = 60): List<Pair<Long, String>> =
        db(ctx).rawQuery("SELECT t, msg FROM log ORDER BY t DESC LIMIT $n", null).use { c -> List(c.count) { c.moveToNext(); c.getLong(0) to c.getString(1) } }

    class Counts(val waiting: Int, val done: Int, val failed: Int, val waitBytes: Long, val uploaded: Int = 0, val skipped: Int = 0)
    fun counts(ctx: Context): Counts = db(ctx).rawQuery(
        "SELECT SUM(state=0), SUM(state=1), SUM(state=2), SUM(CASE WHEN state=0 THEN size ELSE 0 END), SUM(state=1 AND how=1), SUM(state=1 AND how=2) FROM media", null).use { c ->
        c.moveToFirst(); Counts(c.getInt(0), c.getInt(1), c.getInt(2), c.getLong(3), c.getInt(4), c.getInt(5)) }

    /** 백업 기록 화면의 한 줄 */
    class Entry(val key: Long, val video: Boolean, val rel: String, val name: String, val size: Long, val taken: Long, val state: Int, val how: Int, val at: Long, val srvPath: String?, val err: String?, val folder: Long = 0) {
        fun toLocal() = Local(key, video, rel, name, size, taken, folder)
        val uri: Uri get() = ContentUris.withAppendedId(if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, key / 2)
    }
    /** state: 0 기다림(올릴 차례대로) · 1 완료(최근 것부터) · 2 실패 */
    fun entries(ctx: Context, state: Int, limit: Int = 3000): List<Entry> =
        db(ctx).rawQuery("SELECT id, video, rel, name, size, taken, state, how, at, srv_path, err, srv_folder FROM media WHERE state=$state ORDER BY " +
            (if (state == 0) "taken DESC" else "at DESC") + " LIMIT $limit", null).use { c ->
            List(c.count) { c.moveToNext(); Entry(c.getLong(0), c.getInt(1) == 1, c.getString(2) ?: "", c.getString(3) ?: "", c.getLong(4), c.getLong(5), c.getInt(6), c.getInt(7), c.getLong(8), c.getString(9), c.getString(10), c.getLong(11)) } }

    fun failures(ctx: Context): List<Pair<String, String>> =
        db(ctx).rawQuery("SELECT rel||name, err FROM media WHERE state=2 ORDER BY at DESC LIMIT 100", null).use { c -> List(c.count) { c.moveToNext(); c.getString(0) to (c.getString(1) ?: "") } }

    fun retryFailed(ctx: Context) { db(ctx).execSQL("UPDATE media SET state=0, tries=0 WHERE state=2") }

    // ---------- 휴대폰 사진 훑기 ----------
    /** 휴대폰 안 사진 폴더 목록 (RELATIVE_PATH → 장수) — 백업할 폴더 고르기용 */
    fun deviceBuckets(ctx: Context): List<Pair<String, Int>> {
        val m = HashMap<String, Int>()
        for (uri in listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI))
            ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)?.use { c ->
                while (c.moveToNext()) { val r = c.getString(0) ?: continue; m[r] = (m[r] ?: 0) + 1 } }
        return m.entries.sortedWith(compareBy({ !it.key.startsWith("DCIM/") }, { it.key })).map { it.key to it.value }
    }

    /** 고른 폴더 → MediaStore 조건 (하위 폴더 포함은 LIKE '경로%') */
    fun bucketWhere(buckets: Set<String>): Pair<String, Array<String>> {
        val rp = MediaStore.MediaColumns.RELATIVE_PATH
        val parts = ArrayList<String>(); val args = ArrayList<String>()
        for (b in buckets) when {
            b == "=" -> parts += "($rp IS NULL OR $rp='' OR $rp='/')"
            b.startsWith("=") -> { parts += "$rp=?"; args += b.removePrefix("=") }
            else -> { parts += "$rp LIKE ? ESCAPE '\\'"; args += b.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%" }
        }
        return parts.joinToString(" OR ") to args.toTypedArray()
    }

    /** 고른 폴더의 사진을 DB 와 맞춤: 새것은 '기다림'으로, 바뀐 것은 다시 '기다림'으로, 사라진 것은 지움 */
    fun scan(ctx: Context): Int {
        val st = Settings(ctx)
        val d = db(ctx)
        val seen = HashSet<Long>()
        var added = 0
        val buckets = st.buckets
        if (buckets.isEmpty()) return 0
        val (where, args) = bucketWhere(buckets)
        val sources = arrayListOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI to 0)
        if (st.videos) sources += MediaStore.Video.Media.EXTERNAL_CONTENT_URI to 1
        d.beginTransaction()
        try {
            for ((uri, video) in sources) {
                ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.IS_PENDING),
                    "($where)", args, null)?.use { c ->
                    while (c.moveToNext()) {
                        if (c.getInt(6) == 1) continue   // 아직 쓰는 중인 파일
                        val id = c.getLong(0); val size = c.getLong(3); val mtime = c.getLong(4)
                        if (size <= 0) continue
                        val key = id * 2 + video   // 사진·동영상 번호가 겹치지 않게
                        seen += key
                        var curRel: String? = null
                        val cur = d.rawQuery("SELECT size, mtime, rel FROM media WHERE id=?", arrayOf(key.toString())).use { r -> if (r.moveToFirst()) { curRel = r.getString(2); r.getLong(0) to r.getLong(1) } else null }
                        // 휴대폰 안에서 다른 폴더로 옮긴 사진(자동 정리 등): 자리만 고쳐 적음 — 아직 안 올렸으면 새 자리의 폴더로 올라감
                        val rel = c.getString(1) ?: ""
                        if (cur != null && curRel != rel) d.update("media", ContentValues().apply { put("rel", rel); put("follow", 1) }, "id=?", arrayOf(key.toString()))
                        if (cur == null) {
                            d.insert("media", null, ContentValues().apply {
                                put("id", key); put("video", video); put("rel", c.getString(1) ?: ""); put("name", c.getString(2) ?: "$id")
                                put("size", size); put("mtime", mtime); put("taken", if (c.isNull(5)) mtime * 1000 else c.getLong(5))
                            }); added++
                        } else if (cur.first != size || cur.second != mtime) {
                            // 바뀐 파일은 다시 올림 (백업에서 뺀 것은 뺀 채로)
                            d.update("media", ContentValues().apply { put("size", size); put("mtime", mtime); put("tries", 0); put("srv_folder", 0); put("srv_at", 0) }, "id=?", arrayOf(key.toString()))
                            d.execSQL("UPDATE media SET state=$WAIT WHERE id=$key AND state<>$EXCLUDED")
                            added++
                        }
                    }
                }
            }
            // 고른 폴더에서 빠졌거나 휴대폰에서 지운 것은 목록에서 뺌 (NAS 의 것은 그대로)
            val all = d.rawQuery("SELECT id FROM media", null).use { c -> List(c.count) { c.moveToNext(); c.getLong(0) } }
            for (k in all) if (k !in seen) {
                // 휴대폰에 남은 같은 사진(이름·크기)은 다시 견주게 확인 표시를 지움 (중복이 풀렸을 수 있음)
                d.execSQL("UPDATE media SET ok=NULL WHERE id<>$k AND (name, size) IN (SELECT name, size FROM media WHERE id=$k)")
                d.delete("media", "id=?", arrayOf(k.toString()))
            }
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
        return added
    }

    // ---------- 조건 ----------
    fun netOk(ctx: Context, wifiOnly: Boolean): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        return !wifiOnly || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }
    fun charging(ctx: Context): Boolean = ctx.getSystemService(BatteryManager::class.java).isCharging
    /** 지금 백업할 수 있나 (아니면 이유) */
    fun blocker(ctx: Context): String? {
        val st = Settings(ctx)
        val pf = Prefs(ctx)
        return when {
            !pf.loggedIn -> "로그인이 필요합니다"
            st.root.isEmpty() -> "올릴 기기 폴더 이름을 정해 주세요"
            st.buckets.isEmpty() -> "백업할 휴대폰 폴더를 골라 주세요"
            !netOk(ctx, st.wifiOnly) -> if (st.wifiOnly) "와이파이를 기다리는 중" else "인터넷 연결을 기다리는 중"
            st.chargingOnly && !charging(ctx) -> "충전을 기다리는 중"
            st.pausedUntil > System.currentTimeMillis() -> "멈춤 — " + SimpleDateFormat("HH:mm", Locale.KOREA).format(Date(st.pausedUntil)) + "까지 쉼"
            else -> null
        }
    }

    // ---------- 올리기 ----------
    /** 지금 올리는 파일: done/total 번째, 이름, 보낸 바이트/크기, 휴대폰 번호(key), 휴대폰 폴더, 이 파일을 시작한 때(ms), 서버 폴더 */
    class Progress(val done: Int, val total: Int, val name: String, val bytes: Long, val size: Long,
                   val key: Long = 0, val rel: String = "", val started: Long = System.currentTimeMillis(), val target: String = "")
    private val runLock = Any()
    @Volatile var running = false; private set
    @Volatile var current: Progress? = null; private set
    /** 지금 올리고 있는 파일들 (한번에 여러 개) — 휴대폰 번호 → 진행 */
    private val actives = java.util.concurrent.ConcurrentHashMap<Long, Progress>()
    val active: List<Progress> get() = actives.values.sortedBy { it.started }

    private val ym = SimpleDateFormat("yyyy/MM", Locale.KOREA).apply { timeZone = TimeZone.getDefault() }
    private fun target(st: Settings, rel: String, taken: Long): String {
        var p = "/" + st.root + "/" + rel.trim('/')
        if (st.byMonth) p += "/" + ym.format(Date(taken))
        return p.trimEnd('/')
    }

    /** 이 휴대폰 파일이 백업되는 서버 폴더 경로 ("/JUN PHONE/DCIM/Camera") — 루트를 정하지 않았으면 null */
    fun dirOf(st: Settings, p: Library.Phone): String? = if (st.root.isEmpty()) null else target(st, p.rel, p.taken)

    private class Row(val key: Long, val video: Boolean, val rel: String, val name: String, val size: Long, val mtime: Long, val taken: Long, val tries: Int)

    /**
     * 한 번 돌기. stop() 이 true 가 되면 지금 파일을 끝내지 않고 멈춤 (다음에 처음부터 다시 올림).
     * 돌려주는 값: 다 끝났으면 true, 조건·망 때문에 멈췄으면 false (나중에 다시)
     */
    fun run(ctx: Context, stop: () -> Boolean, onProgress: (Progress?) -> Unit): Boolean {
        if (!synchronized(runLock) { if (running) false else { running = true; true } }) return false
        val st = Settings(ctx)
        val pm = ctx.getSystemService(PowerManager::class.java)
        val wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "myphoto:backup").apply { setReferenceCounted(false); acquire(60 * 60_000L) }
        @Suppress("DEPRECATION")
        val wifi = (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager)
            .createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "myphoto:backup").apply { setReferenceCounted(false); acquire() }
        st.lastRun = System.currentTimeMillis()
        stopAsked = false
        val halt = { stop() || stopAsked }
        try {
            blocker(ctx)?.let { st.lastMsg = it; return false }
            val ph = Photos(ctx)
            val ns = Photos.TEAM
            val d = db(ctx)
            val upN = java.util.concurrent.atomic.AtomicInteger(); val skN = java.util.concurrent.atomic.AtomicInteger(); val flN = java.util.concurrent.atomic.AtomicInteger()
            var rules = st.rules
            var first = true
            st.lastMsg = "백업 중"
            outer@ while (true) {
                if (!first) log(ctx, "백업 규칙이 바뀌어 올릴 것을 다시 셈")
                scan(ctx)
                try { follow(ctx, ph, ns, d, st, halt) } catch (e: Exception) { log(ctx, "서버에서 따라 옮기지 못함: ${e.message ?: e.javaClass.simpleName}") }
                val rows = d.rawQuery("SELECT id, video, rel, name, size, mtime, taken, tries FROM media WHERE state=0 OR (state=2 AND tries<$MAX_TRIES) ORDER BY taken DESC", null).use { c ->
                    List(c.count) { c.moveToNext(); Row(c.getLong(0), c.getInt(1) == 1, c.getString(2), c.getString(3), c.getLong(4), c.getLong(5), c.getLong(6), c.getInt(7)) } }
                if (rows.isEmpty()) { st.lastMsg = "모두 백업됨"; st.lastOk = System.currentTimeMillis(); if (!first) log(ctx, st.lastMsg); return true }
                val workers = minOf(st.parallel, rows.size)
                log(ctx, "백업 시작 — ${rows.size}개 남음" + (if (workers > 1) " (한번에 ${workers}개씩)" else ""))
                first = false
                // 올리기 전에 서버에 이미 있는지 대조할 목록: 백업 폴더(올릴 곳 아래 전부)는 새로 읽고, 서버 전체는 하루에 한 번
                serverLists(ctx, halt)
                if (halt()) { st.lastMsg = "멈춤 — ${rows.size}개 남음"; return false }
                val rules0 = rules
                val folderIds = HashMap<String, Long>()
                val existing = HashMap<Long, HashMap<String, Long>>()   // 폴더 → (이름 → 크기)
                val lock = Any()
                val next = java.util.concurrent.atomic.AtomicInteger(0)
                val finished = java.util.concurrent.atomic.AtomicInteger(0)
                val abort = java.util.concurrent.atomic.AtomicReference<String?>(null)   // 모두 멈출 까닭 (망·로그인·멈추기)
                val changed = java.util.concurrent.atomic.AtomicBoolean(false)           // 규칙이 바뀜 → 다시 셈
                val quit = { abort.get() != null || changed.get() }
                // 일꾼 하나: 차례대로 하나씩 가져가 올림. 일꾼 여럿이 함께 돌아 한번에 여러 개를 올림
                val work = Runnable {
                    while (!quit()) {
                        if (halt()) { abort.compareAndSet(null, "멈춤"); break }
                        if (st.rules != rules0) { changed.set(true); break }   // 올릴 폴더·올릴 곳 등이 바뀜 → 바로 다시 셈
                        val why = blocker(ctx); if (why != null) { abort.compareAndSet(null, why); break }
                        val i = next.getAndIncrement(); if (i >= rows.size) break
                        val r = rows[i]
                        if (r.key in cancelKeys) continue   // 그사이 백업에서 뺐거나 지움
                        val t0 = System.currentTimeMillis()
                        val path = target(st, r.rel, r.taken)
                        fun prog(b: Long) { val p = Progress(finished.get() + actives.size, rows.size, r.name, b, r.size, r.key, r.rel, t0, path); actives[r.key] = p; current = p; onProgress(p) }
                        prog(0)
                        try {
                            // ① 서버 어디에든 이미 있으면 (이름·크기, 또는 크기·찍은 때) 올리지 않음
                            val ph1 = Library.Phone(r.key, r.video, r.rel, r.name, r.size, r.taken)
                            val m = Library.matchOnServer(ctx, ph1, Library.BACKUP) ?: Library.matchOnServer(ctx, ph1, Library.ALL)
                            if (m != null) {
                                val at = Library.folderPath(ctx, m.server.folderId)
                                done(d, r.key, m.server.folderId, 2, at)
                                val k = skN.incrementAndGet()
                                if (k <= 30) log(ctx, "이미 있음: ${r.name} → $at/${m.server.name} (${m.how})" + (if (k == 30) " … 이후는 끝에 개수만" else ""))
                                continue
                            }
                            // 폴더 만들기·폴더 안 이름 읽기는 한 일꾼씩 (같은 폴더를 둘이 만들지 않게)
                            val (fid, names) = synchronized(lock) {
                                val f = folderIds[path] ?: ph.folderByPath(ns, path, true)!!.also { folderIds[path] = it }
                                f to existing.getOrPut(f) { listNames(ph, ns, f) }
                            }
                            val have = synchronized(names) { names[r.name.lowercase()] }
                            if (have == r.size) { Library.addServer(ctx, ph1, fid); done(d, r.key, fid, 2, path); skN.incrementAndGet(); continue }   // ② 올릴 폴더에 같은 이름·크기
                            // 밖(터널)에서 큰 파일은 Syno.upload 가 알아서 나눠 올림
                            val uri = ContentUris.withAppendedId(if (r.video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, r.key / 2)
                            // 시놀로지는 확장자가 없는 이름을 받지 않음(오류 620) → 파일 종류로 확장자를 붙여 올림. 바뀐 때가 없으면 찍은 때로
                            val upName = withExt(ctx, r.name, uri, r.video)
                            val mt = if (r.mtime > 0) r.mtime else maxOf(r.taken / 1000, 1)
                            ph.syno.upload(ns, fid, upName, mt, r.size, { openOriginal(ctx, uri) },
                                duplicate = if (have != null) "rename" else "ignore",   // 같은 이름인데 다른 파일이면 이름을 바꿔서
                                progress = { b -> prog(b) },
                                canceled = { halt() || quit() || st.rules != rules0 || r.key in cancelKeys })
                            synchronized(names) { names[r.name.lowercase()] = r.size }
                            Library.addServer(ctx, ph1, fid)
                            done(d, r.key, fid, 1, path); upN.incrementAndGet()
                            st.lastOk = System.currentTimeMillis()
                        } catch (e: InterruptedException) {
                            if (r.key in cancelKeys) { /* 이 파일만 그만둠 (백업에서 뺐거나 지움) */ }
                            else if (!halt() && st.rules != rules0) changed.set(true) else abort.compareAndSet(null, "멈춤")
                        } catch (e: SynoError) {
                            // 서버가 거절: 이 파일만 실패로 두고 다음 파일 (세션 문제면 전체를 멈춤)
                            if (e.code in setOf(105, 106, 107, 119)) abort.compareAndSet(null, "로그인이 끊겼습니다 — 앱에서 다시 로그인해 주세요")
                            else if (e.code == 620) {   // 시놀로지가 이 파일 자체를 받지 않음 → 다시 해도 같으니 바로 실패로 (되풀이하지 않음)
                                val why = "시놀로지 포토가 받지 않는 파일 (오류 620: 파일 이름·형식) — ${r.name}, ${r.rel.trimEnd('/')}, ${r.size} 바이트"
                                fail(d, r, why, final = true); flN.incrementAndGet(); log(ctx, "실패: $why")
                            }
                            else { fail(d, r, e.message ?: "오류 ${e.code}"); flN.incrementAndGet(); log(ctx, "실패: ${r.name} — ${e.message}") }
                        } catch (e: java.io.FileNotFoundException) {
                            // 백업 도중에 휴대폰에서 지운 파일 (공간 확보 등) → 실패가 아니라 목록에서 뺌
                            d.delete("media", "id=?", arrayOf(r.key.toString()))
                        } catch (e: IOException) {
                            // 망이 끊김: 전체를 멈추고 나중에 이어서 (이 파일은 시도 횟수만 셈)
                            if (quit()) { /* 다른 일꾼 때문에 멈춘 것 */ }
                            else if (!netOk(ctx, st.wifiOnly) || e is java.net.SocketTimeoutException || e is java.net.ConnectException || e is java.net.UnknownHostException) {
                                d.execSQL("UPDATE media SET tries=tries+1 WHERE id=${r.key}")
                                if (abort.compareAndSet(null, "연결이 끊겨 멈춤 — 나중에 이어서")) log(ctx, "${r.name}: ${e.message} → 나중에 이어서")
                            } else { fail(d, r, e.message ?: "읽거나 보내지 못함"); flN.incrementAndGet(); log(ctx, "실패: ${r.name} — ${e.message}") }
                        } catch (e: SecurityException) {
                            fail(d, r, "읽기 권한 없음"); flN.incrementAndGet()
                        } catch (e: Exception) {
                            fail(d, r, e.message ?: e.javaClass.simpleName); flN.incrementAndGet(); log(ctx, "실패: ${r.name} — ${e.message}")
                        } finally {
                            actives.remove(r.key); finished.incrementAndGet()
                        }
                    }
                }
                val threads = (1..workers).map { Thread(work, "backup-$it").apply { start() } }
                threads.forEach { it.join() }
                if (changed.get() && abort.get() == null) { rules = st.rules; continue@outer }
                abort.get()?.let { why ->
                    val left = try { counts(ctx).waiting } catch (e: Exception) { rows.size - finished.get() }
                    st.lastMsg = (if (why == "멈춤") "멈춤" else why) + " — ${left}개 남음"; log(ctx, "멈춤: $why"); return false
                }
                break
            }
            val uploaded = upN.get(); val skipped = skN.get(); val failed = flN.get()
            st.lastMsg = "끝 — 올림 $uploaded · 이미 있음 $skipped" + (if (failed > 0) " · 실패 $failed" else "")
            log(ctx, st.lastMsg)
            return failed == 0
        } catch (e: Exception) {
            st.lastMsg = "멈춤: ${e.message}"; log(ctx, st.lastMsg); return false
        } finally {
            current = null; actives.clear(); onProgress(null)
            if (wifi.isHeld) wifi.release()
            if (wake.isHeld) wake.release()
            running = false
        }
    }

    /** 대조 목록 준비: 백업 폴더 목록은 10분 넘었거나 올릴 곳이 바뀌었으면 새로, 서버 전체 목록은 하루 넘었으면 새로 */
    private fun serverLists(ctx: Context, halt: () -> Boolean, backupOnly: Boolean = false) {
        // 앱 화면이 같은 목록을 읽고 있으면 끝날 때까지 기다림 (덜 읽은 목록으로 대조하면 이미 있는 것도 다시 올리게 됨)
        fun waitOther(scope: Int) { val t0 = System.currentTimeMillis(); while (Library.isRefreshing(scope) && !halt() && System.currentTimeMillis() - t0 < 5 * 60_000L) Thread.sleep(300) }
        waitOther(Library.BACKUP); waitOther(Library.ALL)
        if (Library.backupRoot(ctx).isNotEmpty() && (!Library.hasServer(ctx, Library.BACKUP) || System.currentTimeMillis() - Library.serverAt(ctx, Library.BACKUP) > 10 * 60_000L)) {
            current = Progress(0, 0, "서버의 백업 폴더 목록 읽는 중", 0, 0)
            stage(1)
            try { Library.refreshServer(ctx, Library.BACKUP, halt) { k, nf -> current = Progress(0, 0, "서버의 백업 폴더 목록 읽는 중 ${"%,d".format(k)}장" + (if (nf < 0) " · 폴더 ${-nf}개" else ""), 0, 0); stage(1, k, 0, if (nf < 0) "폴더 ${-nf}개" else "") } } catch (e: Exception) { log(ctx, "백업 폴더 목록을 읽지 못함: ${e.message}") }   // 아직 폴더가 없으면 그냥 지나감
        }
        if (!backupOnly && (!Library.hasServer(ctx, Library.ALL) || System.currentTimeMillis() - Library.serverAt(ctx, Library.ALL) > 24 * 3600_000L)) {
            log(ctx, "서버 전체 사진 목록 읽는 중 (이미 있는 사진을 다시 올리지 않으려고, 하루에 한 번)")
            try { Library.refreshServer(ctx, Library.ALL, halt) { k, t -> current = Progress(0, 0, "서버 전체 목록 읽는 중 ${"%,d".format(k)}/${"%,d".format(t)}", 0, 0) } }
            catch (e: Exception) { log(ctx, "서버 전체 목록을 읽지 못함: ${e.message}") }
        }
        current = null
    }

    /**
     * 따라 옮기기: 휴대폰에서 다른 폴더로 옮긴 사진이 서버에 이미 올라가 있으면, 서버에서도 같은 폴더로 옮김 (다시 올리지 않음).
     *   - 기기 폴더("/<기기 폴더>/…") 아래에 있는 사진만 옮김. 서버의 다른 곳(직접 정리해 둔 폴더)에 있는 것은 건드리지 않음
     *   - 옮긴 뒤 그 폴더에 같은 이름·크기가 실제로 있는지 확인하고 나서야 기록을 고침. 세 번 해도 안 되면 그만둠 (서버 사진은 원래 자리에 그대로)
     */
    /** 서버 위치 맞추기의 계획: 옮길 서버 폴더 → 장수, 서버에 두 군데 있어 그대로 둔 장수, 살펴본 장수 */
    /** phoneDup = 휴대폰에 같은 사진이 여러 폴더에 있어 그대로 둔 것, clash = 옮길 폴더에 이름만 같은 다른 사진이 있어 못 옮기는 것, skipped = 전에 확인해 건너뛴 것 */
    /** moves = 옮길 곳 → 장수, pairs = "지금 서버 폴더\t옮길 곳" → 장수, kept = 휴대폰 폴더와 짝이 아닌 서버 폴더(옛 백업 등)라 그대로 둔 것: 서버 폴더 → 장수 */
    class Align(val moves: Map<String, Int>, val dup: Int, val checked: Int, val pairs: Map<String, Int> = emptyMap(), val kept: Map<String, Int> = emptyMap(),
                val phoneDup: Int = 0, val clash: Int = 0, val skipped: Int = 0,
                val phoneDupList: List<String> = emptyList(), val dupList: List<String> = emptyList(), val clashList: List<String> = emptyList(),
                val moved: Int = 0, val failed: Int = 0) { val total get() = moves.values.sum() }

    // ---------- 서버 위치 맞추기를 화면과 떨어져 돌리기 (화면을 닫아도 계속) ----------
    /** 단계: 0 휴대폰 목록 · 1 서버 백업 폴더 읽기 · 2 견주기 · 3 옮기기 · 4 옮겨졌는지 확인 */
    @Volatile var alignStage = -1; private set
    @Volatile var alignDone = 0; private set
    @Volatile var alignTotal = 0; private set
    @Volatile var alignNote = ""; private set
    @Volatile var alignRunning = false; private set
    @Volatile var alignDry = true; private set
    @Volatile var alignResult: Align? = null; private set
    @Volatile var alignError: String? = null; private set
    @Volatile var alignStop = false
    private fun stage(s: Int, done: Int = 0, total: Int = 0, note: String = "") { alignStage = s; alignDone = done; alignTotal = total; alignNote = note }
    /** 뒤에서 맞추기 시작 (이미 하고 있으면 아무것도 안 함) */
    fun startAlign(ctx: Context, dry: Boolean, full: Boolean = false) {
        synchronized(this) { if (alignRunning) return; alignRunning = true }
        alignDry = dry; alignResult = null; alignError = null; alignStop = false; stage(0)
        val app = ctx.applicationContext
        Thread {
            try { alignResult = align(app, dry, { alignStop }, full) }
            catch (e: Exception) { alignError = e.message ?: e.javaClass.simpleName }
            finally { alignRunning = false; alignStage = -1 }
        }.start()
    }

    /**
     * 서버 위치 맞추기 — 백업된 휴대폰 사진마다 서버 사본(이름·크기로 찾음)의 자리를 휴대폰 자리와 견주어, 다르면 서버에서 옮김.
     * dry = 옮기지 않고 계획만. 기기 폴더(/<기기 폴더>/…) 밖의 서버 사진과, 서버에 같은 사진이 두 군데 있는 것은 건드리지 않음.
     */
    /** full = 전에 제자리로 확인한 사진까지 모두 다시 견줌 (서버에서 직접 폴더를 바꿨을 때) */
    fun align(ctx: Context, dry: Boolean, halt: () -> Boolean = { false }, full: Boolean = false): Align {
        val st = Settings(ctx)
        if (st.root.isEmpty()) throw IllegalStateException("올릴 기기 폴더 이름을 먼저 정해 주세요")
        if (!synchronized(runLock) { if (running) false else { running = true; true } }) throw IllegalStateException("백업하는 중입니다. 끝난 뒤에 해 주세요")
        try {
            current = Progress(0, 0, "휴대폰 사진 목록 확인 중", 0, 0); stage(0)
            scan(ctx)
            return follow(ctx, Photos(ctx), Photos.TEAM, db(ctx), st, halt, all = true, dry = dry, full = full) ?: Align(emptyMap(), 0, 0)
        } finally { running = false; current = null }
    }

    private class F(val key: Long, val video: Boolean, val rel: String, val name: String, val size: Long, val taken: Long, val tries: Int)
    private class Job(val f: F, val srvId: Long, val from: Long)
    /** 바로 전 미리보기의 계획 (15분 안에 [옮기기]를 누르면 다시 견주지 않고 그대로 씀) */
    @Volatile private var lastPlan: Triple<Long, Map<String, List<Job>>, Align>? = null
    /** 서버 그 폴더에 있는 같은 이름 사진이 찍은 때도 같은가 (백업 폴더 목록에서) */
    private fun sameShot(ctx: Context, ph: Photos, ns: String, path: String, f: F): Boolean = try {
        val fid = ph.folderByPath(ns, path, false)
        val t = (f.taken + java.util.TimeZone.getDefault().getOffset(f.taken)) / 1000
        fid != null && Library.db(ctx).rawQuery("SELECT time FROM srvb WHERE folder=? AND name=? COLLATE NOCASE", arrayOf(fid.toString(), f.name)).use { c ->
            var hit = false; while (c.moveToNext()) if (Library.sameMoment(c.getLong(0), t)) hit = true; hit }
    } catch (e: Exception) { false }
    /** 휴대폰의 다른 폴더에 같은 이름·크기 사진이 또 있나 (휴대폰 안 중복) */
    private fun twin(d: SQLiteDatabase, f: F): Boolean =
        d.rawQuery("SELECT 1 FROM media WHERE name=? AND size=? AND id<>? AND rel<>? LIMIT 1", arrayOf(f.name, f.size.toString(), f.key.toString(), f.rel)).use { it.moveToFirst() }
    /** 휴대폰 안 같은 사진이 있는 다른 폴더들 */
    private fun twins(d: SQLiteDatabase, f: F): String =
        d.rawQuery("SELECT DISTINCT rel FROM media WHERE name=? AND size=? AND id<>?", arrayOf(f.name, f.size.toString(), f.key.toString())).use { c -> val l = ArrayList<String>(); while (c.moveToNext()) l += (c.getString(0) ?: "").trimEnd('/'); if (l.isEmpty()) "" else "\n  같은 사진: " + l.joinToString(", ") }
    private fun okSig(st: Settings, rel: String) = st.root + "|" + st.byMonth + "|" + rel
    private fun follow(ctx: Context, ph: Photos, ns: String, d: SQLiteDatabase, st: Settings, halt: () -> Boolean, all: Boolean = false, dry: Boolean = false, full: Boolean = false): Align? {
        if (all && !dry) lastPlan?.let { (t, j, a) -> if (System.currentTimeMillis() - t < 15 * 60_000L) { lastPlan = null; return moveJobs(ctx, ph, ns, d, st, halt, j, a) } }
        var skipped = 0
        val rows = d.rawQuery("SELECT id, video, rel, name, size, taken, follow, ok FROM media WHERE " + (if (all) "state=$DONE" else "follow>0"), null).use { c ->
            val out = ArrayList<F>(c.count)
            while (c.moveToNext()) {
                val f = F(c.getLong(0), c.getInt(1) == 1, c.getString(2) ?: "", c.getString(3) ?: "", c.getLong(4), c.getLong(5), c.getInt(6))
                val ok = c.getString(7)
                if (all && !full && ok?.substringBeforeLast('#') == okSig(st, f.rel) && !ok.endsWith("#c")) { skipped++; continue }   // 이름 충돌은 기준이 바뀌었을 수 있어 다시 봄   // 전에 제자리로 확인했고 휴대폰 자리도 그대로
                out += f
            }
            out }
        if (rows.isEmpty()) return Align(emptyMap(), 0, 0, skipped = skipped)
        fun clear(key: Long) { if (!dry) d.execSQL("UPDATE media SET follow=0 WHERE id=$key") }
        /** 확인 표시: code = "" 제자리 · o 백업 폴더 밖 · p 휴대폰 중복 · s 서버에 두 군데 · c 이름 충돌 (그대로 둔 까닭) */
        fun okay(f: F, code: String = "") { d.execSQL("UPDATE media SET follow=0, ok=? WHERE id=${f.key}", arrayOf(okSig(st, f.rel) + "#" + code)) }
        if (!all && (!st.followMoves || st.root.isEmpty())) { rows.forEach { clear(it.key) }; return null }
        serverLists(ctx, halt, backupOnly = all)
        if (halt()) return null
        val root = "/" + st.root + "/"
        val jobs = HashMap<String, ArrayList<Job>>()   // 옮길 서버 폴더 경로 → 사진들
        val idsIn = HashMap<Long, HashMap<String, Long>>()   // 서버 폴더 → (이름 → 서버 번호)
        fun ids(folder: Long) = idsIn.getOrPut(folder) {
            val m = HashMap<String, Long>(); var off = 0
            while (true) {
                val a = ph.syno.call("$ns.Browse.Item", "list", 4, mapOf("offset" to off, "limit" to 5000, "folder_id" to folder)).optJSONArray("list") ?: break
                for (i in 0 until a.length()) { val o = a.getJSONObject(i); m[o.optString("filename").lowercase()] = o.optLong("id") }
                if (a.length() < 5000) break
                off += 5000
            }
            m
        }
        // 옮길 곳에 같은 이름·크기가 이미 있으면 (서버에 두 군데) 옮기지 않음
        val there = HashMap<String, HashMap<String, Long>?>()
        fun namesAt(path: String) = there.getOrPut(path) { ph.folderByPath(ns, path, false)?.let { listNames(ph, ns, it) } }
        var dup = 0
        // 기기 폴더 안의 서버 사본은 어디에 있든(옛 백업 폴더 포함) 휴대폰과 같은 자리로 옮김 — 사용자가 그렇게 정함
        val pairs = HashMap<String, Int>(); val kept = HashMap<String, Int>()
        // ① 짝 찾기: 휴대폰 사진마다 서버 사본과 지금 자리
        class Hit(val f: F, val srvId: Long, val from: Long, val cur: String, val want: String)
        val hits = ArrayList<Hit>()
        for ((k, f) in rows.withIndex()) {
            if (halt()) return null
            if (all && k % 100 == 0) { current = Progress(0, 0, "서버 사진과 견주는 중 ${"%,d".format(k)} / ${"%,d".format(rows.size)}장", 0, 0); stage(2, k, rows.size) }
            val p1 = Library.Phone(f.key, f.video, f.rel, f.name, f.size, f.taken)
            val m = Library.matchOnServer(ctx, p1, Library.BACKUP)
            if (m == null) { okay(f, "o"); continue }                           // 백업 폴더 밖(서버의 다른 곳)에만 있음 → 건드리지 않음
            val want = target(st, f.rel, f.taken)
            val cur = Library.folderPath(ctx, m.server.folderId)
            if (cur == want) { okay(f); continue }                         // 이미 제자리 → 적어 두고 다음엔 건너뜀
            if (!(cur + "/").startsWith(root)) { okay(f, "o"); continue }        // 기기 폴더 밖
            val srvId = if (m.server.id > 0) m.server.id else ids(m.server.folderId)[m.server.name.lowercase()]
            if (srvId == null) { clear(f.key); continue }
            hits += Hit(f, srvId, m.server.folderId, cur, want)
        }
        // ② 휴대폰에 같은 사진이 두 폴더 이상에 있으면 (서버 사본은 하나) 옮기지 않음 — 옮길 때마다 서로 끌어당겨 같은 제안이 되풀이됨
        var phoneDup = 0; var clash = 0
        val phoneDupList = ArrayList<String>(); val dupList = ArrayList<String>(); val clashList = ArrayList<String>()
        fun label(h: Hit) = "${h.f.name}   ${h.f.rel.trimEnd('/')}"
        val byItem = hits.groupBy { it.srvId }
        for ((id, hs) in byItem) {
            if (halt()) return null
            if (hs.size > 1 || twin(d, hs[0].f)) { phoneDup += hs.size; hs.forEach { okay(it.f, "p"); if (phoneDupList.size < 300) phoneDupList += label(it) + twins(d, it.f) }; continue }
            val h = hs[0]
            val have = namesAt(h.want)?.get(h.f.name.lowercase())
            if (have == h.f.size) { dup++; if (dupList.size < 300) dupList += label(h) + "\n  서버: " + h.cur.removePrefix(root) + " 와 " + h.want.removePrefix(root); okay(h.f, "s"); continue }   // 옮길 곳에 같은 사진이 이미 있음 (서버에 두 군데)
            // 이름만 같고 크기가 다른 것: 찍은 때도 같으면 같은 사진의 다른 판(편집본·카카오톡 원본/압축본 등) → 원본 우선으로 이미 있는 것으로 봄
            if (have != null && sameShot(ctx, ph, ns, h.want, h.f)) { dup++; if (dupList.size < 300) dupList += label(h) + "\n  서버 " + h.want.removePrefix(root) + " 에 같은 사진의 다른 판"; okay(h.f, "s"); continue }
            if (have != null) { clash++; if (clashList.size < 300) clashList += label(h) + "\n  서버 " + h.want.removePrefix(root) + " 에 이름만 같은 다른 사진"; okay(h.f, "c"); continue }   // 옮길 곳에 이름만 같은 다른 사진
            jobs.getOrPut(h.want) { ArrayList() } += Job(h.f, h.srvId, h.from)
            pairs["${h.cur}\t${h.want}"] = (pairs["${h.cur}\t${h.want}"] ?: 0) + 1
        }
        if (all) {   // 그대로 둔 것은 이번에 건너뛴 것까지 (확인 표시에 적어 둔 까닭으로)
            fun kept(code: String): List<String> = d.rawQuery("SELECT name, rel FROM media WHERE state=$DONE AND ok LIKE ?", arrayOf("%#$code")).use { c -> val l = ArrayList<String>(); while (c.moveToNext()) l += (c.getString(0) ?: "") + "   " + (c.getString(1) ?: "").trimEnd('/'); l }
            val p = kept("p"); val sd = kept("s"); val cl = kept("c")
            if (p.size > phoneDup) { phoneDup = p.size; phoneDupList.clear(); phoneDupList += p.take(300) }
            if (sd.size > dup) { dup = sd.size; dupList.clear(); dupList += sd.take(300) }
            if (cl.size > clash) { clash = cl.size; clashList.clear(); clashList += cl.take(300) }
        }
        val plan = Align(jobs.mapValues { it.value.size }, dup, rows.size + skipped, pairs, kept, phoneDup, clash, skipped, phoneDupList, dupList, clashList)
        if (dry) { if (all) lastPlan = Triple(System.currentTimeMillis(), jobs, plan); return plan }
        return moveJobs(ctx, ph, ns, d, st, halt, jobs, plan)
    }

    /** 계획대로 서버에서 옮김 */
    private fun moveJobs(ctx: Context, ph: Photos, ns: String, d: SQLiteDatabase, st: Settings, halt: () -> Boolean, jobs: Map<String, List<Job>>, plan: Align): Align {
        val root = "/" + st.root + "/"
        var moved = 0; var okAll = 0; var badAll = 0
        fun res() = Align(plan.moves, plan.dup, plan.checked, plan.pairs, plan.kept, plan.phoneDup, plan.clash, plan.skipped, plan.phoneDupList, plan.dupList, plan.clashList, okAll, badAll)
        for ((path, list) in jobs) {
            if (halt()) return res()
            current = Progress(0, 0, "서버에서도 옮기는 중: ${path.substringAfterLast('/')}", 0, 0)
            try {
                val fid = ph.folderByPath(ns, path, true)!!
                for (part in list.chunked(500)) {
                    if (halt()) return res()
                    fun say(extra: String) { current = Progress(0, 0, "서버에서 옮기는 중 ${"%,d".format(moved)} / ${"%,d".format(plan.total)}장\n폴더: ${path.removePrefix(root)}\n$extra", 0, 0); stage(3, moved, plan.total, "${path.removePrefix(root)} · $extra") }
                    say("서버에 ${part.size}장 옮기기를 보내는 중")
                    val t = ph.syno.call("$ns.BackgroundTask.File", "move", 1, mapOf("item_id" to part.map { it.srvId }, "folder_id" to emptyList<Long>(), "target_folder_id" to fid, "action" to "skip"))
                    val tid = t.optJSONObject("task_info")?.optLong("id") ?: 0
                    // 서버가 뒤에서 옮김 → 끝날 때까지 잠깐 기다림 (상태를 못 읽어도 아래에서 실제로 옮겨졌는지 확인함)
                    for (i in 0 until 600) {   // 0.5초마다, 5분까지
                        Thread.sleep(500)
                        if (i % 2 == 1) say("서버가 ${part.size}장을 옮기는 중… ${(i + 1) / 2}초")
                        val stt = try { ph.syno.call("SYNO.Foto.BackgroundTask.Info", "get_status", 1, mapOf("id" to listOf(tid))).optJSONArray("list")?.optJSONObject(0)?.optString("status") } catch (e: Exception) { null }
                        if (stt == null && i >= 8) break
                        if (stt == "done") break
                    }
                    moved += part.size
                }
                current = Progress(0, 0, "서버에서 옮기는 중 ${"%,d".format(moved)} / ${"%,d".format(plan.total)}장\n폴더: ${path.removePrefix(root)}\n옮겨졌는지 확인하는 중", 0, 0); stage(4, moved, plan.total, path.removePrefix(root))
                val now = listNames(ph, ns, fid)
                var ok = 0
                val done = ArrayList<Triple<Long, Long, String>>()
                d.beginTransaction()
                try {
                    for (j in list) {
                        if (now[j.f.name.lowercase()] == j.f.size) {
                            d.update("media", ContentValues().apply { put("srv_folder", fid); put("srv_path", path); put("srv_at", System.currentTimeMillis()); put("follow", 0); put("ok", okSig(st, j.f.rel) + "#") }, "id=?", arrayOf(j.f.key.toString()))
                            done += Triple(j.srvId, j.from, j.f.name); ok++
                        } else d.execSQL("UPDATE media SET follow=" + (if (j.f.tries >= 3) 0 else j.f.tries + 1) + " WHERE id=${j.f.key}")
                    }
                    d.setTransactionSuccessful()
                } finally { d.endTransaction() }
                Library.movedAll(ctx, done, fid)
                okAll += ok; badAll += list.size - ok
                log(ctx, "서버에서도 옮김: ${path} ← ${ok}장" + (if (ok < list.size) " (못 옮김 ${list.size - ok}장 — 서버에는 원래 자리에 그대로)" else ""))
            } catch (e: Exception) {
                for (j in list) d.execSQL("UPDATE media SET follow=" + (if (j.f.tries >= 3) 0 else j.f.tries + 1) + " WHERE id=${j.f.key}")
                log(ctx, "서버에서 옮기지 못함: $path — ${e.message ?: e.javaClass.simpleName} (서버에는 원래 자리에 그대로)")
                if (e is IOException) return res()
            }
        }
        return res()
    }

    private fun listNames(ph: Photos, ns: String, folderId: Long): HashMap<String, Long> {
        val m = HashMap<String, Long>()
        var off = 0
        while (true) {
            val d = ph.syno.call("$ns.Browse.Item", "list", 4, mapOf("offset" to off, "limit" to 5000, "folder_id" to folderId))
            val a = d.optJSONArray("list") ?: break
            for (i in 0 until a.length()) { val o = a.getJSONObject(i); m[o.optString("filename").lowercase()] = o.optLong("filesize") }
            if (a.length() < 5000) break
            off += 5000
        }
        return m
    }

    // ---------- 공간 확보 ----------
    class Local(val key: Long, val video: Boolean, val rel: String, val name: String, val size: Long, val taken: Long, val folder: Long) {
        val uri: Uri get() = ContentUris.withAppendedId(if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, key / 2)
    }
    /** 백업이 끝난(서버에 있다고 적힌) 휴대폰 파일들. 공간 확보 화면이 거름 */
    fun backedUp(ctx: Context): List<Local> {
        scan(ctx)
        return db(ctx).rawQuery("SELECT id, video, rel, name, size, taken, srv_folder FROM media WHERE state=1 AND srv_folder>0 ORDER BY taken DESC", null).use { c ->
            List(c.count) { c.moveToNext(); Local(c.getLong(0), c.getInt(1) == 1, c.getString(2), c.getString(3), c.getLong(4), c.getLong(5), c.getLong(6)) } }
    }
    /** 지우기 직전 확인: 서버 폴더에 같은 이름·크기가 지금도 있는 것만 돌려줌 */
    fun verifyOnServer(ctx: Context, list: List<Local>, progress: (Int) -> Unit = {}): List<Local> {
        val ph = Photos(ctx)
        val byFolder = list.groupBy { it.folder }
        val ok = java.util.Collections.synchronizedList(ArrayList<Local>())
        val n = java.util.concurrent.atomic.AtomicInteger()
        // 폴더마다 서버 목록을 4개씩 함께 읽어 대조 (지우기 전에 지금도 서버에 있는지)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(4, maxOf(1, byFolder.size)))
        val futures = byFolder.map { (fid, items) -> pool.submit {
            val names = listNames(ph, Photos.TEAM, fid)
            for (it in items) if (names[it.name.lowercase()] == it.size) ok += it
            progress(n.addAndGet(items.size))
        } }
        try { futures.forEach { it.get() } } catch (e: java.util.concurrent.ExecutionException) { throw (e.cause as? Exception) ?: e } finally { pool.shutdown() }
        return ArrayList(ok)
    }
    fun forget(ctx: Context, keys: Collection<Long>) { cancelKeys += keys; val d = db(ctx); keys.forEach { d.delete("media", "id=?", arrayOf(it.toString())) } }

    /** 원본 그대로 열기 (위치 정보 포함). 권한이 없으면 그냥 열기 */
    private fun openOriginal(ctx: Context, uri: Uri): InputStream = try {
        ctx.contentResolver.openInputStream(MediaStore.setRequireOriginal(uri))!!
    } catch (e: SecurityException) { ctx.contentResolver.openInputStream(uri)!! } catch (e: UnsupportedOperationException) { ctx.contentResolver.openInputStream(uri)!! }

    private fun done(d: SQLiteDatabase, key: Long, folder: Long, how: Int, path: String) {
        val now = System.currentTimeMillis()
        d.update("media", ContentValues().apply { put("state", DONE); put("err", null as String?); put("at", now); put("srv_folder", folder); put("srv_at", now); put("how", how); put("srv_path", path) }, "id=?", arrayOf(key.toString()))
    }
    /** final: 다시 해도 같은 실패 (자동으로 되풀이하지 않음 — '실패한 것 다시 시도' 로만) */
    private fun fail(d: SQLiteDatabase, r: Row, err: String, final: Boolean = false) {
        d.update("media", ContentValues().apply { put("state", FAIL); put("err", err); put("tries", if (final) MAX_TRIES else r.tries + 1); put("at", System.currentTimeMillis()) }, "id=?", arrayOf(r.key.toString()))
    }

    /** 이름에 확장자가 없으면 파일 종류(MIME)로 붙임: IMG_0001 → IMG_0001.jpg */
    private fun withExt(ctx: Context, name: String, uri: Uri, video: Boolean): String {
        val dot = name.lastIndexOf('.')
        if (dot > 0 && dot < name.length - 1 && name.length - dot <= 6) return name
        val mime = try { ctx.contentResolver.getType(uri) } catch (e: Exception) { null }
        val ext = mime?.let { android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(it) } ?: if (video) "mp4" else "jpg"
        return name.trimEnd('.') + "." + ext
    }
}
