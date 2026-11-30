package kr.artchijun.myphoto

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.TreeMap

/**
 * 동영상을 받으면서 재생 (스트리밍).
 *
 * 휴대폰 안에 작은 HTTP 중계기(127.0.0.1)를 열어 재생기(MediaPlayer)에 줌.
 *   - 뒤에서 NAS 원본을 처음부터 끝까지 받아 캐시 파일(.part)의 제자리에 씀 (주 받기)
 *   - 재생기가 아직 안 받은 먼 곳을 찾으면(파일 끝의 목차, 소리·화면이 떨어진 동영상) 그곳부터 따로 받음 (곁 받기)
 *   - 재생기에는 받은 곳만 내줌 — 아직 없으면 올 때까지 기다림
 * 다 받으면 캐시의 원본이 되어 다음에는 바로 재생·공유·저장. 도중에 닫으면 앞에서부터 이어진 부분만 남김 (다음에 이어받기).
 */
class VideoStream(private val ctx: Context, private val ns: String, private val it: Item) {
    companion object {
        /** 지금 받고 있는 것 (같은 원본을 공유·저장이 따로 받지 않고 기다리게) */
        val active = java.util.concurrent.ConcurrentHashMap<Long, VideoStream>()
        private const val MAX_LANES = 4                  // 함께 여는 연결 수 — 먼 곳은 연결 하나가 느리므로 여럿으로 나눠 받음
        private const val SEG = 4L * 1024 * 1024         // 새 줄은 다른 줄보다 이만큼 앞에서 시작
        /** 파일 앞 4MB 는 1MB 씩 나눠 함께 받음 — 재생기는 앞 3MB 쯤을 읽고서야 파일 끝의 목차를 찾음 */
        private fun seg(at: Long) = if (at < 4L * 1024 * 1024) 1L * 1024 * 1024 else SEG
        private const val URGENT = 2                     // 재생기가 급히 찾는 곳은 이만큼 더 열 수 있음 (받던 줄을 끊지 않게)
    }
    val isDone get() = complete || closed
    private val size = it.size
    private val final = Thumbs.origFile(ctx, it)
    private val part = File(final.path + ".part")
    private val have = TreeMap<Long, Long>()   // 받은 구간: 시작 → 끝(미포함), 겹치지 않게 합침
    private val lock = Object()
    private lateinit var raf: RandomAccessFile
    private lateinit var server: ServerSocket
    @Volatile private var closed = false
    @Volatile private var complete = false
    /** 받는 줄 하나: start 부터 받다가 이미 받은 곳(다른 줄이 받은 곳)에 닿으면 끝 */
    private class Lane(val id: Int, @Volatile var pos: Long) {
        @Volatile var stop = false
        @Volatile var used = System.currentTimeMillis()   // 재생기가 마지막으로 이 줄을 기다린 때
    }
    private val lanes = ArrayList<Lane>()        // 지금 받는 줄들 (lock 안에서만)
    private var laneNo = 0
    @Volatile private var focus = 0L             // 재생기가 마지막으로 찾은 곳 — 그 뒤부터 먼저 받음

    /** 받은 양 (바이트) — 화면 표시용 */
    @Volatile var got = 0L; private set

    /** 중계기를 열고 재생기에 줄 주소를 돌려줌 */
    fun start(): String {
        Thumbs.makeRoom(ctx, it)
        active[it.id] = this
        // 이어받기: .part 는 앞에서부터 이어진 것만 남겨 두므로 그 길이까지는 받은 것
        val pre = part.length().let { n -> if (n in 1 until size) n else { part.delete(); 0L } }
        raf = RandomAccessFile(part, "rw")
        raf.setLength(size)
        if (pre > 0) add(0, pre)
        server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        Thread({ accept() }, "VideoStream-serve").apply { isDaemon = true }.start()
        // 받기는 재생기가 처음 찾을 때 시작 (어디부터 필요한지 그때 앎)
        val ext = it.name.substringAfterLast('.', "mp4").lowercase()
        return "http://127.0.0.1:${server.localPort}/v.$ext"
    }

    /** 닫기: 다 받았으면 원본으로, 아니면 앞에서부터 이어진 부분만 남김 */
    fun close() {
        if (closed) return
        closed = true
        active.remove(it.id, this)
        try { server.close() } catch (e: Exception) {}
        synchronized(lock) {
            lock.notifyAll()
            if (!complete) {
                val pre = have[0L] ?: 0L
                try { raf.setLength(pre); raf.close() } catch (e: Exception) {}
                if (pre <= 0) part.delete()
            }
        }
    }

