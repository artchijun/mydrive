package kr.artchijun.myphoto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.location.Geocoder
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 사진 정리 — 카메라 폴더의 사진을 "찍은 곳"으로 내 폴더에 나눠 담기 (기준은 Learn.plan).
 *   1) 사진마다 찍은 곳(사진 안의 GPS)과 때를 읽어 둠 (한 번 읽은 것은 적어 두고 다시 읽지 않음)
 *   2) 카메라 폴더의 사진을 내 폴더(DCIM·Pictures 아래)의 사진과 견주어 묶음마다 제안을 만듦. 위치가 없거나 맞는 곳이 없으면 그대로 둠
 *   3) 제안은 내가 [옮기기]를 눌러야 옮김. 옮긴 것은 모두 적어 둠 → 언제든 제자리로. 파일을 다른 폴더로 옮기기만 함 (복사·삭제 없음)
 * 모든 계산은 휴대폰 안에서 (사진이 밖으로 나가지 않음). 새 폴더 이름의 장소 이름만 안드로이드 지명 찾기(인터넷)를 씀 — 안 되면 날짜만.
 * 다른 앱(카메라)이 만든 사진을 묻지 않고 옮기려면 '모든 파일 접근' 권한이 필요 (안드로이드 11 이상).
 */
object Sort {
    const val MOVED = 0; const val UNDONE = 1; const val FAILED = 3; const val SUGGEST = 4; const val NO = 5

    class Settings(private val ctx: Context) {
        private val pf = Prefs(ctx)
        /** 새로 찍는 사진도 저절로 살펴봄 */
        var on: Boolean get() = pf.bool("sort_on", false); set(v) = pf.putBool("sort_on", v)
        /** 자동 살펴보기를 켠 때 (이때부터 들어온 사진만 자동으로 봄) */
        var since: Long get() = pf.long("sort_since", 0); set(v) = pf.putLong("sort_since", v)
        private fun set(k: String) = pf.str(k, "").split('\n').filter { it.isNotEmpty() }.toSet()
        /**
         * 견줄 폴더들 (휴대폰 안 경로, 끝에 /) = 휴대폰의 사진 폴더 전부 − 뺀 폴더. 새로 생긴 폴더도 저절로 들어감.
         * 따로 손대지 않았으면 앱이 만든 폴더(스크린샷·메신저 등)만 빠져 있음.
         */
        var folders: Set<String>
            get() {
                val phone = phoneFolders(ctx).map { it.first }
                val off = if (pf.str("sort_off", "\u0000") == "\u0000") phone.filter { appFolder.containsMatchIn(Learn.leaf(it).lowercase()) }.toSet() else set("sort_off")
                return (phone + set("sort_folders")).toSet() - off
            }
            set(v) {
                val phone = phoneFolders(ctx).map { it.first }.toSet()
                pf.putStr("sort_off", ((phone + set("sort_folders")) - v).sorted().joinToString("\n"))   // 뺀 폴더
                pf.putStr("sort_folders", (v - phone).sorted().joinToString("\n"))                         // 아직 사진이 없는, 내가 만든 폴더
            }
        /** 확실한 것(같은 때 같은 곳 사진이 그 폴더에 있음)은 새로 찍으면 묻지 않고 옮길지 (기본: 제안만) */
        /** 맞는 폴더가 없는 여행·답사 묶음을 새 폴더로 제안할지 (기본: 아니요 — 여행마다 폴더가 생기지 않게. 곳별로는 장소 탭에서) */
        var newFolders: Boolean get() = pf.bool("sort_new", false); set(v) = pf.putBool("sort_new", v)
        var auto: Boolean get() = pf.bool("sort_auto", false); set(v) = pf.putBool("sort_auto", v)
        var lastMsg: String get() = pf.str("sort_msg", ""); set(v) = pf.putStr("sort_msg", v)
        /** 제안을 만들 때 쓴 기준 (기준이 바뀌면 예전 제안은 지움) */
        var rulesSeen: String get() = pf.str("sort_rules_seen", ""); set(v) = pf.putStr("sort_rules_seen", v)
        /** 지금 기준: 판(앱이 바뀌면 나누는 방식이 바뀌었을 수 있음) + 새 폴더 제안 여부 */
        val rulesNow: String get() = "loc2|" + newFolders
        var lastRun: Long get() = pf.long("sort_last", 0); set(v) = pf.putLong("sort_last", v)
    }

