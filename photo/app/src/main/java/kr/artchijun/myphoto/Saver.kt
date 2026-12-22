package kr.artchijun.myphoto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 고른 사진·동영상 원본을 휴대폰에 한꺼번에 저장 (Pictures/Myphoto · Movies/Myphoto). 4개씩 함께 받음.
 *   같은 파일(이름·크기)이 휴대폰에 이미 있으면 건너뜀. 앱을 나가도 알림에서 이어짐(SaveService)
 */
object Saver {
    const val PAR = 4
    private const val TRIES = 3
    class State(val total: Int, val bytes: Long) {
        val done = AtomicInteger(); val skipped = AtomicInteger(); val failed = AtomicInteger(); val got = AtomicLong()
        @Volatile var stopped = false; @Volatile var finished = false; @Volatile var lastError = ""
        val handled get() = done.get() + skipped.get() + failed.get()
        /** 끝났을 때 한 줄 */
        fun summary(): String = listOfNotNull(
            "${done.get()}장 저장".takeIf { done.get() > 0 }, "${skipped.get()}장은 이미 휴대폰에 있음".takeIf { skipped.get() > 0 },
            "${failed.get()}장 실패${if (lastError.isEmpty()) "" else " ($lastError)"}".takeIf { failed.get() > 0 }, "멈춤".takeIf { stopped },
        ).joinToString(" · ").ifEmpty { "저장할 것이 없습니다" }
    }
    private class Job(val ns: String, val items: List<Item>, val st: State)
    @Volatile private var job: Job? = null
    /** 지금(또는 방금 끝난) 저장 */
    val state: State? get() = job?.st
    val busy get() = job?.st?.finished == false
    /** 끝난 것을 화면이 알렸음 */
    fun clear() { if (!busy) job = null }

    /** 시작. 이미 저장 중이면 false */
    @Synchronized fun start(ctx: Context, ns: String, items: List<Item>): Boolean {
        if (busy) return false
        job = Job(ns, items, State(items.size, items.sumOf { it.size }))
        ctx.startForegroundService(Intent(ctx, SaveService::class.java))
        return true
    }
    fun stop() { job?.st?.stopped = true }

    /** 일하는 스레드에서: 모두 끝날 때까지 */
    fun run(ctx: Context, tick: () -> Unit) {
        val j = job ?: return
        if (j.st.finished) return
        try {
            Library.phone(ctx, force = true)
            val pool = Executors.newFixedThreadPool(PAR)
            for (it in j.items) pool.execute { if (!j.st.stopped) one(ctx, j.ns, it, j.st) }
            pool.shutdown()
            while (!pool.awaitTermination(700, TimeUnit.MILLISECONDS)) tick()
        } finally { j.st.finished = true }
        try { Library.phone(ctx, force = true) } catch (_: Exception) {}   // 격자의 '휴대폰에도 있음' 표시용
    }

    private fun one(ctx: Context, ns: String, it: Item, st: State) {
        if (Library.phoneSame(it) != null) { st.skipped.incrementAndGet(); st.got.addAndGet(it.size); return }
        for (t in 1..TRIES) {
            var mine = 0L
            try { write(ctx, ns, it, { st.stopped }) { n -> mine += n; st.got.addAndGet(n) }; st.done.incrementAndGet(); return }
            catch (e: Exception) {
                st.got.addAndGet(-mine)
                if (st.stopped) return
                if (t == TRIES || e is SynoError) { st.lastError = e.message ?: "받지 못함"; st.failed.incrementAndGet(); return }
                Thread.sleep(1000L * t)
            }
        }
    }

    /** 하나를 받아 사진첩에 적음. 다 받고 크기가 맞을 때만 보이게 하고, 아니면 지움 */
    private fun write(ctx: Context, ns: String, it: Item, canceled: () -> Boolean, got: (Long) -> Unit) {
        val cr = ctx.contentResolver
        val coll = if (it.video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = cr.insert(coll, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, it.name)
            FilesProvider.mimeOf(it.name).takeIf { m -> m.startsWith("image/") || m.startsWith("video/") }?.let { m -> put(MediaStore.MediaColumns.MIME_TYPE, m) }
            put(MediaStore.MediaColumns.RELATIVE_PATH, (if (it.video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES) + "/Myphoto")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: throw java.io.IOException("저장할 곳을 만들지 못함")
        try {
            val own = Thumbs.origReady(ctx, it)   // 크게 보기에서 이미 받아 둔 원본
            val syno = Syno(ctx)
            val conn = if (own == null) syno.open({ syno.originalUrl(ns, it) }, 60_000) else null
            var n = 0L
            try {
                (conn?.inputStream ?: own!!.inputStream()).use { inp -> cr.openOutputStream(uri)!!.use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        if (canceled()) throw java.io.IOException("멈춤")
                        val r = inp.read(buf); if (r < 0) break
                        out.write(buf, 0, r); n += r; got(r.toLong())
                    }
                } }
            } finally { conn?.disconnect() }
            if (it.size > 0 && n != it.size) throw java.io.IOException("받은 크기가 맞지 않음")
            cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) { try { cr.delete(uri, null, null) } catch (_: Exception) {}; throw e }
    }
}

/** 저장이 도는 동안 앱이 꺼지지 않게 하는 알림 서비스 */
class SaveService : Service() {
    private val ch = "save"; private val idRun = 21; private val idEnd = 22
    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { Saver.stop(); if (!Saver.busy) stopSelf(); return START_NOT_STICKY }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(ch, "휴대폰에 저장", NotificationManager.IMPORTANCE_LOW))
        startForeground(idRun, note(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        Thread {
            try { Saver.run(this) { nm.notify(idRun, note()) } } catch (e: Exception) { android.util.Log.w("Myphoto", "저장", e) }
            stopForeground(STOP_FOREGROUND_REMOVE)
            Saver.state?.let { s -> nm.notify(idEnd, base().setContentTitle("휴대폰에 저장 끝").setContentText(s.summary()).setAutoCancel(true).build()) }
            stopSelf()
        }.start()
        return START_NOT_STICKY
    }
    private fun base() = Notification.Builder(this, ch).setSmallIcon(R.drawable.ic_stat).setOnlyAlertOnce(true)
        .setContentIntent(PendingIntent.getActivity(this, 3, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
    private fun note(): Notification {
        val s = Saver.state
        val stop = PendingIntent.getService(this, 4, Intent(this, SaveService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        return base().setOngoing(true).setContentTitle(if (s == null) "저장 준비 중" else "휴대폰에 저장 ${s.handled}/${s.total}")
            .setContentText(if (s == null) "" else "${Fmt.size(s.got.get())} / ${Fmt.size(s.bytes)}")
            .setProgress(1000, if (s != null && s.bytes > 0) (s.got.get() * 1000 / s.bytes).toInt() else 0, false)
            .addAction(Notification.Action.Builder(null, "멈추기", stop).build()).build()
    }
}
