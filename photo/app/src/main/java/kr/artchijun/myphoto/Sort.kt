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
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Size
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeler
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 새 사진 자동 정리 — 카메라로 새로 찍은 사진을 휴대폰이 종류로 알아보고, 내가 정한 기준대로 휴대폰 안 폴더에 나눠 담음.
 *   1) 켠 뒤에 찍은 사진만 봄 (예전 사진은 건드리지 않음). 카메라 폴더에 바로 있는 사진만
 *   2) 그림 인식은 휴대폰 안에서 (사진이 밖으로 나가지 않음, 인터넷 없어도 됨)
 *   3) 기준에 켜 둔 종류만 옮김. 애매하면 그대로 둠
 *   4) 옮긴 것은 모두 적어 둠 → 언제든 제자리로 되돌릴 수 있음
 *   5) 파일을 다른 폴더로 옮기기만 함 (복사·삭제 없음). 사진 번호(MediaStore id)는 그대로라 백업 기록도 이어짐
 * 다른 앱(카메라)이 만든 사진을 묻지 않고 옮기려면 '모든 파일 접근' 권한이 필요 (안드로이드 11 이상).
 */
object Sort {
    const val MOVED = 0; const val UNDONE = 1; const val KEPT = 2; const val FAILED = 3
    /** 찍은 직후에는 카메라 앱이 아직 사진을 다듬는 중일 수 있어 조금 기다림 */
    private const val SETTLE_MS = 20_000L

    class Settings(ctx: Context) {
        private val pf = Prefs(ctx)
        var on: Boolean get() = pf.bool("sort_on", false); set(v) = pf.putBool("sort_on", v)
        /** 이때부터 휴대폰에 들어온 사진만 봄 (켠 때) */
        var since: Long get() = pf.long("sort_since", 0); set(v) = pf.putLong("sort_since", v)
        /** 종류 → 폴더 이름 (켜 둔 것만) */
        var rules: Map<String, String> get() = SortRules.parse(pf.str("sort_rules", "")); set(v) = pf.putStr("sort_rules", SortRules.format(v))
        /** 담을 곳: 이 아래에 종류 폴더를 만듦 */
        var base: String get() = SortRules.base(pf.str("sort_base", "DCIM/Camera")); set(v) = pf.putStr("sort_base", SortRules.base(v))
        /** 얼마나 확실할 때 옮길지 (그림 인식 확신도의 합). 1.0 = 확실할 때만, 0.7 = 보통 */
        var min: Float get() = pf.int("sort_min", 100) / 100f; set(v) = pf.putInt("sort_min", (v * 100).toInt())
        var lastMsg: String get() = pf.str("sort_msg", ""); set(v) = pf.putStr("sort_msg", v)
        var lastRun: Long get() = pf.long("sort_last", 0); set(v) = pf.putLong("sort_last", v)
    }

    /** 다른 앱이 만든 사진을 묻지 않고 옮길 수 있나 */
    fun allowed(): Boolean = Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()

    // ---------- 적어 두기 ----------
    private class Db(ctx: Context) : SQLiteOpenHelper(ctx, "sort.db", null, 1) {
        override fun onCreate(d: SQLiteDatabase) {
            // id = 사진 번호(MediaStore). state: 0 옮김 · 1 되돌림 · 2 그대로 둠 · 3 못 옮김
            d.execSQL("CREATE TABLE s(id INTEGER PRIMARY KEY, name TEXT, src TEXT, dst TEXT, kind TEXT, labels TEXT, at INTEGER, state INTEGER, err TEXT)")
            d.execSQL("CREATE INDEX s_at ON s(state, at)")
        }
        override fun onUpgrade(d: SQLiteDatabase, a: Int, b: Int) {}
    }
    @Volatile private var dbh: Db? = null
    private fun db(ctx: Context) = (dbh ?: synchronized(this) { dbh ?: Db(ctx.applicationContext).also { dbh = it } }).writableDatabase

