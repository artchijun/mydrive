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
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Size
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.imageembedder.ImageEmbedder
import java.io.File

/**
 * 새 사진 자동 정리 — "내 폴더가 곧 기준".
 *   내가 이미 폴더(DCIM/WORK, DCIM/하연 …)에 나눠 담아 둔 사진에서 배워, 카메라로 새로 찍은 사진이 어느 폴더에 갈지 짐작함.
 *   1) 배울 폴더를 고름 → 폴더마다 최근 사진(최대 150장)을 본보기로 삼음 (모습 · 찍은 곳 · 찍은 때)
 *   2) 켠 뒤에 찍은 사진만 봄 (예전 사진은 건드리지 않음). 카메라 폴더에 바로 있는 사진만
 *   3) 기본은 '제안만': 어느 폴더 같은지 적어 두고 내가 눌러서 옮김. '확실하면 자동'으로 바꾸면 확실한 것은 바로 옮김
 *   4) 내가 폴더에 사진을 넣을수록(직접 옮기든 제안을 받아들이든) 그 사진이 다시 본보기가 되어 점점 맞아 감
 *   5) 옮긴 것은 모두 적어 둠 → 언제든 제자리로. 파일을 다른 폴더로 옮기기만 함 (복사·삭제 없음)
 * 모든 계산은 휴대폰 안에서 (사진이 밖으로 나가지 않음, 인터넷 없어도 됨).
 * 다른 앱(카메라)이 만든 사진을 묻지 않고 옮기려면 '모든 파일 접근' 권한이 필요 (안드로이드 11 이상).
 */
object Sort {
    const val MOVED = 0; const val UNDONE = 1; const val KEPT = 2; const val FAILED = 3; const val SUGGEST = 4; const val NOGROUP = 5
    /** 찍은 직후에는 카메라 앱이 아직 사진을 다듬는 중일 수 있어 조금 기다림 */
    private const val SETTLE_MS = 20_000L
    /** 폴더마다 본보기로 삼는 사진 수 (최근 것부터) */
    private const val PER_FOLDER = 150

    class Settings(private val ctx: Context) {
        private val pf = Prefs(ctx)
        var on: Boolean get() = pf.bool("sort_on", false); set(v) = pf.putBool("sort_on", v)
        /** 이때부터 휴대폰에 들어온 사진만 봄 (켠 때) */
        var since: Long get() = pf.long("sort_since", 0); set(v) = pf.putLong("sort_since", v)
        /** 배울 폴더들 (휴대폰 안 경로, 끝에 /) */
        private fun set(k: String) = pf.str(k, "").split('\n').filter { it.isNotEmpty() }.toSet()
        /**
         * 배울 폴더들 (휴대폰 안 경로, 끝에 /) = 휴대폰의 사진 폴더 전부 − 뺀 폴더. 새로 생긴 폴더도 저절로 들어감.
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
        /** 확실한 것은 묻지 않고 옮길지 (기본: 제안만) */
        var auto: Boolean get() = pf.bool("sort_auto", false); set(v) = pf.putBool("sort_auto", v)
        /** 얼마나 닮아야 제안할지: 0 까다롭게 · 1 보통 · 2 넉넉하게 */
        var level: Int get() = pf.int("sort_level", 1).coerceIn(0, 2); set(v) = pf.putInt("sort_level", v)
        val lo: Float get() = floatArrayOf(0.21f, 0.17f, 0.13f)[level]
        val hi: Float get() = lo + 0.08f
        var lastMsg: String get() = pf.str("sort_msg", ""); set(v) = pf.putStr("sort_msg", v)
        var lastRun: Long get() = pf.long("sort_last", 0); set(v) = pf.putLong("sort_last", v)
    }

    /** 오류의 까닭 (감싼 오류는 속의 것까지) */
    fun cause(e: Throwable): String { var x = e; while (x.cause != null && x.cause !== x) x = x.cause!!; return (x.message ?: x.javaClass.simpleName) + (if (x !== e) " (${e.javaClass.simpleName})" else "") }

