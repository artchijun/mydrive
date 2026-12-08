package kr.artchijun.mydrive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * PC 에서 이 휴대폰 열기: 켜 두는 동안 NAS 에 늘 물어보고(긴 기다림), PC Mydrive 가 보낸 요청(목록·받기·올리기·지우기·만들기·옮기기)을
 *   이 휴대폰 저장소에서 처리해 돌려줌. NAS 가 중간에서 이어 줌 (server/phonerelay.go) → 같은 와이파이든 밖이든 NAS 에만 닿으면 됨.
 *   PC 에서는 웹드라이브(예: P:)로 붙음. 켜져 있는 동안 알림이 떠 있음 (끄기 단추).
 *   같은 와이파이면 더 빠르게: 휴대폰이 작은 HTTP 서버를 열고, 폴더 맨 위 목록에 그 주소·열쇠(direct)를 실어 보냄.
 *   PC 가 그 주소에 닿으면 NAS 를 거치지 않고 휴대폰과 바로 주고받음 (닿지 않으면 NAS 중계 그대로).
 */
class PhoneShareService : Service() {
    companion object {
        private const val CH = "phoneshare"
        private const val ID = 2
        @Volatile var running = false
            private set
        @Volatile var status = ""
            private set
        /** 켜고 꺼질 때 부름 (보고 있는 화면을 새로 — 알림의 [끄기]로 꺼도 앱 안 글씨가 바로 바뀌게). 화면 스레드에서 부름 */
        @Volatile var listener: (() -> Unit)? = null
        private fun changed() { listener?.let { l -> android.os.Handler(android.os.Looper.getMainLooper()).post { l() } } }
        fun start(ctx: Context) { Prefs(ctx).putBool("phoneShare", true); ctx.startForegroundService(Intent(ctx, PhoneShareService::class.java)) }
        fun stop(ctx: Context) { Prefs(ctx).putBool("phoneShare", false); ctx.stopService(Intent(ctx, PhoneShareService::class.java)) }
        /** 켜져 있으면 끄고, 꺼져 있으면 켬 (홈·왼쪽 메뉴·빠른 설정 타일·앱 아이콘 길게 누르기에서 같이 씀). 켰으면 true */
        fun toggle(ctx: Context): Boolean {
            if (running) { stop(ctx); return false }
            if (!Prefs(ctx).paired) { android.widget.Toast.makeText(ctx, "먼저 NAS 에 연결해 주세요 (설정 → 연결)", android.widget.Toast.LENGTH_LONG).show(); return false }
            start(ctx); return true
        }
        /** 한 줄 요약: 켜짐/꺼짐 */
        fun summary(): String = if (running) "켜짐 — PC 에서 이 휴대폰을 열 수 있음" else "꺼짐 — 누르면 켬"
        /** 빠른 설정 타일 다시 그리기 */
        fun refreshTile(ctx: Context) { try { android.service.quicksettings.TileService.requestListeningState(ctx, android.content.ComponentName(ctx, PhoneShareTile::class.java)) } catch (_: Exception) {} }
        /** NAS 가 받아 주는 휴대폰 이름 (글자·숫자·공백·_·-·.) */
        fun name(ctx: Context): String = Prefs(ctx).str("phoneName", android.os.Build.MODEL ?: "휴대폰").replace(Regex("[^\\p{L}\\p{N}_ .-]"), "_").trim().take(40).ifEmpty { "휴대폰" }
    }