    class Entry(val id: Long, val name: String, val src: String, val dst: String, val kind: String, val labels: String, val at: Long, val state: Int, val err: String)
    /** 최근에 옮긴 것 (새것부터) */
    fun recent(ctx: Context, limit: Int, state: Int = MOVED): List<Entry> =
        db(ctx).rawQuery("SELECT id, name, src, dst, kind, labels, at, state, err FROM s WHERE state=$state ORDER BY at DESC LIMIT $limit", null).use { c ->
            List(c.count) { c.moveToNext(); Entry(c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getString(3) ?: "", c.getString(4) ?: "", c.getString(5) ?: "", c.getLong(6), c.getInt(7), c.getString(8) ?: "") }
        }
    fun count(ctx: Context, state: Int): Int = db(ctx).rawQuery("SELECT COUNT(*) FROM s WHERE state=$state", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    private fun note(ctx: Context, id: Long, name: String, src: String, dst: String, kind: String, labels: String, state: Int, err: String = "") {
        db(ctx).insertWithOnConflict("s", null, ContentValues().apply {
            put("id", id); put("name", name); put("src", src); put("dst", dst); put("kind", kind); put("labels", labels)
            put("at", System.currentTimeMillis()); put("state", state); put("err", err)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    // ---------- 그림 인식 ----------
    private fun labeler(): ImageLabeler = ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(0.5f).build())
    /** 휴대폰 사진 한 장의 꼬리표 (작은 미리보기로 충분). 못 읽으면 null */
    private fun labels(ctx: Context, lb: ImageLabeler, id: Long): List<Pair<String, Float>>? {
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
        val bmp = try { ctx.contentResolver.loadThumbnail(uri, Size(512, 512), null) } catch (e: Exception) { return null }
        return try { Tasks.await(lb.process(InputImage.fromBitmap(bmp, 0)), 20, TimeUnit.SECONDS).map { it.text to it.confidence } } catch (e: Exception) { null } finally { bmp.recycle() }
    }

    // ---------- 옮기기 ----------
    private fun exists(ctx: Context, rel: String, name: String): Boolean =
        ctx.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?", arrayOf(rel, name), null)?.use { it.count > 0 } ?: false

    /** 사진을 다른 폴더로 (파일은 그대로, 자리만). 안 되면 까닭을 던짐 */
    private fun move(ctx: Context, id: Long, name: String, to: String) {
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

    class Result(val moved: Int, val kept: Int, val failed: Int, val later: Boolean, val msg: String)
    @Volatile var running = false; private set

    /**
     * 카메라 폴더의 새 사진을 보고 기준대로 옮김. later = 아직 다듬는 중인 사진이 있어 조금 뒤 다시 봐야 함.
     * force = 화면에서 [지금 정리]를 눌렀을 때 (기다림 없이)
     */
    fun run(ctx: Context, stop: () -> Boolean = { false }, force: Boolean = false): Result {
        val st = Settings(ctx)
        fun end(r: Result): Result { st.lastMsg = r.msg; st.lastRun = System.currentTimeMillis(); return r }
        if (!st.on) return Result(0, 0, 0, false, "꺼져 있음")
        if (!allowed()) return end(Result(0, 0, 0, false, "'모든 파일 접근' 권한이 없어 옮기지 못했습니다"))
        val rules = st.rules
        if (rules.isEmpty()) return end(Result(0, 0, 0, false, "켜 둔 기준이 없습니다"))
        synchronized(this) { if (running) return Result(0, 0, 0, true, "이미 정리하는 중"); running = true }
        var moved = 0; var kept = 0; var failed = 0; var later = false
        val byKind = LinkedHashMap<String, Int>()
        try {
            val d = db(ctx)
            class New(val id: Long, val name: String, val added: Long)
            val fresh = ArrayList<New>()
            ctx.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.SIZE),
                "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DATE_ADDED}>=?", arrayOf(SortRules.WATCH, (st.since / 1000).toString()),
                "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
                while (c.moveToNext() && fresh.size < 300) {
                    val id = c.getLong(0)
                    if (d.rawQuery("SELECT 1 FROM s WHERE id=$id", null).use { it.count > 0 }) continue   // 이미 본 사진 (옮겼거나 · 그대로 두기로 했거나 · 되돌렸거나)
                    if (c.getInt(3) == 1 || c.getLong(4) <= 0) { later = true; continue }                // 아직 쓰는 중
                    fresh += New(id, c.getString(1) ?: "$id", c.getLong(2) * 1000)
                }
            }
            if (fresh.isNotEmpty()) {
                val lb = labeler()
                try {
                    val bk = Backup.Settings(ctx)
                    for (f in fresh) {
                        if (stop()) { later = true; break }
                        if (!force && System.currentTimeMillis() - f.added < SETTLE_MS) { later = true; continue }
                        val got = labels(ctx, lb, f.id)
                        if (got == null) { later = true; continue }   // 미리보기를 아직 못 읽음 → 다음에 다시
                        val packed = Classify.pack(got)
                        val kind = SortRules.decide(rules, got, st.min)
                        if (kind == null) { note(ctx, f.id, f.name, SortRules.WATCH, "", Classify.byLabels(got, st.min), packed, KEPT); kept++; continue }
                        val to = SortRules.target(st.base, rules.getValue(kind))
                        try {
                            move(ctx, f.id, f.name, to)
                            note(ctx, f.id, f.name, SortRules.WATCH, to, kind, packed, MOVED)
                            moved++; byKind[kind] = (byKind[kind] ?: 0) + 1
                            // 카메라 폴더를 백업하고 있었는데 옮긴 곳이 백업 폴더 밖이면 → 그 폴더도 백업에 넣음 (옮겼다고 백업에서 빠지지 않게)
                            val b = bk.buckets
                            if (SortRules.covered(b, SortRules.WATCH) && !SortRules.covered(b, to)) bk.buckets = b + to
                        } catch (e: Exception) {
                            note(ctx, f.id, f.name, SortRules.WATCH, to, kind, packed, FAILED, e.message ?: e.javaClass.simpleName); failed++
                        }
                    }
                } finally { try { lb.close() } catch (e: Exception) {} }
            }
        } catch (e: Throwable) {
            return end(Result(moved, kept, failed, false, "정리하다 멈췄습니다: ${e.message ?: e.javaClass.simpleName}"))
        } finally { running = false }
        val msg = when {
            moved > 0 -> "옮김 ${moved}장 (" + byKind.entries.joinToString(", ") { (SortRules.kind(it.key)?.folder ?: it.key) + " " + it.value } + ")" + (if (kept > 0) " · 그대로 둠 $kept" else "") + (if (failed > 0) " · 못 옮김 $failed" else "")
            failed > 0 -> "못 옮김 ${failed}장 — " + (recent(ctx, 1, FAILED).firstOrNull()?.err ?: "")
            kept > 0 -> "새 사진 ${kept}장은 기준에 맞는 것이 없어 그대로 둠"
            later -> "새 사진을 조금 뒤에 다시 봅니다"
            else -> "새 사진이 없습니다"
        }
        return end(Result(moved, kept, failed, later, msg))
    }

    /** 되돌리기: 옮긴 사진을 원래 폴더로. 다시 자동으로 옮기지 않게 '되돌림'으로 적어 둠 */
    fun undo(ctx: Context, e: Entry): String? = try {
        if (!allowed()) throw IllegalStateException("'모든 파일 접근' 권한이 필요합니다")
        // 사진 번호가 그대로면 그 번호로, 아니면 옮긴 폴더에서 이름으로 찾음
        val id = ctx.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?", arrayOf(e.dst, e.name), null)?.use { c -> if (c.moveToFirst()) c.getLong(0) else null }
            ?: throw IllegalStateException("옮긴 폴더에 그 사진이 없습니다 (지웠거나 다른 곳으로 옮김)")
        move(ctx, id, e.name, e.src)
        val d = db(ctx)
        d.execSQL("UPDATE s SET state=$UNDONE, at=${System.currentTimeMillis()} WHERE id=${e.id}")
        if (id != e.id) note(ctx, id, e.name, e.src, e.dst, e.kind, e.labels, UNDONE)
        null
    } catch (ex: Exception) { ex.message ?: ex.javaClass.simpleName }

    /** 미리 보기: 카메라 폴더의 최근 사진 n장을 옮기지 않고 어떤 종류로 보는지 (이름 → 종류·옮길 곳) */
    fun preview(ctx: Context, n: Int): List<Pair<String, String>> {
        val st = Settings(ctx); val rules = st.rules
        val out = ArrayList<Pair<String, String>>()
        val lb = labeler()
        try {
            ctx.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME),
                "${MediaStore.MediaColumns.RELATIVE_PATH}=?", arrayOf(SortRules.WATCH), "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
                while (c.moveToNext() && out.size < n) {
                    val got = labels(ctx, lb, c.getLong(0))
                    val name = c.getString(1) ?: ""
                    if (got == null) { out += name to "읽지 못함"; continue }
                    val k = Classify.byLabels(got, st.min)
                    val to = if (k in rules) "→ " + rules.getValue(k) + " 폴더" else "그대로 둠"
                    out += name to (Classify.name(k) + "  " + to)
                }
            }
        } finally { try { lb.close() } catch (e: Exception) {} }
        return out
    }

    // ---------- 알림 ----------
    fun notify(ctx: Context, r: Result) {
        if (r.moved == 0 && r.failed == 0) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("sort", "새 사진 자동 정리", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(ctx, 3, Intent(ctx, SortActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        nm.notify(3, Notification.Builder(ctx, "sort").setSmallIcon(R.drawable.ic_stat).setContentIntent(open).setAutoCancel(true)
            .setContentTitle("새 사진 정리").setContentText(r.msg + " — 누르면 되돌릴 수 있음").build())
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