    private val born = System.currentTimeMillis()
    private fun log(m: String) = android.util.Log.d("VStream", "${System.currentTimeMillis() - born}ms $m")

    // ---------- 받은 구간 ----------
    private fun add(a: Long, b: Long) {
        var s = a; var e = b
        have.floorEntry(s)?.let { f -> if (f.value >= s) { s = f.key; e = maxOf(e, f.value) } }
        while (true) {
            val n = have.ceilingEntry(s) ?: break
            if (n.key > e) break
            e = maxOf(e, n.value); have.remove(n.key)
        }
        have[s] = e
        got = have.values.zip(have.keys).sumOf { (end, st) -> end - st }
    }
    /** p 가 받은 구간 안이면 그 구간의 끝, 아니면 -1 */
    private fun coveredEnd(p: Long): Long = have.floorEntry(p)?.takeIf { f -> f.value > p }?.value ?: -1
    /** p 부터 처음으로 안 받은 곳 (없으면 -1) */
    private fun nextGap(p: Long): Long {
        var q = p
        while (q < size) { val e = coveredEnd(q); if (e < 0) return q; q = e }
        return -1
    }

    // ---------- NAS 에서 받기 ----------
    /**
     * (lock 안에서) 연결이 MAX_LANES 보다 적으면 새 줄을 엶: 재생기가 찾는 곳(focus) 뒤의 빈 곳부터,
     * 이미 받는 줄이 곧 닿을 곳(SEG 안)은 건너뜀. 앞이 다 차면 파일 처음부터 남은 빈 곳.
     */
    private fun fill() {
        while (!closed && !complete && lanes.size < MAX_LANES) {
            var g = nextGap(focus).let { x -> if (x < 0) nextGap(0) else x }
            var guard = 0
            while (g >= 0 && guard++ < 64) {
                val l = lanes.firstOrNull { l -> !l.stop && l.pos <= g && g - l.pos < seg(l.pos) } ?: break
                g = nextGap(l.pos + seg(l.pos)).let { x -> if (x < 0) nextGap(0) else x }
            }
            if (g < 0 || lanes.any { l -> !l.stop && l.pos <= g && g - l.pos < seg(l.pos) }) return
            startLane(g)
        }
    }
    private fun startLane(p: Long) {
        val l = Lane(++laneNo, p)
        lanes += l
        log("줄${l.id} 시작 @${p / 1024}K (찾는 곳 @${focus / 1024}K, 줄 ${lanes.size}개)")
        Thread({ fetch(l) }, "VideoStream-lane").apply { isDaemon = true }.start()
    }

    /** 한 줄 받기: 받은 곳에 닿거나, 끝이거나, 멈추라 할 때까지. 끊기면 그 자리부터 다시 (5번까지) */
    private fun fetch(lane: Lane) {
        val syno = Syno(ctx)
        var pos = lane.pos
        var fails = 0
        val buf = ByteArray(128 * 1024)
        var done = false
        while (!closed && !lane.stop && !done) {
            if (synchronized(lock) { coveredEnd(pos) } >= 0) break
            val t0 = System.currentTimeMillis()
            val c = try {
                (URL(syno.originalUrl(ns, it)).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000; readTimeout = 30_000
                    setRequestProperty("Range", "bytes=$pos-")
                    val code = responseCode
                    log("줄${lane.id} 연결 @${pos / 1024}K → $code ${System.currentTimeMillis() - t0}ms")
                    if (code != 206 && !(code == 200 && pos == 0L)) { disconnect(); throw java.io.IOException("HTTP $code") }   // 200 + 처음부터: Range 를 모르는 곳
                }
            } catch (e: Exception) {
                log("줄${lane.id} 연결 실패 @${pos / 1024}K: $e")
                if (++fails > 5 || closed) break
                if (fails == 2) try { syno.relogin() } catch (x: Exception) {}
                Thread.sleep(1000L * fails); continue
            }
            try {
                val inp = c.inputStream
                try {
                    while (!closed && !lane.stop) {
                        val n = inp.read(buf, 0, minOf(buf.size.toLong(), size - pos).toInt())
                        if (n <= 0) { done = true; break }
                        val ok = synchronized(lock) {
                            if (closed) false else {
                            raf.seek(pos); raf.write(buf, 0, n)
                            add(pos, pos + n)
                            lock.notifyAll(); true }
                        }
                        if (!ok) { done = true; break }
                        pos += n; lane.pos = pos
                        fails = 0
                        if (pos >= size || synchronized(lock) { coveredEnd(pos) } >= 0) { done = true; break }   // 다른 줄이 받은 곳에 닿음
                    }
                } finally { try { inp.close() } catch (e: Exception) {} }
            } catch (e: Exception) {
                if (++fails > 5) break
                Thread.sleep(500L * fails)
            } finally { c.disconnect() }
        }
        log("줄${lane.id} 끝 @${pos / 1024}K")
        synchronized(lock) { lanes.remove(lane); fill() }
        finishIfComplete()
    }

