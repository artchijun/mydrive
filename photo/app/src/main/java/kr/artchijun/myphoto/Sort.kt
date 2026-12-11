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
 * 동영상도 사진과 똑같이 나눔 (0.5.22~): 위치는 동영상 안의 위치 정보, 없으면 앞뒤 30분 안에 찍은 사진의 위치를 따름.
 * 모든 계산은 휴대폰 안에서 (사진이 밖으로 나가지 않음). 새 폴더 이름의 장소 이름만 안드로이드 지명 찾기(인터넷)를 씀 — 안 되면 날짜만.
 * 다른 앱(카메라)이 만든 사진을 묻지 않고 옮기려면 '모든 파일 접근' 권한이 필요 (안드로이드 11 이상).
 */
object Sort {
    const val MOVED = 0; const val UNDONE = 1; const val FAILED = 3; const val SUGGEST = 4; const val NO = 5

    // ---------- 사진 + 동영상 ----------
    /** 사진·동영상을 함께 보는 목록 (번호는 사진·동영상이 겹치지 않음) */
    val FILES: android.net.Uri get() = MediaStore.Files.getContentUri("external")
    /** 사진과 동영상만 */
    const val MEDIA = "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE},${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO})"
    /** 사진이면 사진 목록의, 동영상이면 동영상 목록의 주소 (썸네일·옮기기에 씀) */
    fun uriOf(id: Long, video: Boolean): android.net.Uri =
        ContentUris.withAppendedId(if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
    /** 번호들 가운데 동영상인 것 (읽어 둔 기록으로) */
    fun videos(ctx: Context, ids: Collection<Long>): Set<Long> {
        val out = HashSet<Long>()
        try { for (part in ids.chunked(500)) db(ctx).rawQuery("SELECT id FROM geo WHERE vid=1 AND id IN (${part.joinToString(",")})", null).use { c -> while (c.moveToNext()) out += c.getLong(0) } } catch (e: Exception) { }
        return out
    }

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
                return (phone + set("sort_folders")).toSet() - off - sources
            }
            set(v) {
                val phone = phoneFolders(ctx).map { it.first }.toSet()
                pf.putStr("sort_off", ((phone + set("sort_folders")) - v).sorted().joinToString("\n"))   // 뺀 폴더
                pf.putStr("sort_folders", (v - phone).sorted().joinToString("\n"))                         // 아직 사진이 없는, 내가 만든 폴더
            }
        /** 정리할 폴더: 여기 바로 있는 사진만 옮김 (기본: DCIM/Camera 하나). 이 폴더들은 옮길 곳(견줄 폴더)이 되지 않음 */
        var sources: Set<String>
            get() = pf.str("sort_src", Learn.WATCH).split('\n').filter { it.isNotEmpty() }.toSet().ifEmpty { setOf(Learn.WATCH) }
            set(v) = pf.putStr("sort_src", v.sorted().joinToString("\n"))
        /** 확실한 것(같은 때 같은 곳 사진이 그 폴더에 있음)은 새로 찍으면 묻지 않고 옮길지 (기본: 제안만) */
        var auto: Boolean get() = pf.bool("sort_auto", false); set(v) = pf.putBool("sort_auto", v)
        var lastMsg: String get() = pf.str("sort_msg", ""); set(v) = pf.putStr("sort_msg", v)
        /** 제안을 만들 때 쓴 기준 (기준이 바뀌면 예전 제안은 지움) */
        var rulesSeen: String get() = pf.str("sort_rules_seen", ""); set(v) = pf.putStr("sort_rules_seen", v)
        /** 지금 기준: 판(앱이 바뀌면 나누는 방식이 바뀌었을 수 있음) */
        val rulesNow: String get() = "loc3"
        var lastRun: Long get() = pf.long("sort_last", 0); set(v) = pf.putLong("sort_last", v)
    }

    /** 오류의 까닭 (감싼 오류는 속의 것까지) */
    fun cause(e: Throwable): String { var x = e; while (x.cause != null && x.cause !== x) x = x.cause!!; return (x.message ?: x.javaClass.simpleName) + (if (x !== e) " (${e.javaClass.simpleName})" else "") }

    /** 다른 앱이 만든 사진을 묻지 않고 옮길 수 있나 */
    fun allowed(): Boolean = Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()

    // ---------- 적어 두기 ----------
    private class Db(ctx: Context) : SQLiteOpenHelper(ctx, "sort.db", null, 7) {
        override fun onCreate(d: SQLiteDatabase) {
            // 제안·결정: 사진마다 한 줄. id = 사진 번호(MediaStore). state: 0 옮김 · 1 되돌림 · 3 못 옮김 · 4 제안(기다림) · 5 아니에요(다시 제안 안 함)
            //   grp = 묶음, title = 카드 제목(폴더 이름 또는 새 폴더 이름), neu = 새 폴더, sure = 같은 때 같은 곳 근거, t0·t1 = 묶음의 처음·끝 찍은 때
            d.execSQL("CREATE TABLE s(id INTEGER PRIMARY KEY, name TEXT, src TEXT, dst TEXT, why TEXT, at INTEGER, state INTEGER, err TEXT, grp TEXT, title TEXT, neu INTEGER, sure INTEGER, t0 INTEGER, t1 INTEGER)")
            d.execSQL("CREATE INDEX s_st ON s(state, grp)")
            // 찍은 곳·때 (사진 파일에서 읽은 것). mt = 그때의 바뀐 때 (바뀌면 다시 읽음). 위치가 없으면 lat NULL
            d.execSQL("CREATE TABLE geo(id INTEGER PRIMARY KEY, lat REAL, lon REAL, taken INTEGER, mt INTEGER)")
            v5(d); v6(d); v7(d)
        }
        // 7: 동영상 (vid 1 = 동영상, dur = 길이 ms)
        private fun v7(d: SQLiteDatabase) { d.execSQL("ALTER TABLE geo ADD COLUMN vid INTEGER DEFAULT 0"); d.execSQL("ALTER TABLE geo ADD COLUMN dur INTEGER DEFAULT 0") }
        // 6: 자세한 곳 이름(시설·동네)을 적어 둠 — 지명 찾기는 1초에 한 번만 물을 수 있어서. k = "위도,경도"(약 100m)
        private fun v6(d: SQLiteDatabase) { d.execSQL("CREATE TABLE IF NOT EXISTS names(k TEXT PRIMARY KEY, name TEXT, at INTEGER)") }
        // 5: 제안의 갈래(kind 0 같은 때 · 1 곳 규칙 · 2 여행), 고를 폴더들(cands), 사진마다 붙는 말(tag: 그날 근거·도시)
        //    곳 규칙 표 r: state 0 짝 후보 · 1 규칙 · 2 아니에요. folders 는 줄바꿈으로, sample 은 보기 사진 번호들
        private fun v5(d: SQLiteDatabase) {
            for (c in listOf("kind INTEGER DEFAULT 0", "cands TEXT", "tag TEXT", "rule INTEGER DEFAULT 0")) d.execSQL("ALTER TABLE s ADD COLUMN $c")
            d.execSQL("CREATE TABLE r(id INTEGER PRIMARY KEY AUTOINCREMENT, lat REAL, lon REAL, folders TEXT, state INTEGER, name TEXT, at INTEGER, total INTEGER, days INTEGER, t0 INTEGER, t1 INTEGER, sample TEXT)")
        }
        // 4: 모습 비교(그림 인식)를 버리고 찍은 곳으로 → 예전 제안은 기준이 달라 모두 버림. 5: 열·표만 더함 (옮긴 기록은 그대로)
        override fun onUpgrade(d: SQLiteDatabase, a: Int, b: Int) {
            if (a < 4) { for (t in listOf("s", "ex", "geo", "r")) d.execSQL("DROP TABLE IF EXISTS $t"); onCreate(d) } else { if (a < 5) v5(d); if (a < 6) v6(d); if (a < 7) v7(d) }
        }
    }
    @Volatile private var dbh: Db? = null
    private fun db(ctx: Context) = (dbh ?: synchronized(this) { dbh ?: Db(ctx.applicationContext).also { dbh = it } }).writableDatabase

    /** dst = 옮길 곳 (곳 규칙에서 아직 안 고른 날은 빈 글), tag = 그날의 근거·도시 */
    class Entry(val id: Long, val name: String, val src: String, val dst: String, val why: String, val at: Long, val state: Int, val err: String, val taken: Long = 0, val tag: String = "",
                val video: Boolean = false, val dur: Long = 0) {
        val uri get() = uriOf(id, video)
    }
    private const val COLS = "s.id, name, src, dst, why, at, state, err, IFNULL(g.taken, 0), IFNULL(tag, ''), IFNULL(g.vid, 0), IFNULL(g.dur, 0)"
    private fun entries(ctx: Context, where: String, args: Array<String>? = null): List<Entry> =
        db(ctx).rawQuery("SELECT $COLS FROM s LEFT JOIN geo g ON g.id = s.id WHERE $where", args).use { c ->
            List(c.count) { c.moveToNext(); Entry(c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getString(3) ?: "", c.getString(4) ?: "", c.getLong(5), c.getInt(6), c.getString(7) ?: "", c.getLong(8), c.getString(9), c.getInt(10) == 1, c.getLong(11)) }
        }
    /** 최근 것 (새것부터) */
    fun recent(ctx: Context, limit: Int, state: Int): List<Entry> = entries(ctx, "state=$state ORDER BY at DESC LIMIT $limit")
    fun count(ctx: Context, state: Int): Int = db(ctx).rawQuery("SELECT COUNT(*) FROM s WHERE state=$state", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    /** 제안 묶음 하나 (카드 하나) */
    /** kind = Learn.SAME·RULE·TRIP, cands = 곳 규칙의 폴더들 (날짜마다 이 가운데 고름) */
    class Group(val key: String, val title: String, val dst: String, val isNew: Boolean, val why: String, val sure: Boolean, val from: Long, val to: Long, val entries: List<Entry>,
                val kind: Int = Learn.SAME, val cands: List<String> = emptyList(), val rule: Long = 0)
    /** 제안 묶음들 (새것부터) */
    fun groups(ctx: Context): List<Group> {
        val heads = db(ctx).rawQuery("SELECT grp, MAX(title), MAX(dst), MAX(neu), MAX(why), MAX(sure), MIN(t0), MAX(t1), MAX(kind), MAX(cands), MAX(rule) FROM s WHERE state=$SUGGEST GROUP BY grp ORDER BY MAX(t1) DESC", null).use { c ->
            List(c.count) { c.moveToNext(); arrayOf<Any>(c.getString(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getInt(3) == 1, c.getString(4) ?: "", c.getInt(5) == 1, c.getLong(6), c.getLong(7), c.getInt(8), c.getString(9) ?: "", c.getLong(10)) } }
        return heads.map { h -> Group(h[0] as String, h[1] as String, h[2] as String, h[3] as Boolean, h[4] as String, h[5] as Boolean, h[6] as Long, h[7] as Long,
            entries(ctx, "state=$SUGGEST AND grp=? ORDER BY g.taken, s.id", arrayOf(h[0] as String)), h[8] as Int, (h[9] as String).split('\n').filter { it.isNotEmpty() }, h[10] as Long) }
    }

    /** 서버의 자리: 사진 번호 → (서버 경로, 백업됨). 백업 기록에 없으면 빠짐 */
    fun serverOf(ctx: Context, es: Collection<Entry>): Map<Long, Pair<String, Boolean>> {
        val out = HashMap<Long, Pair<String, Boolean>>()
        try {
            val d = Backup.db(ctx)
            // 백업 기록의 번호 = 사진 번호×2 (+1 이면 동영상)
            for (part in es.chunked(500)) d.rawQuery("SELECT id, srv_path, state FROM media WHERE id IN (${part.joinToString(",") { (it.id * 2 + if (it.video) 1 else 0).toString() }})", null).use { c ->
                while (c.moveToNext()) out[c.getLong(0) / 2] = (c.getString(1) ?: "") to (c.getInt(2) == Backup.DONE) }
        } catch (e: Exception) { }
        return out
    }

    /** 앱이 만든 폴더 (따로 고르지 않으면 견주지 않음) */
    val appFolder = Regex("screenshot|screen record|videocapture|video editor|facebook|instagram|kakaotalk|clipped|^gif$|nocrop|instafit|imaging edge|aliexpress|camscanner|^watch$|download|whatsapp|telegram|^line$")

    @Volatile private var pfCache: Pair<Long, List<Pair<String, Int>>>? = null
    /** 휴대폰 안의 사진 폴더 (카메라 폴더를 뺀 DCIM·Pictures 아래) → 장수. 사진 목록을 다 훑으므로 잠깐(20초) 적어 두고 씀 */
    fun phoneFolders(ctx: Context): List<Pair<String, Int>> {
        pfCache?.let { if (System.currentTimeMillis() - it.first < 20_000) return it.second }
        val m = HashMap<String, Int>()
        ctx.contentResolver.query(FILES, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), MEDIA, null, null)?.use { c ->
            while (c.moveToNext()) { val r = c.getString(0) ?: continue; if (r != Learn.WATCH && (r.startsWith("DCIM/") || r.startsWith("Pictures/"))) m[r] = (m[r] ?: 0) + 1 } }
        return m.entries.sortedWith(compareBy({ !it.key.startsWith("DCIM/") }, { it.key.lowercase() })).map { it.key to it.value }.also { pfCache = System.currentTimeMillis() to it }
    }

    /** 정리할 폴더들에 있는 사진 수 */
    fun cameraCount(ctx: Context): Int = Settings(ctx).sources.sumOf { src -> ctx.contentResolver.query(FILES, arrayOf(MediaStore.MediaColumns._ID),
        "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND $MEDIA", arrayOf(src), null)?.use { it.count } ?: 0 }

    /** 사진이 있는 모든 폴더 → 장수 (정리할 폴더 고르기용) */
    fun allFolders(ctx: Context): List<Pair<String, Int>> {
        val m = HashMap<String, Int>()
        ctx.contentResolver.query(FILES, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), MEDIA, null, null)?.use { c ->
            while (c.moveToNext()) { val r = c.getString(0) ?: continue; m[r] = (m[r] ?: 0) + 1 } }
        return m.entries.sortedBy { it.key.lowercase() }.map { it.key to it.value }
    }

    // ---------- 찍은 곳·때 읽기 ----------
    private class Row(val id: Long, val name: String, val rel: String, val mt: Long, var taken: Long, val added: Long, val video: Boolean = false, var dur: Long = 0) {
        var lat = Double.NaN; var lon = Double.NaN
        val hasLoc get() = !lat.isNaN() && !(lat == 0.0 && lon == 0.0)
    }

    /**
     * 사진 안에 적힌 위치와 찍은 때 [lat, lon, taken(ms, 모르면 0)]. 못 읽으면 null.
     * 찍은 때는 사진 안의 것을 먼저 믿음 (휴대폰 목록의 날짜는 옮기거나 복사하면 바뀔 수 있음). 시간대가 안 적혀 있으면 이 휴대폰의 시간대로 봄.
     * ACCESS_MEDIA_LOCATION 권한이 없으면 안드로이드가 위치를 지우고 줌.
     */
    private fun exif(ctx: Context, id: Long, video: Boolean = false): DoubleArray? = if (video) clip(ctx, id) else try {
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

    /**
     * 동영상 안에 적힌 위치 [lat, lon, taken(0: 목록의 날짜를 씀), 길이 ms]. 위치는 "+37.5665+126.9780/" 꼴 (ISO 6709).
     * 위치가 없으면 lat·lon NaN.
     */
    private fun clip(ctx: Context, id: Long): DoubleArray? {
        val m = android.media.MediaMetadataRetriever()
        return try {
            m.setDataSource(ctx, MediaStore.setRequireOriginal(uriOf(id, true)))
            val dur = m.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val ll = m.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_LOCATION)?.let { iso6709(it) }
            doubleArrayOf(ll?.first ?: Double.NaN, ll?.second ?: Double.NaN, 0.0, dur.toDouble())
        } catch (e: Exception) { null } finally { try { m.release() } catch (e: Exception) { } }
    }
    /** "+37.5665+126.9780/" · "-33.8688+151.2093+012.3/" → (위도, 경도) */
    fun iso6709(s: String): Pair<Double, Double>? {
        val r = Regex("([+-]\\d+(?:\\.\\d+)?)([+-]\\d+(?:\\.\\d+)?)").find(s) ?: return null
        val lat = r.groupValues[1].toDoubleOrNull() ?: return null; val lon = r.groupValues[2].toDoubleOrNull() ?: return null
        return if (lat in -90.0..90.0 && lon in -180.0..180.0) lat to lon else null
    }

    /** 위치가 없는 동영상: 앞뒤 30분 안에 찍은 (위치 있는) 사진 가운데 가장 가까운 때의 위치를 빌림 → 그 사진들과 같은 묶음으로 */
    private fun borrow(rows: List<Row>, pool: List<Row>) {
        val known = pool.filter { !it.video && it.hasLoc && it.taken > 0 }.sortedBy { it.taken }
        if (known.isEmpty()) return
        val ts = LongArray(known.size) { known[it].taken }
        for (r in rows) {
            if (!r.video || r.hasLoc || r.taken <= 0) continue
            var i = java.util.Arrays.binarySearch(ts, r.taken); if (i < 0) i = -i - 1
            val best = listOfNotNull(known.getOrNull(i - 1), known.getOrNull(i)).minByOrNull { kotlin.math.abs(it.taken - r.taken) } ?: continue
            if (kotlin.math.abs(best.taken - r.taken) <= 30 * 60_000L) { r.lat = best.lat; r.lon = best.lon }
        }
    }
    /** 시험용: (찍은 때, 동영상, [위도, 경도]) 목록 → 빌린 뒤의 위치 */
    fun borrowForTest(rows: List<Triple<Long, Boolean, DoubleArray>>): List<Pair<Double, Double>> {
        val rs = rows.mapIndexed { i, (t, v, ll) -> Row(i.toLong(), "", "", 0, t, 0, v).apply { lat = ll[0]; lon = ll[1] } }
        borrow(rs, rs); return rs.map { it.lat to it.lon }
    }

    /** 사진들의 위치를 채움 (적어 둔 것은 그대로, 새것·바뀐 것만 파일에서 읽음 — 4개씩 함께) */
    private fun locate(ctx: Context, rows: List<Row>, stop: () -> Boolean, onProgress: ((Int, Int) -> Unit)?) {
        val d = db(ctx)
        val known = HashMap<Long, DoubleArray>()   // id → [lat, lon, mt, taken, dur]
        d.rawQuery("SELECT id, lat, lon, mt, taken, IFNULL(dur, 0) FROM geo", null).use { c -> while (c.moveToNext()) known[c.getLong(0)] = doubleArrayOf(if (c.isNull(1)) Double.NaN else c.getDouble(1), if (c.isNull(2)) Double.NaN else c.getDouble(2), c.getLong(3).toDouble(), c.getLong(4).toDouble(), c.getLong(5).toDouble()) }
        val todo = ArrayList<Row>()
        for (r in rows) { val k = known[r.id]; if (k != null && k[2].toLong() == r.mt) { r.lat = k[0]; r.lon = k[1]; if (k[3] > 0) r.taken = k[3].toLong(); if (k[4] > 0) r.dur = k[4].toLong() } else todo += r }
        if (todo.isEmpty()) return
        val done = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(4)
        try {
            for (part in todo.chunked(200)) {
                if (stop()) break
                part.map { r -> pool.submit { if (!stop()) exif(ctx, r.id, r.video)?.let { r.lat = it[0]; r.lon = it[1]; if (it[2] > 0) r.taken = it[2].toLong(); if (it.size > 3 && it[3] > 0) r.dur = it[3].toLong() }; done.incrementAndGet() } }.forEach { it.get() }
                d.beginTransaction()
                try {
                    for (r in part) d.insertWithOnConflict("geo", null, ContentValues().apply {
                        put("id", r.id); put("taken", r.taken); put("mt", r.mt); put("vid", if (r.video) 1 else 0); put("dur", r.dur); if (!r.lat.isNaN()) { put("lat", r.lat); put("lon", r.lon) }
                    }, SQLiteDatabase.CONFLICT_REPLACE)
                    d.setTransactionSuccessful()
                } finally { d.endTransaction() }
                onProgress?.invoke(done.get(), todo.size)
            }
        } finally { pool.shutdownNow() }
    }

    // ---------- 지명 ----------
    private val placeNames = HashMap<String, Pair<String, String>>()
    /** 그 곳의 (도시·동네, 나라). 지명 찾기(인터넷)가 안 되면 빈 글 */
    private fun place(ctx: Context, lat: Double, lon: Double): Pair<String, String> {
        val k = "%.2f,%.2f".format(Locale.US, lat, lon)
        synchronized(placeNames) { placeNames[k]?.let { return it } }
        val n = try {
            if (!Geocoder.isPresent()) "" to "" else {
                @Suppress("DEPRECATION")
                val a = Geocoder(ctx, Locale.KOREAN).getFromLocation(lat, lon, 1)?.firstOrNull()
                Learn.clean(a?.locality ?: a?.subAdminArea ?: a?.adminArea ?: "") to Learn.clean(a?.countryName ?: "")
            }
        } catch (e: Exception) { "" to "" }
        synchronized(placeNames) { placeNames[k] = n }
        return n
    }
    fun placeName(ctx: Context, lat: Double, lon: Double): String = place(ctx, lat, lon).let { it.first.ifEmpty { it.second } }

    private val osmLock = Any()
    @Volatile private var osmLast = 0L
    @Volatile private var osmLeft = 120          // 한 번 살펴볼 때 새로 물을 수 있는 수 (나머지는 다음에)
    /**
     * 그 자리의 자세한 이름: 시설(학교·건물·명소) 이름, 없으면 구·동 (예: 서울시립대학교 / 동대문구 전농동).
     * OpenStreetMap 지명 찾기(무료)를 1초에 한 번만 묻고, 찾은 것은 적어 둠. 안 되면 빈 글.
     */
    fun spotName(ctx: Context, lat: Double, lon: Double): String {
        val k = "2|%.3f,%.3f".format(Locale.US, lat, lon)   // 2| = 가게 이름을 빼기로 한 뒤의 이름
        db(ctx).rawQuery("SELECT name FROM names WHERE k=?", arrayOf(k)).use { c -> if (c.moveToFirst()) return c.getString(0) ?: "" }
        if (osmLeft <= 0) return ""
        osmLeft--
        val n = osm(lat, lon) ?: return ""
        db(ctx).insertWithOnConflict("names", null, ContentValues().apply { put("k", k); put("name", n); put("at", System.currentTimeMillis()) }, SQLiteDatabase.CONFLICT_REPLACE)
        return n
    }
    private fun osm(lat: Double, lon: Double): String? = try {
        synchronized(osmLock) { val w = 1100 - (System.currentTimeMillis() - osmLast); if (w > 0) Thread.sleep(w); osmLast = System.currentTimeMillis() }
        val u = java.net.URL("https://nominatim.openstreetmap.org/reverse?format=jsonv2&zoom=18&addressdetails=1&accept-language=ko,en&lat=" +
            "%.6f".format(Locale.US, lat) + "&lon=" + "%.6f".format(Locale.US, lon))
        val c = u.openConnection() as java.net.HttpURLConnection
        c.setRequestProperty("User-Agent", "Myphoto/0.5 (personal photo sorter; https://github.com/artchijun/mydrive)")
        c.connectTimeout = 8000; c.readTimeout = 8000
        val o = org.json.JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        val a = o.optJSONObject("address") ?: org.json.JSONObject()
        fun first(vararg ks: String) = ks.map { a.optString(it) }.firstOrNull { it.isNotBlank() }.orEmpty()
        val name = o.optString("name")
        // 이름으로 쓸 만한 곳만: 학교·연구소·명소·공원·이름 있는 건물 (가게·약국·식당 같은 것은 동네 이름으로)
        val cat = o.optString("category"); val type = o.optString("type")
        val poi = name.isNotBlank() && (cat in setOf("tourism", "historic", "leisure", "building") ||
            (cat == "office" && type in setOf("research", "educational_institution", "government", "architect")) ||
            (cat == "amenity" && type in setOf("university", "college", "school", "kindergarten", "hospital", "place_of_worship", "theatre", "arts_centre",
                "library", "townhall", "community_centre", "research_institute", "conference_centre", "exhibition_centre", "museum")))
        val area = listOf(first("borough", "city_district", "suburb", "town", "city", "village", "county"), first("quarter", "neighbourhood", "hamlet"))
            .filter { it.isNotEmpty() }.distinct().joinToString(" ")
        Learn.clean(if (poi) name else area.ifEmpty { name })
    } catch (e: Exception) { null }
    /** 곳 규칙·짝 후보의 이름: 자세한 이름, 안 되면 도시 */
    fun ruleName(ctx: Context, lat: Double, lon: Double): String = spotName(ctx, lat, lon).ifEmpty { placeName(ctx, lat, lon) }
    /** 여행 폴더 이름 "yyyyMMdd 나라 여행" (집과 같은 나라면 가장 많이 찍은 도시) + 날마다 도시 */
    private fun tripName(ctx: Context, p: Learn.Plan, homeCountry: String): Pair<String, Map<Long, String>> {
        val day = SimpleDateFormat("yyyyMMdd", Locale.KOREA).format(Date(p.from))
        val per = p.days.associate { it.key to place(ctx, it.lat, it.lon) }
        // 날마다: 도시 · 그 자리 이름 (예: Granada · 알람브라)
        val tag = p.days.associate { dd -> val city = per[dd.key]?.first.orEmpty(); val sp = spotName(ctx, dd.lat, dd.lon)
            dd.key to listOf(city, sp).filter { it.isNotEmpty() }.distinct().joinToString(" · ") }
        val abroad = per.values.map { it.second }.filter { it.isNotEmpty() && it != homeCountry }
        val where = abroad.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
            ?: p.days.maxByOrNull { it.ids.size }?.let { per[it.key]?.first }.orEmpty()
        return Learn.clean("$day ${where.ifEmpty { "" }} 여행".replace("  ", " ")) to tag
    }

    // ---------- 옮기기 ----------
    private fun exists(ctx: Context, rel: String, name: String): Boolean =
        ctx.contentResolver.query(FILES, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?", arrayOf(rel, name), null)?.use { it.count > 0 } ?: false

    /** 사진을 다른 폴더로 (파일은 그대로, 자리만). 안 되면 까닭을 던짐 */
    private fun move(ctx: Context, id: Long, name: String, to: String, video: Boolean = false) {
        if (!allowed()) throw IllegalStateException("'모든 파일 접근' 권한이 필요합니다")
        if (exists(ctx, to, name)) throw IllegalStateException("그 폴더에 같은 이름의 사진이 이미 있음")
        val uri = uriOf(id, video)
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
        if (Settings(ctx).sources.any { Learn.covered(b, it) } && !Learn.covered(b, to)) bk.buckets = b + to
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
            val folders = st.folders; val sources = st.sources
            val since = if (onlyNew) st.since / 1000 else 0
            val cam = ArrayList<Row>(); val placed = ArrayList<Row>()
            ctx.contentResolver.query(FILES,
                arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DATE_MODIFIED,
                    MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.IS_PENDING, MediaStore.Files.FileColumns.MEDIA_TYPE, MediaStore.MediaColumns.DURATION), MEDIA, null, null)?.use { c ->
                while (c.moveToNext()) {
                    if (c.getInt(6) == 1) continue
                    val rel = c.getString(2) ?: continue
                    val added = c.getLong(5)
                    val r = Row(c.getLong(0), c.getString(1) ?: "", rel, c.getLong(3), if (c.isNull(4) || c.getLong(4) <= 0) c.getLong(3) * 1000 else c.getLong(4), added,
                        c.getInt(7) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO, if (c.isNull(8)) 0 else c.getLong(8))
                    if (rel in sources) { if (added >= since) cam += r } else if (rel in folders) placed += r
                }
            }
            locate(ctx, cam + placed, stop, onProgress)
            borrow(cam, cam + placed)   // 위치 없는 동영상 → 앞뒤 30분 사진의 위치
            osmLeft = 120
            if (stop()) return Result(0, 0, 0, 0, 0, "멈춤 — 다시 누르면 이어서 (읽은 것은 남아 있음)")

            val d = db(ctx)
            val tz = TimeZone.getDefault().getOffset(System.currentTimeMillis()).toLong()
            val pls = placed.map { Learn.Placed(it.rel, it.lat, it.lon, it.taken, it.id) }
            // 곳↔폴더 짝 후보를 새로 찾음 (전체를 살필 때만 — 규칙·'아니에요'가 있는 곳은 건너뜀)
            if (!onlyNew) {
                d.delete("r", "state=0", null)
                val known = places(ctx, -1).map { it.lat to it.lon }
                for (h in Learn.pairs(pls, known, tz).take(20)) d.insert("r", null, ContentValues().apply {
                    put("lat", h.lat); put("lon", h.lon); put("folders", h.folders.joinToString("\n") { "${it.first}\t${it.second}" }); put("state", 0)
                    put("name", ruleName(ctx, h.lat, h.lon)); put("at", System.currentTimeMillis()); put("total", h.total); put("days", h.days)
                    put("t0", h.from); put("t1", h.to); put("sample", h.sample.joinToString(",") { it.id.toString() })
                })
            }
            val rules = places(ctx, 1).map { Learn.Rule(it.id, it.lat, it.lon, it.folders) }
            val ruleName = places(ctx, 1).associate { it.id to it.name }

            val decided = HashSet<Long>()
            d.rawQuery("SELECT id FROM s WHERE state<>$SUGGEST", null).use { c -> while (c.moveToNext()) decided += c.getLong(0) }
            if (onlyNew) d.rawQuery("SELECT id FROM s WHERE state=$SUGGEST", null).use { c -> while (c.moveToNext()) decided += c.getLong(0) }   // 이미 제안한 것은 그대로
            val open = cam.filter { it.id !in decided }
            val plans = Learn.plan(open.map { Learn.Spot(it.id, it.lat, it.lon, it.taken) }, pls, rules, tz)
            // 집이 있는 나라 (여행 이름에 나라를 붙일지): 사진이 가장 많은 곳
            val homeCountry by lazy {
                (cam + placed).filter { !it.lat.isNaN() && !(it.lat == 0.0 && it.lon == 0.0) }.groupingBy { Math.round(it.lat * 10) to Math.round(it.lon * 10) }.eachCount()
                    .maxByOrNull { it.value }?.key?.let { place(ctx, it.first / 10.0, it.second / 10.0).second }.orEmpty()
            }
            val byId = open.associateBy { it.id }
            var moved = 0; var sug = 0
            // 이름(지명)은 인터넷을 쓰므로 저장 전에 미리
            val named = plans.map { p ->
                when (p.kind) {
                    Learn.TRIP -> tripName(ctx, p, homeCountry).let { (t, tags) -> Triple(t, "DCIM/" + t + "/", p.days.flatMap { dd -> dd.ids.map { it to (tags[dd.key] ?: "") } }.toMap()) }
                    Learn.RULE -> Triple((ruleName[p.ruleId] ?: "").ifEmpty { "이 곳" }, p.folder ?: "",
                        p.days.flatMap { dd -> dd.ids.map { it to dd.note } }.toMap())
                    else -> Triple(Learn.leaf(p.folder!!), p.folder, emptyMap())
                }
            }
            d.beginTransaction()
            try {
                if (!onlyNew) d.delete("s", "state=$SUGGEST", null)   // 다시 셈 (기준·폴더가 바뀌었을 수 있음)
                for ((i, p) in plans.withIndex()) {
                    val (title, dst, tags) = named[i]
                    val pickOf = p.days.flatMap { dd -> dd.ids.map { it to (dd.pick ?: "") } }.toMap()
                    val grp = "g" + p.ids.first()
                    for (id in p.ids) {
                        val r = byId[id] ?: continue
                        d.insertWithOnConflict("s", null, ContentValues().apply {
                            put("id", id); put("name", r.name); put("src", r.rel); put("dst", if (p.kind == Learn.RULE) pickOf[id] ?: "" else dst); put("why", p.why); put("at", System.currentTimeMillis())
                            put("state", SUGGEST); put("err", ""); put("grp", grp); put("title", title); put("neu", if (p.kind == Learn.TRIP) 1 else 0); put("sure", if (p.sure) 1 else 0)
                            put("t0", p.from); put("t1", p.to); put("kind", p.kind); put("cands", p.cands.joinToString("\n")); put("tag", tags[id] ?: ""); put("rule", p.ruleId)
                        }, SQLiteDatabase.CONFLICT_REPLACE)
                        sug++
                    }
                }
                d.setTransactionSuccessful()
            } finally { d.endTransaction() }
            // 새로 찍은 사진: '확실한 것은 옮김'이면 같은 때 같은 곳 근거가 있는 것만 옮김
            if (onlyNew && st.auto && allowed()) for (p in plans) if (p.sure && p.folder != null && p.kind != Learn.TRIP)
                for (e in entries(ctx, "state=$SUGGEST AND grp=?", arrayOf("g" + p.ids.first()))) if (accept(ctx, e) == null) { moved++; sug-- }
            val noGps = open.count { !it.hasLoc }
            val left = open.size - sug - moved
            val msg = (if (moved > 0) "옮김 ${moved}장 · " else "") + "제안 ${"%,d".format(sug)}장 (${plans.size}묶음) · 그대로 둔 것 ${"%,d".format(left)}장 (위치 없음 ${"%,d".format(noGps)}장 포함)"
            st.lastMsg = msg; st.lastRun = System.currentTimeMillis(); st.rulesSeen = st.rulesNow
            return Result(moved, sug, plans.size, noGps, left, msg)
        } catch (e: Throwable) {
            android.util.Log.e("Myphoto", "사진 정리", e)
            return Result(0, 0, 0, 0, 0, "살펴보다 멈췄습니다: ${cause(e)}").also { st.lastMsg = it.msg }
        } finally { running = false }
    }

    /** 제안을 받아들임 (또는 다른 폴더로). 안 되면 까닭 */
    fun accept(ctx: Context, e: Entry, to: String = e.dst): String? = try {
        move(ctx, e.id, e.name, to, e.video)
        db(ctx).execSQL("UPDATE s SET state=$MOVED, dst=?, at=${System.currentTimeMillis()} WHERE id=${e.id}", arrayOf(to))
        keepBackedUp(ctx, to)
        null
    } catch (ex: Exception) {
        db(ctx).execSQL("UPDATE s SET state=$FAILED, err=?, at=${System.currentTimeMillis()} WHERE id=${e.id}", arrayOf(ex.message ?: ex.javaClass.simpleName))
        ex.message ?: ex.javaClass.simpleName
    }
    /** 묶음을 옮김 (to 가 있으면 모두 그 폴더로, 없으면 사진마다 고른 곳으로 — 아직 안 고른 날은 남겨 둠). 옮긴 장수와 못 옮긴 장수 */
    fun acceptGroup(ctx: Context, g: Group, to: String? = null): Pair<Int, Int> {
        var ok = 0; var bad = 0
        for (e in entries(ctx, "state=$SUGGEST AND grp=?", arrayOf(g.key))) {
            val dst = to ?: e.dst
            if (dst.isEmpty()) continue
            if (accept(ctx, e, dst) == null) ok++ else bad++
        }
        return ok to bad
    }
    /** 곳 규칙 카드: 이 사진들(그날)을 이 폴더로 고름 (빈 글이면 고르지 않음) */
    fun pickDay(ctx: Context, ids: Collection<Long>, folder: String) {
        val d = db(ctx); for (part in ids.chunked(500)) d.execSQL("UPDATE s SET dst=? WHERE state=$SUGGEST AND id IN (${part.joinToString(",")})", arrayOf(folder))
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

    // ---------- 곳 규칙 ----------
    /** state 0 짝 후보 · 1 규칙 · 2 아니에요. folders 의 셈(count)은 짝 후보일 때만 */
    class Place(val id: Long, val lat: Double, val lon: Double, val folders: List<String>, val counts: List<Int>, val state: Int, val name: String,
                val total: Int, val days: Int, val from: Long, val to: Long, val sample: List<Long>)
    /** state = -1 이면 모두 */
    fun places(ctx: Context, state: Int): List<Place> =
        db(ctx).rawQuery("SELECT id, lat, lon, folders, state, name, total, days, t0, t1, sample FROM r" + (if (state >= 0) " WHERE state=$state" else "") + " ORDER BY total DESC, id", null).use { c ->
            List(c.count) {
                c.moveToNext()
                val fs = (c.getString(3) ?: "").split('\n').filter { it.isNotEmpty() }
                Place(c.getLong(0), c.getDouble(1), c.getDouble(2), fs.map { it.substringBefore('\t') }, fs.map { it.substringAfter('\t', "0").toIntOrNull() ?: 0 }, c.getInt(4),
                    c.getString(5) ?: "", c.getInt(6), c.getInt(7), c.getLong(8), c.getLong(9), (c.getString(10) ?: "").split(',').mapNotNull { it.toLongOrNull() })
            }
        }
    /** 짝 후보를 규칙으로 (폴더들을 고쳐서), 또는 규칙의 폴더 고치기 */
    fun setRule(ctx: Context, id: Long, folders: List<String>) {
        db(ctx).execSQL("UPDATE r SET state=1, folders=?, at=${System.currentTimeMillis()} WHERE id=$id", arrayOf(folders.joinToString("\n")))
    }
    /** 짝 후보 '아니에요' 또는 규칙 지우기 → 이 곳은 다시 짝으로 묻지 않음 */
    fun dropRule(ctx: Context, id: Long) { db(ctx).execSQL("UPDATE r SET state=2, at=${System.currentTimeMillis()} WHERE id=$id") }
    /** 고른 사진을 찍은 곳 (사진 목록의 사진이면 적어 둔 것, 아니면 파일에서). 위치가 없으면 null */
    fun locOf(ctx: Context, uri: android.net.Uri): Pair<Double, Double>? {
        val id = try { ContentUris.parseId(uri) } catch (e: Exception) { -1L }
        if (id > 0) db(ctx).rawQuery("SELECT lat, lon FROM geo WHERE id=$id AND lat IS NOT NULL", null).use { c -> if (c.moveToFirst()) return c.getDouble(0) to c.getDouble(1) }
        if (id > 0 && uri.authority == MediaStore.AUTHORITY && !uri.path.orEmpty().contains("picker")) exif(ctx, id)?.let { if (!it[0].isNaN() && !(it[0] == 0.0 && it[1] == 0.0)) return it[0] to it[1] }
        return try {
            ctx.contentResolver.openInputStream(uri)?.use { s -> val f = FloatArray(2); if (android.media.ExifInterface(s).getLatLong(f) && !(f[0] == 0f && f[1] == 0f)) f[0].toDouble() to f[1].toDouble() else null }
        } catch (e: Exception) { null }
    }
    /** 규칙 더하기: 이 곳 둘레 1.5km → 폴더들. 곳 이름을 돌려줌 */
    fun addRule(ctx: Context, lat: Double, lon: Double, folders: List<String>, photo: Long): String {
        val name = ruleName(ctx, lat, lon)
        db(ctx).insert("r", null, ContentValues().apply {
            put("lat", lat); put("lon", lon); put("folders", folders.joinToString("\n")); put("state", 1); put("name", name); put("at", System.currentTimeMillis())
            put("total", 0); put("days", 0); put("t0", 0); put("t1", 0); put("sample", if (photo > 0) "$photo" else "")
        })
        return name.ifEmpty { "이 곳" }
    }
    /** 곳 규칙에 폴더 하나 더하기 (지금 떠 있는 그 곳 카드의 단추에도 바로) */
    fun addRuleFolder(ctx: Context, id: Long, folder: String) {
        val d = db(ctx)
        val fs = d.rawQuery("SELECT folders FROM r WHERE id=$id", null).use { c -> if (c.moveToFirst()) (c.getString(0) ?: "").split('\n').filter { it.isNotEmpty() }.map { it.substringBefore('\t') } else return }
        if (folder in fs) return
        val all = fs + folder
        d.execSQL("UPDATE r SET folders=? WHERE id=$id", arrayOf(all.joinToString("\n")))
        d.execSQL("UPDATE s SET cands=? WHERE state=$SUGGEST AND kind=${Learn.RULE} AND rule=$id", arrayOf(all.joinToString("\n")))
    }
    /** 곳 이름 바꾸기 (그 곳 규칙 카드의 제목도) */
    fun renamePlace(ctx: Context, id: Long, name: String) {
        val d = db(ctx)
        val old = d.rawQuery("SELECT name FROM r WHERE id=$id", null).use { c -> if (c.moveToFirst()) c.getString(0) ?: "" else "" }.ifEmpty { "이 곳" }
        d.execSQL("UPDATE r SET name=? WHERE id=$id", arrayOf(name))
        d.execSQL("UPDATE s SET title=? || substr(title, ?) WHERE state=$SUGGEST AND kind=${Learn.RULE} AND rule=$id", arrayOf<Any>(name, old.length + 1))
    }
    /** 짝 다시 찾기: '아니에요' 한 곳도 다시 후보가 될 수 있게 (다음 살펴보기 때 찾음) */
    fun forgetPairs(ctx: Context) { db(ctx).delete("r", "state<>1", null) }

    /** '아니에요' 한 것을 모두 다시 제안 받을 수 있게 */
    fun forgetNo(ctx: Context) { db(ctx).delete("s", "state=$NO", null) }

    /** 되돌리기: 옮긴 사진을 원래 폴더로. 다시 제안하지 않게 '되돌림'으로 적어 둠 */
    fun undo(ctx: Context, e: Entry): String? = try {
        // 사진 번호가 그대로면 그 번호로, 아니면 옮긴 폴더에서 이름으로 찾음
        val id = ctx.contentResolver.query(FILES, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=? AND $MEDIA", arrayOf(e.dst, e.name), null)?.use { c -> if (c.moveToFirst()) c.getLong(0) else null }
            ?: throw IllegalStateException("옮긴 폴더에 그 사진이 없습니다 (지웠거나 다른 곳으로 옮김)")
        move(ctx, id, e.name, e.src, e.video)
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
            .addTriggerContentUri(JobInfo.TriggerContentUri(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS))   // 새 동영상도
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
