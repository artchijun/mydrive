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
    @Volatile private var mainPos = 0L          // 주 받기가 지금 받는 곳
    @Volatile private var sideGen = 0           // 곁 받기 번호 (새로 시작하면 앞의 것은 멈춤)
    @Volatile private var sidePos = -1L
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
        Thread({ fetch(0, 0) }, "VideoStream-main").apply { isDaemon = true }.start()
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
    /** from 부터 받음. gen==0 이면 주 받기(끝까지, 빈 곳을 모두 채움), 아니면 곁 받기(받은 곳에 닿거나 새 곁 받기가 생기면 멈춤) */
    private fun fetch(from: Long, gen: Int) {
        val main = gen == 0
        val syno = Syno(ctx)
        var pos = from
        var fails = 0
        val buf = ByteArray(128 * 1024)
        while (!closed) {
            pos = synchronized(lock) { nextGap(if (main) 0 else pos) }
            if (pos < 0) break
            if (!main && (gen != sideGen || pos - from > 32L * 1024 * 1024)) break
            val c = try {
                (URL(syno.originalUrl(ns, it)).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000; readTimeout = 30_000
                    setRequestProperty("Range", "bytes=$pos-")
                    if (responseCode != 206) {
                        val code = responseCode; disconnect()
                        if (code == 200 && pos == 0L) { /* Range 를 모르는 서버: 처음부터 그대로 */ } else throw java.io.IOException("HTTP $code")
                    }
                }
            } catch (e: Exception) {
                if (++fails > 5 || closed) break
                if (fails == 2) try { syno.relogin() } catch (x: Exception) {}
                Thread.sleep(1000L * fails); continue
            }
            var stop = false
            try {
                val inp = c.inputStream
                try {
                    while (!closed) {
                        if (!main && gen != sideGen) { stop = true; break }
                        val n = inp.read(buf, 0, minOf(buf.size.toLong(), size - pos).toInt())
                        if (n <= 0) break
                        val ok = synchronized(lock) {
                            if (closed) false else {
                            raf.seek(pos); raf.write(buf, 0, n)
                            add(pos, pos + n)
                            lock.notifyAll(); true }
                        }
                        if (!ok) { stop = true; break }
                        pos += n
                        if (main) mainPos = pos else sidePos = pos
                        fails = 0
                        // 이미 받은 곳(곁 받기가 채운 곳)에 닿으면 다음 빈 곳으로 다시 연결
                        if (pos >= size || synchronized(lock) { coveredEnd(pos) } >= 0) break
                    }
                } finally { try { inp.close() } catch (e: Exception) {} }
            } catch (e: Exception) {
                if (++fails > 5) break
                Thread.sleep(500L * fails)
            } finally { c.disconnect() }
            if (stop) break
            if (!main && synchronized(lock) { coveredEnd(pos) } >= 0) break   // 곁 받기: 받은 곳과 이어짐 → 끝
        }
        if (main) finishIfComplete()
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

    /** p 를 곧 받도록: 주 받기가 곧 닿을 곳이 아니면 그곳부터 곁 받기 */
    private fun want(p: Long) {
        val near = 4L * 1024 * 1024
        if (p >= mainPos && p - mainPos < near) return
        if (sidePos >= 0 && p >= sidePos && p - sidePos < near) return
        val g = ++sideGen
        sidePos = p
        Thread({ fetch(p, g) }, "VideoStream-side").apply { isDaemon = true }.start()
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
                    if (p - a > 0 && (p - a) % (1L shl 20) < n) out.flush()
                }
                out.flush()
            } finally { rd.close() }
        } catch (e: Exception) {
            // 재생기가 연결을 끊음 (다른 곳을 찾거나 닫음) — 보통 일
        } finally { try { s.close() } catch (e: Exception) {} }
    }
}