    /** 오류의 까닭 (감싼 오류는 속의 것까지) */
    fun cause(e: Throwable): String { var x = e; while (x.cause != null && x.cause !== x) x = x.cause!!; return (x.message ?: x.javaClass.simpleName) + (if (x !== e) " (${e.javaClass.simpleName})" else "") }

    /** 다른 앱이 만든 사진을 묻지 않고 옮길 수 있나 */
    fun allowed(): Boolean = Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()

    // ---------- 적어 두기 ----------
    private class Db(ctx: Context) : SQLiteOpenHelper(ctx, "sort.db", null, 4) {
        override fun onCreate(d: SQLiteDatabase) {
            // 제안·결정: 사진마다 한 줄. id = 사진 번호(MediaStore). state: 0 옮김 · 1 되돌림 · 3 못 옮김 · 4 제안(기다림) · 5 아니에요(다시 제안 안 함)
            //   grp = 묶음, title = 카드 제목(폴더 이름 또는 새 폴더 이름), neu = 새 폴더, sure = 같은 때 같은 곳 근거, t0·t1 = 묶음의 처음·끝 찍은 때
            d.execSQL("CREATE TABLE s(id INTEGER PRIMARY KEY, name TEXT, src TEXT, dst TEXT, why TEXT, at INTEGER, state INTEGER, err TEXT, grp TEXT, title TEXT, neu INTEGER, sure INTEGER, t0 INTEGER, t1 INTEGER)")
            d.execSQL("CREATE INDEX s_st ON s(state, grp)")
            // 찍은 곳·때 (사진 파일에서 읽은 것). mt = 그때의 바뀐 때 (바뀌면 다시 읽음). 위치가 없으면 lat NULL
            d.execSQL("CREATE TABLE geo(id INTEGER PRIMARY KEY, lat REAL, lon REAL, taken INTEGER, mt INTEGER)")
        }
        // 4: 모습 비교(그림 인식)를 버리고 찍은 곳으로 → 예전 제안은 기준이 달라 모두 버림
        override fun onUpgrade(d: SQLiteDatabase, a: Int, b: Int) { for (t in listOf("s", "ex", "geo")) d.execSQL("DROP TABLE IF EXISTS $t"); onCreate(d) }
    }
    @Volatile private var dbh: Db? = null
    private fun db(ctx: Context) = (dbh ?: synchronized(this) { dbh ?: Db(ctx.applicationContext).also { dbh = it } }).writableDatabase