    private fun finishIfComplete() {
        synchronized(lock) {
            if (closed || complete || nextGap(0) >= 0) return
            complete = true
            try { raf.fd.sync(); raf.close() } catch (e: Exception) {}
            if (part.renameTo(final)) final.setLastModified(System.currentTimeMillis())
        }
        active.remove(it.id, this)
    }

    /**
     * (lock 안에서) 재생기가 p 를 기다림: p 를 찾는 곳으로 삼고, 어느 줄이 p 바로 앞(512KB 안)에서 받고 있으면 그 줄을 기다림.
     * 아니면 p 부터 새 줄 — 받던 줄은 끊지 않고 URGENT 개까지 더 엶. 그것도 넘으면 재생기가 가장 오래 기다리지 않은 줄을 멈춤.
     */
    private fun want(p: Long) {
        focus = p
        val now = System.currentTimeMillis()
        lanes.firstOrNull { l -> !l.stop && p >= l.pos && p - l.pos < 512L * 1024 }?.let { l -> l.used = now; return }
        if (lanes.size >= MAX_LANES + URGENT) lanes.minByOrNull { l -> l.used }?.let { l -> l.stop = true; lanes.remove(l); log("줄${l.id} 멈춤 (@${p / 1024}K 먼저)") }
        startLane(p)
        fill()
    }

    // ---------- 재생기에 내주기 ----------
    private fun accept() {
        while (!closed) {
            val s = try { server.accept() } catch (e: Exception) { break }
            Thread({ serve(s) }, "VideoStream-req").apply { isDaemon = true }.start()
        }
    }

    private fun serve(s: Socket) {
        try {
            s.soTimeout = 30_000
            val inp = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val first = inp.readLine() ?: return
            var range: String? = null
            while (true) { val l = inp.readLine() ?: break; if (l.isEmpty()) break; if (l.startsWith("Range:", true)) range = l.substringAfter(':').trim() }
            val head = first.startsWith("HEAD")
            log("재생기 요청 $range")
            var a = 0L; var b = size - 1
            val partial = range != null && range.startsWith("bytes=")
            if (partial) {
                val r = range!!.removePrefix("bytes=").substringBefore(',')
                val x = r.substringBefore('-'); val y = r.substringAfter('-')
                if (x.isEmpty()) { a = maxOf(0, size - (y.toLongOrNull() ?: 0)) } else { a = x.toLong(); y.toLongOrNull()?.let { v -> b = minOf(v, size - 1) } }
            }
            val out = s.getOutputStream().buffered(64 * 1024)
            if (a >= size || a > b) {
                out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$size\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); out.flush(); return
            }
            val mime = FilesProvider.mimeOf(it.name).takeIf { m -> m.startsWith("video") } ?: "video/mp4"
            val hdr = (if (partial) "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $a-$b/$size\r\n" else "HTTP/1.1 200 OK\r\n") +
                "Content-Type: $mime\r\nContent-Length: ${b - a + 1}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n"
            out.write(hdr.toByteArray(Charsets.ISO_8859_1))
            if (head) { out.flush(); return }
            val rd = RandomAccessFile(part.takeIf { f -> f.exists() } ?: final, "r")
            try {
                val buf = ByteArray(64 * 1024)
                var p = a
                while (p <= b && !closed) {
                    val end = synchronized(lock) {
                        var e = coveredEnd(p)
                        if (e < 0 && !complete) {
                            want(p)
                            while (!closed && !complete) { lock.wait(400); e = coveredEnd(p); if (e >= 0) break; want(p) }
                        }
                        if (complete) size else e
                    }
                    if (end < 0) break
                    val n = minOf(buf.size.toLong(), end - p, b + 1 - p).toInt()
                    rd.seek(p); rd.readFully(buf, 0, n)
                    out.write(buf, 0, n); p += n
                    out.flush()   // 받는 대로 바로 넘김 (재생기가 다음에 찾을 곳을 빨리 알게)
                }
                out.flush()
            } finally { rd.close() }
        } catch (e: Exception) {
            // 재생기가 연결을 끊음 (다른 곳을 찾거나 닫음) — 보통 일
        } finally { try { s.close() } catch (e: Exception) {} }
    }
}