    /** 다른 앱이 만든 사진을 묻지 않고 옮길 수 있나 */
    fun allowed(): Boolean = Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()

    // ---------- 적어 두기 ----------
    private class Db(ctx: Context) : SQLiteOpenHelper(ctx, "sort.db", null, 3) {
        override fun onCreate(d: SQLiteDatabase) {
            // 본 사진마다 한 줄. id = 사진 번호(MediaStore). state: 0 옮김 · 1 되돌림 · 2 그대로 둠(닮은 폴더 없음) · 3 못 옮김 · 4 제안(기다림) · 5 그대로 둠(새 폴더 제안도 안 함)
            // vec·lat·lon·taken = 그 사진의 모습·곳·때 (남은 사진끼리 묶어 새 폴더를 제안하려고 적어 둠)
            d.execSQL("CREATE TABLE s(id INTEGER PRIMARY KEY, name TEXT, src TEXT, dst TEXT, why TEXT, at INTEGER, state INTEGER, err TEXT, vec BLOB, lat REAL, lon REAL, taken INTEGER)")
            d.execSQL("CREATE INDEX s_at ON s(state, at)")
            // 본보기: 배울 폴더에 들어 있는 사진의 모습(숫자 줄) · 곳 · 때
            d.execSQL("CREATE TABLE ex(id INTEGER PRIMARY KEY, folder TEXT, vec BLOB, lat REAL, lon REAL, taken INTEGER)")
            d.execSQL("CREATE INDEX ex_f ON ex(folder)")
        }
        override fun onUpgrade(d: SQLiteDatabase, a: Int, b: Int) { d.execSQL("DROP TABLE IF EXISTS s"); d.execSQL("DROP TABLE IF EXISTS ex"); onCreate(d) }
    }
    @Volatile private var dbh: Db? = null
    private fun db(ctx: Context) = (dbh ?: synchronized(this) { dbh ?: Db(ctx.applicationContext).also { dbh = it } }).writableDatabase