    class Entry(val id: Long, val name: String, val src: String, val dst: String, val why: String, val at: Long, val state: Int, val err: String, val taken: Long = 0) {
        val uri get() = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
    }
    private const val COLS = "s.id, name, src, dst, why, at, state, err, IFNULL(g.taken, 0)"
    private fun entries(ctx: Context, where: String, args: Array<String>? = null): List<Entry> =
        db(ctx).rawQuery("SELECT $COLS FROM s LEFT JOIN geo g ON g.id = s.id WHERE $where", args).use { c ->
            List(c.count) { c.moveToNext(); Entry(c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getString(3) ?: "", c.getString(4) ?: "", c.getLong(5), c.getInt(6), c.getString(7) ?: "", c.getLong(8)) }
        }
    /** 최근 것 (새것부터) */
    fun recent(ctx: Context, limit: Int, state: Int): List<Entry> = entries(ctx, "state=$state ORDER BY at DESC LIMIT $limit")
    fun count(ctx: Context, state: Int): Int = db(ctx).rawQuery("SELECT COUNT(*) FROM s WHERE state=$state", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    /** 제안 묶음 하나 (카드 하나) */
    class Group(val key: String, val title: String, val dst: String, val isNew: Boolean, val why: String, val sure: Boolean, val from: Long, val to: Long, val entries: List<Entry>)
    /** 제안 묶음들 (새것부터) */
    fun groups(ctx: Context): List<Group> {
        val heads = db(ctx).rawQuery("SELECT grp, MAX(title), MAX(dst), MAX(neu), MAX(why), MAX(sure), MIN(t0), MAX(t1) FROM s WHERE state=$SUGGEST GROUP BY grp ORDER BY MAX(t1) DESC", null).use { c ->
            List(c.count) { c.moveToNext(); arrayOf<Any>(c.getString(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getInt(3) == 1, c.getString(4) ?: "", c.getInt(5) == 1, c.getLong(6), c.getLong(7)) } }
        return heads.map { h -> Group(h[0] as String, h[1] as String, h[2] as String, h[3] as Boolean, h[4] as String, h[5] as Boolean, h[6] as Long, h[7] as Long,
            entries(ctx, "state=$SUGGEST AND grp=? ORDER BY g.taken, s.id", arrayOf(h[0] as String))) }
    }

    /** 앱이 만든 폴더 (따로 고르지 않으면 견주지 않음) */
    val appFolder = Regex("screenshot|screen record|videocapture|video editor|facebook|instagram|kakaotalk|clipped|^gif$|nocrop|instafit|imaging edge|aliexpress|camscanner|^watch$|download|whatsapp|telegram|^line$")

    @Volatile private var pfCache: Pair<Long, List<Pair<String, Int>>>? = null
    /** 휴대폰 안의 사진 폴더 (카메라 폴더를 뺀 DCIM·Pictures 아래) → 장수. 사진 목록을 다 훑으므로 잠깐(20초) 적어 두고 씀 */
    fun phoneFolders(ctx: Context): List<Pair<String, Int>> {
        pfCache?.let { if (System.currentTimeMillis() - it.first < 20_000) return it.second }
        val m = HashMap<String, Int>()
        ctx.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)?.use { c ->
            while (c.moveToNext()) { val r = c.getString(0) ?: continue; if (r != Learn.WATCH && (r.startsWith("DCIM/") || r.startsWith("Pictures/"))) m[r] = (m[r] ?: 0) + 1 } }
        return m.entries.sortedWith(compareBy({ !it.key.startsWith("DCIM/") }, { it.key.lowercase() })).map { it.key to it.value }.also { pfCache = System.currentTimeMillis() to it }
    }

    /** 카메라 폴더에 있는 사진 수 */
    fun cameraCount(ctx: Context): Int = ctx.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns._ID),
        "${MediaStore.MediaColumns.RELATIVE_PATH}=?", arrayOf(Learn.WATCH), null)?.use { it.count } ?: 0

    // ---------- 찍은 곳·때 읽기 ----------
    private class Row(val id: Long, val name: String, val rel: String, val mt: Long, var taken: Long, val added: Long) { var lat = Double.NaN; var lon = Double.NaN }

    /**
     * 사진 안에 적힌 위치와 찍은 때 [lat, lon, taken(ms, 모르면 0)]. 못 읽으면 null.
     * 찍은 때는 사진 안의 것을 먼저 믿음 (휴대폰 목록의 날짜는 옮기거나 복사하면 바뀔 수 있음). 시간대가 안 적혀 있으면 이 휴대폰의 시간대로 봄.
     * ACCESS_MEDIA_LOCATION 권한이 없으면 안드로이드가 위치를 지우고 줌.
     */
    private fun exif(ctx: Context, id: Long): DoubleArray? = try {
        val uri = MediaStore.setRequireOriginal(ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id))
        ctx.contentResolver.openInputStream(uri)?.use { s ->
            val x = android.media.ExifInterface(s)
            val f = FloatArray(2); val has = x.getLatLong(f)
            val t = x.getAttribute(android.media.ExifInterface.TAG_DATETIME_ORIGINAL)?.let { dt ->
                try {
                    val off = x.getAttribute(android.media.ExifInterface.TAG_OFFSET_TIME_ORIGINAL)
                    val fmt = SimpleDateFormat(if (off != null) "yyyy:MM:dd HH:mm:ssXXX" else "yyyy:MM:dd HH:mm:ss", Locale.US)
                    fmt.parse(dt.trim() + (off ?: ""))?.time ?: 0L
                } catch (e: Exception) { 0L }
            } ?: 0L
            doubleArrayOf(if (has) f[0].toDouble() else Double.NaN, if (has) f[1].toDouble() else Double.NaN, t.toDouble())
        }
    } catch (e: Exception) { null }

    /** 사진들의 위치를 채움 (적어 둔 것은 그대로, 새것·바뀐 것만 파일에서 읽음 — 4개씩 함께) */
    private fun locate(ctx: Context, rows: List<Row>, stop: () -> Boolean, onProgress: ((Int, Int) -> Unit)?) {
        val d = db(ctx)
        val known = HashMap<Long, DoubleArray>()   // id → [lat, lon, mt, taken]
        d.rawQuery("SELECT id, lat, lon, mt, taken FROM geo", null).use { c -> while (c.moveToNext()) known[c.getLong(0)] = doubleArrayOf(if (c.isNull(1)) Double.NaN else c.getDouble(1), if (c.isNull(2)) Double.NaN else c.getDouble(2), c.getLong(3).toDouble(), c.getLong(4).toDouble()) }
        val todo = ArrayList<Row>()
        for (r in rows) { val k = known[r.id]; if (k != null && k[2].toLong() == r.mt) { r.lat = k[0]; r.lon = k[1]; if (k[3] > 0) r.taken = k[3].toLong() } else todo += r }
        if (todo.isEmpty()) return
        val done = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(4)
        try {
            for (part in todo.chunked(200)) {
                if (stop()) break
                part.map { r -> pool.submit { if (!stop()) exif(ctx, r.id)?.let { r.lat = it[0]; r.lon = it[1]; if (it[2] > 0) r.taken = it[2].toLong() }; done.incrementAndGet() } }.forEach { it.get() }
                d.beginTransaction()
                try {
                    for (r in part) d.insertWithOnConflict("geo", null, ContentValues().apply {
                        put("id", r.id); put("taken", r.taken); put("mt", r.mt); if (!r.lat.isNaN()) { put("lat", r.lat); put("lon", r.lon) }
                    }, SQLiteDatabase.CONFLICT_REPLACE)
                    d.setTransactionSuccessful()
                } finally { d.endTransaction() }
                onProgress?.invoke(done.get(), todo.size)
            }
        } finally { pool.shutdownNow() }
    }

    // ---------- 새 폴더 이름 ----------
    private val placeNames = HashMap<String, String>()
    /** 그 곳의 이름 (도시·동네). 지명 찾기가 안 되면 빈 글 */
    private fun placeName(ctx: Context, lat: Double, lon: Double): String {
        val k = "%.2f,%.2f".format(Locale.US, lat, lon)
        synchronized(placeNames) { placeNames[k]?.let { return it } }
        val n = try {
            if (!Geocoder.isPresent()) "" else {
                @Suppress("DEPRECATION")
                val a = Geocoder(ctx, Locale.KOREAN).getFromLocation(lat, lon, 1)?.firstOrNull()
                Learn.clean(a?.locality ?: a?.subAdminArea ?: a?.adminArea ?: a?.countryName ?: "")
            }
        } catch (e: Exception) { "" }
        synchronized(placeNames) { placeNames[k] = n }
        return n
    }
    private fun newName(ctx: Context, p: Learn.Plan): String {
        val day = SimpleDateFormat("yyyyMMdd", Locale.KOREA).format(Date(p.from))
        return Learn.clean("$day " + placeName(ctx, p.lat, p.lon))
    }

    // ---------- 옮기기 ----------
    private fun exists(ctx: Context, rel: String, name: String): Boolean =
        ctx.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?", arrayOf(rel, name), null)?.use { it.count > 0 } ?: false

    /** 사진을 다른 폴더로 (파일은 그대로, 자리만). 안 되면 까닭을 던짐 */
    private fun move(ctx: Context, id: Long, name: String, to: String) {
        if (!allowed()) throw IllegalStateException("'모든 파일 접근' 권한이 필요합니다")
        if (exists(ctx, to, name)) throw IllegalStateException("그 폴더에 같은 이름의 사진이 이미 있음")
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
        val first = try {
            if (ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.RELATIVE_PATH, to) }, null, null) > 0) return
            "바뀐 것이 없음"
        } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
        // 둘째 길: 파일 자리를 직접 바꿈 ('모든 파일 접근' 권한으로. 사진 목록은 시스템이 따라 고침)
        @Suppress("DEPRECATION")
        val path = ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            ?: throw IllegalStateException("사진을 찾지 못함 ($first)")
        val src = File(path)
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStorageDirectory(), to.trimEnd('/'))
        if (!dir.isDirectory && !dir.mkdirs()) throw IllegalStateException("폴더를 만들지 못함 ($first)")
        val dst = File(dir, name)
        if (dst.exists()) throw IllegalStateException("그 폴더에 같은 이름의 파일이 이미 있음")
        if (!src.renameTo(dst)) throw IllegalStateException("옮기지 못함 ($first)")
    }

    /** 옮긴 뒤: 카메라 폴더를 백업하고 있었는데 옮긴 곳이 백업 폴더 밖이면 그 폴더도 백업에 넣음 (옮겼다고 백업에서 빠지지 않게) */
    private fun keepBackedUp(ctx: Context, to: String) {
        pfCache = null
        val bk = Backup.Settings(ctx); val b = bk.buckets
        if (Learn.covered(b, Learn.WATCH) && !Learn.covered(b, to)) bk.buckets = b + to
    }

    class Result(val moved: Int, val suggested: Int, val groups: Int, val noGps: Int, val left: Int, val msg: String)
    @Volatile var running = false; private set

    /**
     * 카메라 폴더의 사진을 살펴 제안을 새로 만듦 (아직 결정하지 않은 사진만 — 옮긴 것·아니에요 한 것은 그대로).
     * onlyNew = 새로 찍는 사진 자동 살펴보기 (켠 때 뒤에 들어온 사진만, '확실한 것은 옮김'이면 옮김)
     * onProgress(읽은 장수, 읽을 장수) = 위치를 처음 읽을 때
     */
    fun run(ctx: Context, stop: () -> Boolean = { false }, onlyNew: Boolean = false, onProgress: ((Int, Int) -> Unit)? = null): Result {
        val st = Settings(ctx)
        synchronized(this) { if (running) return Result(0, 0, 0, 0, 0, "이미 살펴보는 중"); running = true }
        try {
            val folders = st.folders
            val since = if (onlyNew) st.since / 1000 else 0
            val cam = ArrayList<Row>(); val placed = ArrayList<Row>()
            ctx.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DATE_MODIFIED,
                    MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.IS_PENDING), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    if (c.getInt(6) == 1) continue
                    val rel = c.getString(2) ?: continue
                    val added = c.getLong(5)
                    val r = Row(c.getLong(0), c.getString(1) ?: "", rel, c.getLong(3), if (c.isNull(4) || c.getLong(4) <= 0) c.getLong(3) * 1000 else c.getLong(4), added)
                    if (rel == Learn.WATCH) { if (added >= since) cam += r } else if (rel in folders) placed += r
                }
            }
            locate(ctx, cam + placed, stop, onProgress)
            if (stop()) return Result(0, 0, 0, 0, 0, "멈춤 — 다시 누르면 이어서 (읽은 것은 남아 있음)")

            val d = db(ctx)
            val decided = HashSet<Long>()
            d.rawQuery("SELECT id FROM s WHERE state<>$SUGGEST", null).use { c -> while (c.moveToNext()) decided += c.getLong(0) }
            val open = cam.filter { it.id !in decided }
            val plans = Learn.plan(open.map { Learn.Spot(it.id, it.lat, it.lon, it.taken) },
                placed.map { Learn.Placed(it.rel, it.lat, it.lon, it.taken) }, TimeZone.getDefault().getOffset(System.currentTimeMillis()).toLong(), st.newFolders)
            val byId = open.associateBy { it.id }
            var moved = 0; var sug = 0
            d.beginTransaction()
            try {
                if (!onlyNew) d.delete("s", "state=$SUGGEST", null)   // 다시 셈 (기준·폴더가 바뀌었을 수 있음)
                for (p in plans) {
                    val title = p.folder?.let { Learn.leaf(it) } ?: newName(ctx, p)
                    val dst = p.folder ?: ("DCIM/" + title.ifEmpty { "새 폴더" } + "/")
                    val grp = "g" + p.ids.first()
                    for (id in p.ids) {
                        val r = byId[id] ?: continue
                        d.insertWithOnConflict("s", null, ContentValues().apply {
                            put("id", id); put("name", r.name); put("src", Learn.WATCH); put("dst", dst); put("why", p.why); put("at", System.currentTimeMillis())
                            put("state", SUGGEST); put("err", ""); put("grp", grp); put("title", title); put("neu", if (p.folder == null) 1 else 0); put("sure", if (p.sure) 1 else 0)
                            put("t0", p.from); put("t1", p.to)
                        }, SQLiteDatabase.CONFLICT_REPLACE)
                        sug++
                    }
                }
                d.setTransactionSuccessful()
            } finally { d.endTransaction() }
            // 새로 찍은 사진: '확실한 것은 옮김'이면 같은 때 같은 곳 근거가 있는 것만 옮김
            if (onlyNew && st.auto && allowed()) for (p in plans) if (p.sure && p.folder != null)
                for (e in entries(ctx, "state=$SUGGEST AND grp=?", arrayOf("g" + p.ids.first()))) if (accept(ctx, e) == null) { moved++; sug-- }
            val noGps = open.count { it.lat.isNaN() || (it.lat == 0.0 && it.lon == 0.0) }
            val left = open.size - sug - moved
            val msg = (if (moved > 0) "옮김 ${moved}장 · " else "") + "제안 ${"%,d".format(sug)}장 (${plans.size}묶음) · 그대로 둔 사진 ${"%,d".format(left)}장 (위치 없음 ${"%,d".format(noGps)}장 포함)"
            st.lastMsg = msg; st.lastRun = System.currentTimeMillis(); st.rulesSeen = st.rulesNow
            return Result(moved, sug, plans.size, noGps, left, msg)
        } catch (e: Throwable) {
            android.util.Log.e("Myphoto", "사진 정리", e)
            return Result(0, 0, 0, 0, 0, "살펴보다 멈췄습니다: ${cause(e)}").also { st.lastMsg = it.msg }
        } finally { running = false }
    }

    /** 제안을 받아들임 (또는 다른 폴더로). 안 되면 까닭 */
    fun accept(ctx: Context, e: Entry, to: String = e.dst): String? = try {
        move(ctx, e.id, e.name, to)
        db(ctx).execSQL("UPDATE s SET state=$MOVED, dst=?, at=${System.currentTimeMillis()} WHERE id=${e.id}", arrayOf(to))
        keepBackedUp(ctx, to)
        null
    } catch (ex: Exception) {
        db(ctx).execSQL("UPDATE s SET state=$FAILED, err=?, at=${System.currentTimeMillis()} WHERE id=${e.id}", arrayOf(ex.message ?: ex.javaClass.simpleName))
        ex.message ?: ex.javaClass.simpleName
    }
    /** 묶음을 옮김 (to 가 있으면 그 폴더로). 옮긴 장수와 못 옮긴 장수 */
    fun acceptGroup(ctx: Context, g: Group, to: String = g.dst): Pair<Int, Int> {
        var ok = 0; var bad = 0
        for (e in entries(ctx, "state=$SUGGEST AND grp=?", arrayOf(g.key))) if (accept(ctx, e, to) == null) ok++ else bad++
        return ok to bad
    }
    /** 새 폴더 이름 바꾸기 */
    fun renameGroup(ctx: Context, g: Group, name: String) {
        db(ctx).execSQL("UPDATE s SET title=?, dst=? WHERE state=$SUGGEST AND grp=?", arrayOf(name, "DCIM/$name/", g.key))
    }
    /** 아니에요: 카메라 폴더에 그대로 두고 다시 제안하지 않음 */
    fun dismiss(ctx: Context, ids: Collection<Long>) {
        val d = db(ctx); for (part in ids.chunked(500)) d.execSQL("UPDATE s SET state=$NO, at=${System.currentTimeMillis()} WHERE id IN (${part.joinToString(",")})")
    }
    /** 제안을 모두 지움 (옮긴 사진 기록·'아니에요' 기록은 그대로) */
    fun clearSuggest(ctx: Context) { db(ctx).delete("s", "state=$SUGGEST", null); Settings(ctx).apply { lastMsg = ""; lastRun = 0 } }   // 처음 화면(살펴보기)으로
    /** 기준이 바뀌었으면 예전 제안을 지움. 지웠으면 true */
    fun dropStale(ctx: Context): Boolean {
        val st = Settings(ctx)
        if (st.rulesSeen == st.rulesNow) return false
        val had = count(ctx, SUGGEST) > 0
        clearSuggest(ctx); st.rulesSeen = st.rulesNow
        return had
    }

    /** '아니에요' 한 것을 모두 다시 제안 받을 수 있게 */
    fun forgetNo(ctx: Context) { db(ctx).delete("s", "state=$NO", null) }

    /** 되돌리기: 옮긴 사진을 원래 폴더로. 다시 제안하지 않게 '되돌림'으로 적어 둠 */
    fun undo(ctx: Context, e: Entry): String? = try {
        // 사진 번호가 그대로면 그 번호로, 아니면 옮긴 폴더에서 이름으로 찾음
        val id = ctx.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?", arrayOf(e.dst, e.name), null)?.use { c -> if (c.moveToFirst()) c.getLong(0) else null }
            ?: throw IllegalStateException("옮긴 폴더에 그 사진이 없습니다 (지웠거나 다른 곳으로 옮김)")
        move(ctx, id, e.name, e.src)
        db(ctx).execSQL("UPDATE s SET state=$UNDONE, at=${System.currentTimeMillis()} WHERE id=${e.id}")
        null
    } catch (ex: Exception) { ex.message ?: ex.javaClass.simpleName }

    // ---------- 알림 ----------
    fun notify(ctx: Context, r: Result) {
        if (r.moved == 0 && r.suggested == 0) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("sort", "사진 정리", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(ctx, 3, Intent(ctx, SortActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val waiting = count(ctx, SUGGEST)
        nm.notify(3, Notification.Builder(ctx, "sort").setSmallIcon(R.drawable.ic_stat).setContentIntent(open).setAutoCancel(true)
            .setContentTitle(if (r.moved > 0) "새 사진 ${r.moved}장을 폴더로 옮겼습니다" else "새 사진 ${waiting}장에 폴더 제안이 있습니다").setContentText("누르면 보기 (되돌릴 수 있음)").build())
    }
}

/**
 * 새로 찍는 사진 자동 살펴보기 (앱이 꺼져 있어도): 사진 저장소가 바뀌면 잠시 뒤. 인터넷은 필요 없음 (백업 예약과 따로).
 * 한 번 불리면 끝나므로 돌 때마다 다시 예약. 휴대폰을 켰을 때·앱을 새로 깔았을 때도 다시 예약.
 */
object SortSchedule {
    private const val JOB_WATCH = 14
    @Volatile var runningJob = 0

    fun schedule(ctx: Context) {
        val js = ctx.getSystemService(JobScheduler::class.java)
        if (!Sort.Settings(ctx).on) { js.cancel(JOB_WATCH); js.cancel(15); return }
        if (runningJob == JOB_WATCH) return   // 같은 번호로 다시 예약하면 돌던 일이 멈춤 → 끝날 때 스스로 다시 예약
        js.schedule(JobInfo.Builder(JOB_WATCH, ComponentName(ctx, SortJob::class.java))
            .addTriggerContentUri(JobInfo.TriggerContentUri(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS))
            .setTriggerContentUpdateDelay(30_000).setTriggerContentMaxDelay(120_000).build())
    }
}

class SortJob : JobService() {
    @Volatile private var stop = false

    override fun onStartJob(p: JobParameters): Boolean {
        stop = false
        Thread {
            SortSchedule.runningJob = p.jobId
            val r = try { Sort.run(this, { stop }, onlyNew = true) } catch (e: Throwable) { null }
            SortSchedule.runningJob = 0
            SortSchedule.schedule(this)   // 새 사진 감시 다시 걸기
            if (r != null) {
                Sort.notify(this, r)
                if (r.moved > 0) BackupSchedule.soon(this, 5_000)   // 옮긴 자리를 백업 기록에 맞춤 (백업이 켜져 있을 때만 돎)
            }
            jobFinished(p, false)
        }.start()
        return true
    }

    override fun onStopJob(p: JobParameters): Boolean { stop = true; return false }
}