    @Volatile private var stopping = false
    private val workers = ArrayList<Thread>()
    private lateinit var pf: Prefs
    private lateinit var fs: Fs
    private lateinit var root: File
    @Volatile private var server: String? = null
    // 같은 와이파이에서 PC 와 바로 주고받기
    @Volatile private var local: ServerSocket? = null
    private val key: String = java.util.UUID.randomUUID().toString().replace("-", "") + java.util.UUID.randomUUID().toString().replace("-", "")

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        pf = Prefs(this); fs = Fs(this, pf.api())
        root = fs.volumes().first().root
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CH, "PC 에서 휴대폰 열기", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { stop(this); return START_NOT_STICKY }
        startForeground(ID, note("NAS 에 연결하는 중…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (!running) {
            running = true; stopping = false
            refreshTile(this); changed()
            repeat(3) { n -> workers += Thread({ loop(n) }, "phoneshare-$n").apply { start() } }   // 동시에 3가지 요청까지
            workers += Thread({ localMain() }, "phoneshare-local").apply { start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopping = true; running = false; status = ""; refreshTile(this); changed()
        try { local?.close() } catch (_: Exception) {}
        local = null
        workers.forEach { it.interrupt() }; workers.clear(); super.onDestroy()
    }

    private fun note(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, SettingsActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, PhoneShareService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CH).setSmallIcon(R.drawable.ic_stat).setOngoing(true).setContentIntent(open)
            .setContentTitle("PC 에서 이 휴대폰 열기 · ${name(this)}").setContentText(text)
            .addAction(Notification.Action.Builder(null, "끄기", stop).build()).build()
    }
    private fun setStatus(s: String) { if (s != status) { status = s; getSystemService(NotificationManager::class.java).notify(ID, note(s)) } }

    // ---------- NAS 에 물어보기 ----------
    private fun pickServer(): String? {
        server?.let { return it }
        for (s in pf.servers) if (Api.ping(s, 4000)) { server = s.trimEnd('/'); return server }
        return null
    }
    private fun open(method: String, path: String, timeout: Int = 60_000): HttpURLConnection {
        val s = pickServer() ?: throw IOException("NAS 에 닿지 않음")
        val c = URL(s + path).openConnection() as HttpURLConnection
        c.requestMethod = method; c.connectTimeout = 10_000; c.readTimeout = timeout
        c.setRequestProperty("Authorization", "Bearer " + pf.token)
        return c
    }

    private fun loop(n: Int) {
        var fails = 0
        while (!stopping) {
            try {
                val st = android.os.StatFs(root.path)
                val c = open("GET", "/v1/phone/poll?name=" + Api.enc(name(this)) + "&total=${st.totalBytes}&free=${st.availableBytes}", 70_000)
                val code = c.responseCode
                if (code == 204) { c.disconnect(); fails = 0; setStatus("켜짐 — PC 의 Mydrive 에서 이 휴대폰을 웹드라이브로 붙일 수 있음"); continue }
                if (code != 200) throw IOException("NAS 응답 $code")
                val j = JSONObject(c.inputStream.bufferedReader().readText()); c.disconnect()
                fails = 0
                setStatus("켜짐 — PC 가 쓰는 중")
                handle(j)
            } catch (e: Exception) {
                if (stopping) break
                fails++; server = null
                setStatus(if (pf.paired) "NAS 에 닿지 않음 — 다시 시도 중" else "NAS 연결이 필요합니다 (설정 → 연결)")
                try { Thread.sleep(minOf(30_000L, 3_000L * fails)) } catch (x: InterruptedException) { break }
            }
        }
    }

    // ---------- PC 의 요청 처리 ----------
    private class Reply(val status: Int, val type: String = "application/json", val body: ByteArray? = null,
                        val file: File? = null, val off: Long = 0, val len: Long = 0, val range: String? = null, val entry: String? = null)

    private fun q(query: String): Map<String, String> = query.split('&').filter { it.contains('=') }
        .associate { URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8") }

    private fun rel(p: String?): String {
        val r = (p ?: "").trim('/')
        if (r.split('/').any { it == ".." }) throw IOException("경로가 올바르지 않음")
        return r
    }
    private fun entry(f: File, p: String) = JSONObject().put("p", p).put("d", f.isDirectory).put("s", if (f.isDirectory) 0 else f.length())
        .put("m", f.lastModified() * 1_000_000).put("i", (f.path.hashCode().toLong() and 0xffffffffL))
    private fun json(o: Any, status: Int = 200) = Reply(status, body = o.toString().toByteArray())
    private fun err(status: Int, msg: String) = json(JSONObject().put("error", "phone").put("msg", msg), status)

    private fun handle(j: JSONObject) {
        val id = j.getString("id")
        val body: (OutputStream) -> Unit = { out ->   // PC 가 보낸 본문은 NAS 에서 받아 옴
            val c = open("GET", "/v1/phone/body?id=$id", 30 * 60_000)
            try { c.inputStream.use { it.copyTo(out, 256 * 1024) } } finally { c.disconnect() }
        }
        val r = try { work(j, body) } catch (e: Exception) { err(500, e.message ?: e.javaClass.simpleName) }
        // 답 보내기 (본문은 그대로 흘려보냄)
        val c = open("POST", "/v1/phone/reply?id=$id", 30 * 60_000)
        c.doOutput = true
        c.setRequestProperty("X-Status", r.status.toString())
        c.setRequestProperty("X-Type", r.type)
        r.range?.let { c.setRequestProperty("X-Range", it) }
        r.entry?.let { c.setRequestProperty("X-Entry", it) }
        val n = r.body?.size?.toLong() ?: r.len
        c.setRequestProperty("X-Length", n.toString())
        c.setFixedLengthStreamingMode(n)
        c.outputStream.use { o -> writeBody(r, o) }
        c.responseCode; c.disconnect()
    }
    private fun writeBody(r: Reply, o: OutputStream) {
        if (r.body != null) o.write(r.body)
        else if (r.file != null) RandomAccessFile(r.file, "r").use { f ->
            f.seek(r.off); val buf = ByteArray(256 * 1024); var left = r.len
            while (left > 0) { val k = f.read(buf, 0, minOf(buf.size.toLong(), left).toInt()); if (k < 0) break; o.write(buf, 0, k); left -= k }
        }
    }

    // ---------- 같은 와이파이: PC 와 바로 ----------
    /** 와이파이(사설망) IPv4 주소 — 없으면 null (휴대폰 데이터만 쓰는 중) */
    private fun lanIp(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .sortedBy { if (it.name.startsWith("wlan")) 0 else if (it.name.startsWith("rmnet") || it.name.startsWith("ccmni")) 2 else 1 }
            .flatMap { it.inetAddresses.toList() }.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
    } catch (e: Exception) { null }
    private fun direct(): JSONObject? {
        val s = local ?: return null
        val ip = lanIp() ?: return null
        return JSONObject().put("addr", "$ip:${s.localPort}").put("key", key)
    }
    private fun localMain() {
        while (!stopping) {
            try {
                val s = ServerSocket(); s.reuseAddress = true; s.bind(InetSocketAddress(0)); local = s
                while (!stopping) { val k = s.accept(); Thread({ serveConn(k) }, "phoneshare-conn").apply { isDaemon = true; start() } }
            } catch (e: Exception) {
                if (stopping) break
                try { Thread.sleep(5_000) } catch (x: InterruptedException) { break }
            } finally { try { local?.close() } catch (_: Exception) {}; local = null }
        }
    }
    private fun readLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
            if (sb.length > 16384) throw IOException("머리글이 너무 김")
        }
    }
    /** 본문 길이만큼만 읽는 흐름 */
    private class Limited(val inp: InputStream, var left: Long) : InputStream() {
        override fun read(): Int { if (left <= 0) return -1; val b = inp.read(); if (b >= 0) left--; return b }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val k = inp.read(b, off, minOf(len.toLong(), left).toInt()); if (k > 0) left -= k; return k
        }
    }
    /** chunked 본문 */
    private inner class Chunked(val inp: InputStream) : InputStream() {
        var left = 0L; var end = false
        private fun next(): Boolean {
            if (end) return false
            if (left == 0L) {
                var l = readLine(inp) ?: return false.also { end = true }
                if (l.isEmpty()) l = readLine(inp) ?: return false.also { end = true }
                left = l.substringBefore(';').trim().toLong(16)
                if (left == 0L) { while (true) { val t = readLine(inp) ?: break; if (t.isEmpty()) break }; end = true; return false }
            }
            return true
        }
        override fun read(): Int { if (!next()) return -1; val b = inp.read(); if (b >= 0) left--; return b }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (!next()) return -1
            val k = inp.read(b, off, minOf(len.toLong(), left).toInt()); if (k > 0) left -= k; return k
        }
    }
    private fun serveConn(sock: Socket) {
        try {
            sock.soTimeout = 120_000; sock.tcpNoDelay = true
            val inp = BufferedInputStream(sock.getInputStream(), 64 * 1024)
            val out = BufferedOutputStream(sock.getOutputStream(), 256 * 1024)
            while (!stopping) {
                val line = readLine(inp) ?: break
                if (line.isEmpty()) continue
                val parts = line.split(' ')
                if (parts.size < 2) break
                val method = parts[0]; val target = parts[1]
                val h = HashMap<String, String>()
                while (true) { val l = readLine(inp) ?: break; if (l.isEmpty()) break; val i = l.indexOf(':'); if (i > 0) h[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim() }
                val len = h["content-length"]?.toLongOrNull()
                val bodyIn: InputStream = when {
                    h["transfer-encoding"]?.contains("chunked", true) == true -> Chunked(inp)
                    len != null -> Limited(inp, len)
                    else -> Limited(inp, 0)
                }
                val path = target.substringBefore('?'); var query = target.substringAfter('?', "")
                h["range"]?.let { query += "&_range=" + URLEncoder.encode(it, "UTF-8") }
                val r = try {
                    when {
                        h["authorization"] != "Bearer $key" -> err(401, "열쇠가 맞지 않음")
                        path == "/v1/ping" -> json(JSONObject().put("ok", true).put("phone", name(this)))
                        else -> work(JSONObject().put("id", "d" + System.nanoTime()).put("method", method).put("path", path).put("query", query)) { o -> bodyIn.copyTo(o, 256 * 1024) }
                    }
                } catch (e: Exception) { err(500, e.message ?: e.javaClass.simpleName) }
                val buf = ByteArray(64 * 1024); while (bodyIn.read(buf) >= 0) {}   // 읽지 않은 본문은 버림 (다음 요청을 위해)
                val n = r.body?.size?.toLong() ?: r.len
                val sb = StringBuilder("HTTP/1.1 ${r.status} ${if (r.status < 400) "OK" else "Error"}\r\n")
                sb.append("Content-Type: ${r.type}\r\nContent-Length: $n\r\nConnection: keep-alive\r\n")
                r.range?.let { sb.append("Content-Range: $it\r\n") }
                r.entry?.let { sb.append("X-Mydrive-Entry: $it\r\n") }
                sb.append("\r\n")
                out.write(sb.toString().toByteArray())
                writeBody(r, out); out.flush()
                setStatus("켜짐 — PC 가 쓰는 중 (같은 와이파이로 바로)")
                if (h["connection"].equals("close", true)) break
            }
        } catch (_: Exception) {
        } finally { try { sock.close() } catch (_: Exception) {} }
    }

    private fun work(j: JSONObject, body: (OutputStream) -> Unit): Reply {
        val qs = q(j.optString("query"))
        val method = j.optString("method")
        when (j.optString("path")) {
            "/v1/list" -> {
                val p = rel(qs["path"]); val d = File(root, p)
                if (!d.isDirectory) return err(404, "그런 폴더가 없음")
                // 파일이 수만 개인 폴더(카메라)도 빨리: 파일마다 속성을 한 번만 읽고, JSON 은 글자로 바로 이어 붙임
                val sb = StringBuilder(64 * 1024)
                sb.append("{\"path\":").append(JSONObject.quote(p)).append(",\"entries\":[")
                var first = true
                java.nio.file.Files.newDirectoryStream(d.toPath()).use { ds ->
                    for (pa in ds) {
                        val n = pa.fileName.toString()
                        if (n == Fs.TRASH_DIR) continue
                        val a = try { java.nio.file.Files.readAttributes(pa, java.nio.file.attribute.BasicFileAttributes::class.java) } catch (e: Exception) { continue }
                        if (!first) sb.append(',')
                        first = false
                        val dir = a.isDirectory
                        sb.append("{\"p\":").append(JSONObject.quote(if (p.isEmpty()) n else "$p/$n"))
                            .append(",\"d\":").append(dir).append(",\"s\":").append(if (dir) 0 else a.size())
                            .append(",\"m\":").append(a.lastModifiedTime().toMillis() * 1_000_000)
                            .append(",\"i\":").append(("${d.path}/$n").hashCode().toLong() and 0xffffffffL).append('}')
                    }
                }
                sb.append(']')
                if (p.isEmpty()) direct()?.let { sb.append(",\"direct\":").append(it.toString()) }   // 맨 위 목록에 바로 닿는 주소를 실어 보냄
                sb.append('}')
                return Reply(200, body = sb.toString().toByteArray())
            }
            "/v1/file" -> {
                val p = rel(qs["path"]); val f = File(root, p)
                when (method) {
                    "GET" -> {
                        if (!f.isFile) return err(404, "그런 파일이 없음")
                        val size = f.length()
                        val rg = qs["_range"]?.removePrefix("bytes=")
                        val ent = "$size:${f.lastModified() * 1_000_000}:${f.path.hashCode().toLong() and 0xffffffffL}"
                        if (rg != null && rg.contains('-')) {
                            val a = rg.substringBefore('-').toLongOrNull() ?: 0
                            val b = (rg.substringAfter('-').toLongOrNull() ?: (size - 1)).coerceAtMost(size - 1)
                            if (a >= size) return Reply(416, range = "bytes */$size")
                            return Reply(206, "application/octet-stream", file = f, off = a, len = b - a + 1, range = "bytes $a-$b/$size", entry = ent)
                        }
                        return Reply(200, "application/octet-stream", file = f, off = 0, len = size, entry = ent)
                    }
                    "PUT", "POST" -> {
                        if (p.isEmpty()) return err(400, "경로가 없음")
                        f.parentFile?.mkdirs()
                        val tmp = File(f.parentFile, ".mydrive-up-" + j.getString("id"))
                        try { tmp.outputStream().use { body(it) } }
                        catch (e: Exception) { tmp.delete(); throw e }
                        if (f.exists() && !f.delete()) { tmp.delete(); return err(409, "바꿀 수 없음") }
                        if (!tmp.renameTo(f)) { tmp.delete(); return err(500, "저장하지 못함") }
                        qs["mtime"]?.toLongOrNull()?.takeIf { it > 0 }?.let { f.setLastModified(it / 1_000_000) }
                        fs.scan(f)
                        return json(entry(f, p))
                    }
                    "DELETE" -> {
                        if (!f.exists()) return err(404, "없음")
                        fs.delete(Loc("local", root.path), listOf(Item(f.name, f.isDirectory, 0, 0, p)))   // 앱 휴지통으로
                        return json(JSONObject().put("ok", true))
                    }
                }
            }
            "/v1/mkdir" -> {
                val p = rel(qs["path"]); val f = File(root, p)
                if (f.exists()) return if (f.isDirectory) json(entry(f, p)) else err(409, "같은 이름의 파일이 있음")
                if (!f.mkdirs()) return err(500, "폴더를 만들지 못함")
                return json(entry(f, p))
            }
            "/v1/move" -> {
                val from = rel(qs["from"]); val to = rel(qs["to"])
                val a = File(root, from); val b = File(root, to)
                if (!a.exists()) return err(404, "없음")
                if (b.exists() && !b.path.equals(a.path, true)) return err(409, "같은 이름이 있음")
                b.parentFile?.mkdirs()
                if (!a.renameTo(b)) return err(500, "옮기지 못함")
                fs.scan(a); fs.scan(b)
                return json(entry(b, to))
            }
        }
        return err(400, "휴대폰에서 할 수 없는 요청")
    }
}