    class Entry(val id: Long, val name: String, val src: String, val dst: String, val why: String, val at: Long, val state: Int, val err: String) {
        val uri get() = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
    }
    /** 최근 것 (새것부터) */
    fun recent(ctx: Context, limit: Int, state: Int): List<Entry> =
        db(ctx).rawQuery("SELECT id, name, src, dst, why, at, state, err FROM s WHERE state=$state ORDER BY at DESC LIMIT $limit", null).use { c ->
            List(c.count) { c.moveToNext(); Entry(c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getString(3) ?: "", c.getString(4) ?: "", c.getLong(5), c.getInt(6), c.getString(7) ?: "") }
        }
    fun count(ctx: Context, state: Int): Int = db(ctx).rawQuery("SELECT COUNT(*) FROM s WHERE state=$state", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    private fun note(ctx: Context, id: Long, name: String, src: String, dst: String, why: String, state: Int, err: String = "", p: Learn.Photo? = null) {
        db(ctx).insertWithOnConflict("s", null, ContentValues().apply {
            put("id", id); put("name", name); put("src", src); put("dst", dst); put("why", why)
            put("at", System.currentTimeMillis()); put("state", state); put("err", err)
            if (p != null) { put("vec", Learn.pack(p.vec)); put("taken", p.taken); if (!p.lat.isNaN()) { put("lat", p.lat); put("lon", p.lon) } }
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }
    /** 폴더마다 본보기 수 */
    fun learned(ctx: Context): Map<String, Int> = db(ctx).rawQuery("SELECT folder, COUNT(*) FROM ex GROUP BY folder", null).use { c ->
        HashMap<String, Int>().apply { while (c.moveToNext()) this[c.getString(0)] = c.getInt(1) }
    }
    private fun examples(ctx: Context): List<Learn.Example> = db(ctx).rawQuery("SELECT folder, vec, lat, lon, taken FROM ex", null).use { c ->
        List(c.count) { c.moveToNext(); Learn.Example(c.getString(0), Learn.unpack(c.getBlob(1)), if (c.isNull(2)) Double.NaN else c.getDouble(2), if (c.isNull(3)) Double.NaN else c.getDouble(3), c.getLong(4)) }
    }

    /** 앱이 만든 폴더 (따로 고르지 않으면 배우지 않음) */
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

    // ---------- 사진 한 장 읽기: 모습(숫자 줄) · 곳 ----------
    private fun embedder(ctx: Context): ImageEmbedder = ImageEmbedder.createFromOptions(ctx, ImageEmbedder.ImageEmbedderOptions.builder()
        .setBaseOptions(BaseOptions.builder().setModelAssetPath("mobilenet_v3_small.tflite").build())
        .setRunningMode(RunningMode.IMAGE).setL2Normalize(true).build())

    /** 사진의 모습을 숫자 줄로 (작은 미리보기로 충분). 못 읽으면 null */
    private fun look(ctx: Context, em: ImageEmbedder, id: Long): FloatArray? {
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
        val raw = try { ctx.contentResolver.loadThumbnail(uri, Size(320, 320), null) } catch (e: Exception) { return null }
        val bmp = if (raw.config == Bitmap.Config.ARGB_8888) raw else raw.copy(Bitmap.Config.ARGB_8888, false).also { raw.recycle() }
        return try { em.embed(BitmapImageBuilder(bmp).build()).embeddingResult().embeddings().first().floatEmbedding()?.let { Learn.unit(it) } } catch (e: Exception) { null } finally { bmp.recycle() }
    }

    /** 찍은 곳 (사진 안에 적힌 위치). 없거나 못 읽으면 null */
    private fun place(ctx: Context, id: Long): DoubleArray? = try {
        val uri = MediaStore.setRequireOriginal(ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id))
        ctx.contentResolver.openInputStream(uri)?.use { s -> val f = FloatArray(2); if (android.media.ExifInterface(s).getLatLong(f)) doubleArrayOf(f[0].toDouble(), f[1].toDouble()) else null }
    } catch (e: Exception) { null }

    // ---------- 배우기 ----------
    class LearnProgress(val done: Int, val total: Int)
    /** 고른 폴더의 최근 사진을 본보기로 맞춤: 새로 들어온 사진은 읽어 넣고, 빠진 사진·고르지 않은 폴더는 뺌. 읽어 넣은 장수 */
    private fun learn(ctx: Context, em: ImageEmbedder, stop: () -> Boolean, onProgress: ((LearnProgress) -> Unit)? = null): Int {
        val d = db(ctx)
        val want = LinkedHashMap<Long, Pair<String, Long>>()   // id → (폴더, 찍은 때)
        for (f in Settings(ctx).folders)
            ctx.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_MODIFIED),
                "${MediaStore.MediaColumns.RELATIVE_PATH}=?", arrayOf(f), "${MediaStore.MediaColumns.DATE_TAKEN} DESC")?.use { c ->
                var n = 0
                while (c.moveToNext() && n < PER_FOLDER) { want[c.getLong(0)] = f to (if (c.isNull(1) || c.getLong(1) <= 0) c.getLong(2) * 1000 else c.getLong(1)); n++ }
            }
        val have = d.rawQuery("SELECT id, folder FROM ex", null).use { c -> HashMap<Long, String>().apply { while (c.moveToNext()) this[c.getLong(0)] = c.getString(1) } }
        for ((id, folder) in have) { val w = want[id]; if (w == null) d.delete("ex", "id=$id", null) else if (w.first != folder) d.execSQL("UPDATE ex SET folder=? WHERE id=$id", arrayOf(w.first)) }
        val todo = want.filter { it.key !in have }
        var n = 0
        for ((id, fw) in todo) {
            if (stop()) break
            onProgress?.invoke(LearnProgress(n, todo.size))
            val v = look(ctx, em, id) ?: continue
            val g = place(ctx, id)
            d.insertWithOnConflict("ex", null, ContentValues().apply {
                put("id", id); put("folder", fw.first); put("vec", Learn.pack(v)); put("taken", fw.second)
                if (g != null) { put("lat", g[0]); put("lon", g[1]) }
            }, SQLiteDatabase.CONFLICT_REPLACE)
            n++
        }
        onProgress?.invoke(LearnProgress(todo.size, todo.size))
        return n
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

    private fun why(s: Learn.Score) = "닮음 ${(s.look * 100).toInt()}%" + (if (s.place) " · 같은 곳" else "") + (if (s.time) " · 같은 무렵" else "")

    class Result(val moved: Int, val suggested: Int, val kept: Int, val failed: Int, val later: Boolean, val msg: String)
    @Volatile var running = false; private set

    /**
     * 카메라 폴더의 새 사진을 보고 폴더를 짐작함 → 제안으로 적어 두거나(기본), 확실하면 옮김('자동'일 때).
     * later = 아직 다듬는 중인 사진이 있어 조금 뒤 다시 봐야 함. force = 화면에서 [지금 정리]를 눌렀을 때 (기다림 없이)
     * old = 예전 사진에도 적용: 켠 때보다 앞선 카메라 폴더 사진까지 봄 (한 번에 새것부터 2000장, 옮기지 않고 제안만)
     */
    fun run(ctx: Context, stop: () -> Boolean = { false }, force: Boolean = false, onLearn: ((LearnProgress) -> Unit)? = null, old: Boolean = false, onLook: ((Int, Int) -> Unit)? = null): Result {
        val st = Settings(ctx)
        fun end(r: Result): Result { st.lastMsg = r.msg; st.lastRun = System.currentTimeMillis(); return r }
        if (!st.on && !force) return Result(0, 0, 0, 0, false, "꺼져 있음")
        if (st.folders.isEmpty()) return end(Result(0, 0, 0, 0, false, "배울 폴더가 없습니다 (DCIM 아래에 폴더를 만들어 사진을 넣어 주세요)"))
        synchronized(this) { if (running) return Result(0, 0, 0, 0, true, "이미 정리하는 중"); running = true }
        var moved = 0; var suggested = 0; var kept = 0; var failed = 0; var later = false; var fresh2000 = false
        val byFolder = LinkedHashMap<String, Int>()
        try {
            val d = db(ctx)
            val em = embedder(ctx)
            try {
                learn(ctx, em, stop, onLearn)
                class New(val id: Long, val name: String, val added: Long, val taken: Long)
                val fresh = ArrayList<New>()
                if (st.on || old) ctx.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_TAKEN),
                    "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DATE_ADDED}>=?", arrayOf(Learn.WATCH, (if (old) 0 else st.since / 1000).toString()),
                    "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
                    while (c.moveToNext() && fresh.size < (if (old) 2000 else 300)) {
                        val id = c.getLong(0)
                        if (d.rawQuery("SELECT 1 FROM s WHERE id=$id", null).use { it.count > 0 }) continue   // 이미 본 사진
                        if (c.getInt(3) == 1 || c.getLong(4) <= 0) { later = true; continue }                // 아직 쓰는 중
                        val added = c.getLong(2) * 1000
                        fresh += New(id, c.getString(1) ?: "$id", added, if (c.isNull(5) || c.getLong(5) <= 0) added else c.getLong(5))
                    }
                }
                fresh2000 = old && fresh.size >= 2000
                if (fresh.isNotEmpty()) {
                    val ex = examples(ctx)
                    for ((i, f) in fresh.withIndex()) {
                        if (stop()) { later = true; break }
                        onLook?.invoke(i, fresh.size)
                        if (!force && System.currentTimeMillis() - f.added < SETTLE_MS) { later = true; continue }
                        val v = look(ctx, em, f.id)
                        if (v == null) { later = true; continue }   // 미리보기를 아직 못 읽음 → 다음에 다시
                        val g = place(ctx, f.id)
                        val photo = Learn.Photo(v, g?.get(0) ?: Double.NaN, g?.get(1) ?: Double.NaN, f.taken)
                        val guess = Learn.guess(photo, ex, st.lo, st.hi)
                        val to = guess.folder
                        val top = guess.scores.take(2).joinToString(" / ") { Learn.leaf(it.folder) + " " + why(it) }
                        if (to == null) { note(ctx, f.id, f.name, Learn.WATCH, "", top, KEPT, p = photo); kept++; continue }
                        if (old || !(st.auto && guess.sure && allowed())) { note(ctx, f.id, f.name, Learn.WATCH, to, why(guess.scores.first()), SUGGEST, p = photo); suggested++; continue }
                        try {
                            move(ctx, f.id, f.name, to)
                            note(ctx, f.id, f.name, Learn.WATCH, to, why(guess.scores.first()), MOVED, p = photo)
                            moved++; byFolder[to] = (byFolder[to] ?: 0) + 1
                            keepBackedUp(ctx, to)
                        } catch (e: Exception) {
                            note(ctx, f.id, f.name, Learn.WATCH, to, why(guess.scores.first()), FAILED, e.message ?: e.javaClass.simpleName); failed++
                        }
                    }
                }
            } finally { try { em.close() } catch (e: Exception) {} }
        } catch (e: Throwable) {
            android.util.Log.e("Myphoto", "자동 정리", e)
            return end(Result(moved, suggested, kept, failed, false, "정리하다 멈췄습니다: ${cause(e)}"))
        } finally { running = false }
        val parts = ArrayList<String>()
        if (moved > 0) parts += "옮김 ${moved}장 (" + byFolder.entries.joinToString(", ") { Learn.leaf(it.key) + " " + it.value } + ")"
        if (suggested > 0) parts += "제안 ${suggested}장"
        if (kept > 0) parts += "닮은 폴더 없음 ${kept}장"
        if (old && fresh2000) parts += "아직 남은 예전 사진이 있습니다 — 한 번 더 누르면 이어서"
        if (failed > 0) parts += "못 옮김 ${failed}장 — " + (recent(ctx, 1, FAILED).firstOrNull()?.err ?: "")
        val msg = if (parts.isNotEmpty()) parts.joinToString(" · ") else if (later) "새 사진을 조금 뒤에 다시 봅니다" else "새 사진이 없습니다"
        return end(Result(moved, suggested, kept, failed, later, msg))
    }

    /** 제안을 받아들임 (또는 다른 폴더를 골라 옮김). 안 되면 까닭 */
    fun accept(ctx: Context, e: Entry, to: String = e.dst): String? = try {
        move(ctx, e.id, e.name, to)
        db(ctx).execSQL("UPDATE s SET state=$MOVED, dst=?, at=${System.currentTimeMillis()} WHERE id=${e.id}", arrayOf(to))
        keepBackedUp(ctx, to)
        null
    } catch (ex: Exception) { ex.message ?: ex.javaClass.simpleName }

    /** 아직 보지 않은 카메라 폴더의 예전 사진 수 ('예전 사진에도 적용'에 보여 줌) */
    fun unseen(ctx: Context): Int {
        val seen = db(ctx).rawQuery("SELECT id FROM s", null).use { c -> HashSet<Long>().apply { while (c.moveToNext()) add(c.getLong(0)) } }
        var n = 0
        ctx.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns._ID), "${MediaStore.MediaColumns.RELATIVE_PATH}=?", arrayOf(Learn.WATCH), null)?.use { c ->
            while (c.moveToNext()) if (c.getLong(0) !in seen) n++ }
        return n
    }

    // ---------- 새 폴더 제안 ----------
    class Idea(val entries: List<Entry>, val from: Long, val to: Long, val why: String)
    /** 어느 폴더와도 안 닮아 남은 사진 가운데 한데 묶을 만한 것들 (많은 것부터) */
    fun ideas(ctx: Context): List<Idea> {
        val rows = db(ctx).rawQuery("SELECT id, name, src, dst, why, at, state, err, vec, lat, lon, taken FROM s WHERE state=$KEPT AND vec IS NOT NULL", null).use { c ->
            List(c.count) { c.moveToNext()
                Entry(c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getString(3) ?: "", c.getString(4) ?: "", c.getLong(5), c.getInt(6), c.getString(7) ?: "") to
                    Learn.Loose(c.getLong(0), Learn.unpack(c.getBlob(8)), if (c.isNull(9)) Double.NaN else c.getDouble(9), if (c.isNull(10)) Double.NaN else c.getDouble(10), c.getLong(11)) } }
        val byId = rows.associate { it.first.id to it.first }
        return Learn.groups(rows.map { it.second }).map { g -> Idea(g.ids.mapNotNull { byId[it] }, g.from, g.to, g.why) }
    }
    /** 새 폴더를 만들어 묶음을 옮기고, 그 폴더를 배울 폴더에 넣음. 옮긴 장수와 못 옮긴 장수 */
    fun makeFolder(ctx: Context, idea: Idea, name: String): Pair<Int, Int> {
        val to = "DCIM/" + Learn.clean(name) + "/"
        var ok = 0; var bad = 0
        for (e in idea.entries) if (accept(ctx, e, to) == null) ok++ else bad++
        if (ok > 0) { val st = Settings(ctx); st.folders = st.folders + to }
        return ok to bad
    }
    /** 이 묶음은 새 폴더로 제안하지 않음 */
    fun dropIdea(ctx: Context, idea: Idea) { val d = db(ctx); for (part in idea.entries.map { it.id }.chunked(500)) d.execSQL("UPDATE s SET state=$NOGROUP WHERE id IN (${part.joinToString(",")})") }

    /** 제안을 물림: 카메라 폴더에 그대로 둠 (다시 제안하지 않음) */
    fun dismiss(ctx: Context, e: Entry) { db(ctx).execSQL("UPDATE s SET state=$KEPT, at=${System.currentTimeMillis()} WHERE id=${e.id}") }

    /** 되돌리기: 옮긴 사진을 원래 폴더로. 다시 자동으로 옮기지 않게 '되돌림'으로 적어 둠 */
    fun undo(ctx: Context, e: Entry): String? = try {
        // 사진 번호가 그대로면 그 번호로, 아니면 옮긴 폴더에서 이름으로 찾음
        val id = ctx.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?", arrayOf(e.dst, e.name), null)?.use { c -> if (c.moveToFirst()) c.getLong(0) else null }
            ?: throw IllegalStateException("옮긴 폴더에 그 사진이 없습니다 (지웠거나 다른 곳으로 옮김)")
        move(ctx, id, e.name, e.src)
        val d = db(ctx)
        d.execSQL("UPDATE s SET state=$UNDONE, at=${System.currentTimeMillis()} WHERE id=${e.id}")
        d.delete("ex", "id=$id", null)   // 잘못 옮긴 사진은 본보기에서도 뺌
        if (id != e.id) note(ctx, id, e.name, e.src, e.dst, e.why, UNDONE)
        null
    } catch (ex: Exception) { ex.message ?: ex.javaClass.simpleName }

    /** 미리 보기: 카메라 폴더의 최근 사진 n장을 옮기지 않고 어느 폴더로 짐작하는지 (이름 → 짐작과 점수) */
    fun preview(ctx: Context, n: Int, onLearn: ((LearnProgress) -> Unit)? = null): List<Pair<String, String>> {
        val st = Settings(ctx)
        val out = ArrayList<Pair<String, String>>()
        val em = embedder(ctx)
        try {
            learn(ctx, em, { false }, onLearn)
            val ex = examples(ctx)
            ctx.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_ADDED),
                "${MediaStore.MediaColumns.RELATIVE_PATH}=?", arrayOf(Learn.WATCH), "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
                while (c.moveToNext() && out.size < n) {
                    val id = c.getLong(0); val name = c.getString(1) ?: ""
                    val v = look(ctx, em, id)
                    if (v == null) { out += name to "읽지 못함"; continue }
                    val g = place(ctx, id)
                    val taken = if (c.isNull(2) || c.getLong(2) <= 0) c.getLong(3) * 1000 else c.getLong(2)
                    val gu = Learn.guess(Learn.Photo(v, g?.get(0) ?: Double.NaN, g?.get(1) ?: Double.NaN, taken), ex, st.lo, st.hi)
                    val head = when { gu.folder == null -> "그대로 둠"; gu.sure -> "→ " + Learn.leaf(gu.folder) + " (확실)"; else -> "→ " + Learn.leaf(gu.folder) + " (제안)" }
                    out += name to (head + "\n    " + gu.scores.take(3).joinToString(" / ") { Learn.leaf(it.folder) + " " + why(it) })
                }
            }
        } finally { try { em.close() } catch (e: Exception) {} }
        return out
    }

    // ---------- 알림 ----------
    fun notify(ctx: Context, r: Result) {
        if (r.moved == 0 && r.failed == 0 && r.suggested == 0) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("sort", "새 사진 자동 정리", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(ctx, 3, Intent(ctx, SortActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val waiting = count(ctx, SUGGEST)
        nm.notify(3, Notification.Builder(ctx, "sort").setSmallIcon(R.drawable.ic_stat).setContentIntent(open).setAutoCancel(true)
            .setContentTitle(if (waiting > 0) "새 사진 ${waiting}장에 폴더 제안이 있습니다" else "새 사진 정리").setContentText(r.msg + " — 누르면 보기").build())
    }
}

/**
 * 언제 정리하나 (앱이 꺼져 있어도): 사진 저장소가 바뀌면 잠시 뒤. 인터넷은 필요 없음 (백업 예약과 따로).
 * 한 번 불리면 끝나므로 돌 때마다 다시 예약. 휴대폰을 켰을 때·앱을 새로 깔았을 때도 다시 예약.
 */
object SortSchedule {
    private const val JOB_WATCH = 14
    private const val JOB_SOON = 15
    @Volatile var runningJob = 0

    fun schedule(ctx: Context) {
        val js = ctx.getSystemService(JobScheduler::class.java)
        if (!Sort.Settings(ctx).on) { js.cancel(JOB_WATCH); js.cancel(JOB_SOON); return }
        if (runningJob == JOB_WATCH) return   // 같은 번호로 다시 예약하면 돌던 일이 멈춤 → 끝날 때 스스로 다시 예약
        js.schedule(JobInfo.Builder(JOB_WATCH, ComponentName(ctx, SortJob::class.java))
            .addTriggerContentUri(JobInfo.TriggerContentUri(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS))
            .setTriggerContentUpdateDelay(20_000).setTriggerContentMaxDelay(90_000).build())
    }

    /** 조금 뒤 다시 보기 (찍은 직후라 기다린 사진이 있을 때) */
    fun soon(ctx: Context, latency: Long = 30_000) {
        if (!Sort.Settings(ctx).on || runningJob == JOB_SOON) return
        ctx.getSystemService(JobScheduler::class.java).schedule(JobInfo.Builder(JOB_SOON, ComponentName(ctx, SortJob::class.java))
            .setMinimumLatency(latency).setOverrideDeadline(latency * 4).build())
    }
}

class SortJob : JobService() {
    @Volatile private var stop = false

    override fun onStartJob(p: JobParameters): Boolean {
        stop = false
        Thread {
            SortSchedule.runningJob = p.jobId
            val r = try { Sort.run(this, { stop }) } catch (e: Throwable) { null }
            SortSchedule.runningJob = 0
            SortSchedule.schedule(this)   // 새 사진 감시 다시 걸기
            if (r != null) {
                if (r.later) SortSchedule.soon(this)
                Sort.notify(this, r)
                if (r.moved > 0) BackupSchedule.soon(this, 5_000)   // 옮긴 자리를 백업 기록에 맞춤 (백업이 켜져 있을 때만 돎)
            }
            jobFinished(p, false)
        }.start()
        return true
    }

    override fun onStopJob(p: JobParameters): Boolean { stop = true; return false }
}
