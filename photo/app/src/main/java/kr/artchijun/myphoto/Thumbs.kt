package kr.artchijun.myphoto

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 썸네일 불러오기: 메모리(가장 빠름) → 휴대폰 저장소 캐시 → NAS.
 *   화면에 새로 나온 것부터 먼저 받음 (나중에 부탁한 것이 앞으로: LIFO) — 빨리 넘길 때 지나간 칸은 건너뜀
 *   캐시 열쇠는 시놀로지의 cache_key (사진이 바뀌면 열쇠도 바뀜)
 */
object Thumbs {
    private val mem = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 6).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    /** 나중 부탁이 먼저 (LIFO) 인 일꾼 묶음 */
    private fun lifo(n: Int) = ThreadPoolExecutor(n, n, 30, TimeUnit.SECONDS, object : LinkedBlockingDeque<Runnable>() {
        override fun offer(e: Runnable) = offerFirst(e)
    }).apply { allowCoreThreadTimeOut(true) }
    // 휴대폰 안(캐시·안드로이드 썸네일)은 빠른 일꾼, NAS 에서 받는 것은 따로 많이 — 받는 것을 기다리느라 캐시에 있는 것까지 늦어지지 않게
    private val pool = lifo(3)
    private val net = lifo(16)
    /** 작은 썸네일은 RGB_565 로 (메모리 절반 → 더 많이 기억) */
    private val small = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
    private fun decode(path: String, size: String) = if (size == "sm") BitmapFactory.decodeFile(path, small) else BitmapFactory.decodeFile(path)
    private val main = Handler(Looper.getMainLooper())
    private var dir: File? = null
    private const val DISK_MAX = 400L * 1024 * 1024
    @Volatile private var diskUsed = -1L

    private fun disk(ctx: Context): File = dir ?: File(ctx.cacheDir, "thumbs").also { d ->
        d.mkdirs(); dir = d
        pool.execute { d.listFiles { _, n -> n.startsWith("orig_") }?.forEach { it.delete() } }   // 0.5.22 까지 방향을 잃은 채 만들어 둔 것
    }

    fun cached(key: String): Bitmap? = mem.get(key)

    /** 서버에 썸네일이 없던 것 (10분 기억) — 다시 그릴 때 서버를 묻느라 회색으로 기다리지 않고 바로 대신할 그림으로 */
    private val noThumb = java.util.concurrent.ConcurrentHashMap<String, Long>()
    fun serverMissing(ns: String, cacheKey: String, type: String = "unit"): Boolean =
        noThumb["$ns|$type|$cacheKey"]?.let { t -> System.currentTimeMillis() - t < 10 * 60_000 } ?: false

    /** iv 에 썸네일을 넣음. 같은 칸이 다른 사진으로 재활용되면 늦게 온 그림은 버림 */
    fun load(iv: ImageView, ns: String, unitId: Long, cacheKey: String, size: String, type: String = "unit", item: Item? = null, onDone: ((Bitmap?) -> Unit)? = null) {
        val key = "$ns|$type|$cacheKey|$size"
        val same = iv.tag == key && iv.drawable != null   // 같은 사진을 다시 그리는 것(목록 새로 고침): 있던 그림을 지우지 않음
        iv.tag = key
        mem.get(key)?.let { iv.setImageBitmap(it); onDone?.invoke(it); return }
        if (!same) iv.setImageDrawable(null)
        val ctx = iv.context.applicationContext
        pool.execute {
            if (iv.tag != key) return@execute   // 이미 다른 사진 칸이 됨
            // ① 휴대폰 캐시에 있으면 바로
            val hit = try { fromDisk(ctx, key, cacheKey, size, type) } catch (e: Exception) { null }
            if (hit != null) { main.post { if (iv.tag == key) { iv.setImageBitmap(hit); onDone?.invoke(hit) } }; return@execute }
            // ② 같은 파일이 휴대폰에 있으면 서버에 묻지 않고 거기서
            val own = item?.let { fromPhone(ctx, it, size) }
            if (own != null) { mem.put(key, own); main.post { if (iv.tag == key) { iv.setImageBitmap(own); onDone?.invoke(own) } }; return@execute }
            // ③ NAS 에서 (많이 함께)
            net.execute {
                if (iv.tag != key) return@execute
                // 연결이 잠깐 끊긴 것(터널)이면 두 번까지 다시 — 서버가 '없음'이라고 한 것(SynoError)은 바로 포기
                var bmp: Bitmap? = null
                for (i in 0..2) {
                    bmp = try { get(ctx, ns, unitId, cacheKey, size, type) } catch (e: SynoError) { noThumb["$ns|$type|$cacheKey"] = System.currentTimeMillis(); null } catch (e: Exception) { if (i < 2 && iv.tag == key) { Thread.sleep(800L * (i + 1)); continue }; null }
                    break
                }
                main.post { if (iv.tag == key) { if (bmp != null) iv.setImageBitmap(bmp); onDone?.invoke(bmp) } }
            }
        }
    }
    /** 일하는 스레드에서: 휴대폰에 있는 똑같은 파일의 썸네일 (안드로이드가 방향까지 맞춰 줌). 없으면 null */
    private fun fromPhone(ctx: Context, it: Item, size: String): Bitmap? = Library.phoneSame(it)?.let { p ->
        val px = when (size) { "xl" -> 1280; "m" -> 512; else -> 320 }
        try { ctx.contentResolver.loadThumbnail(p.uri, android.util.Size(px, px), null) } catch (e: Exception) { null }
    }
    /** 메모리에 있는 이 사진의 그림 (작은 것이라도) — 크게 보기에서 먼저 보여 줄 것 */
    fun anyCached(ns: String, it: Item): Bitmap? =
        mem.get("$ns|unit|${it.cacheKey}|xl") ?: mem.get("$ns|unit|${it.cacheKey}|m") ?: mem.get("$ns|unit|${it.cacheKey}|sm") ?: mem.get("$ns|orig|${it.cacheKey}|sm")
    private fun fromDisk(ctx: Context, key: String, cacheKey: String, size: String, type: String): Bitmap? {
        val f = File(disk(ctx), "${type}_${cacheKey}_$size.jpg".replace('/', '_'))
        if (f.length() <= 0) return null
        return decode(f.path, size)?.also { mem.put(key, it) }
    }

    /** 일하는 스레드에서: 썸네일 비트맵 (캐시 → NAS) */
    fun get(ctx: Context, ns: String, unitId: Long, cacheKey: String, size: String, type: String = "unit"): Bitmap? {
        val key = "$ns|$type|$cacheKey|$size"
        mem.get(key)?.let { return it }
        val f = File(disk(ctx), "${type}_${cacheKey}_$size.jpg".replace('/', '_'))
        if (f.length() > 0) decode(f.path, size)?.let { f.setLastModified(System.currentTimeMillis()); if (size != "xl") mem.put(key, it); return it }
        val tmp = File(f.path + ".part${Thread.currentThread().id}")   // 같은 것을 둘이 함께 받아도 섞이지 않게
        Syno(ctx).thumbStream(ns, unitId, cacheKey, size, type).use { inp -> tmp.outputStream().use { inp.copyTo(it, 64 * 1024) } }
        if (!tmp.renameTo(f)) { tmp.delete(); return null }
        trim(f.length())
        val b = decode(f.path, size) ?: return null
        if (size != "xl") mem.put(key, b)   // 큰 그림(뷰어용 1280)은 메모리에 두지 않음 — 목록의 작은 썸네일이 밀려나지 않게
        return b
    }

    /** 휴대폰에만 있는 사진: 안드로이드가 만들어 둔 썸네일 */
    fun loadLocal(iv: ImageView, uri: String, onDone: (Bitmap?) -> Unit) {
        val key = "local|$uri"
        val same = iv.tag == key && iv.drawable != null
        iv.tag = key
        mem.get(key)?.let { b -> iv.setImageBitmap(b); onDone(b); return }
        if (!same) iv.setImageDrawable(null)
        val ctx = iv.context.applicationContext
        pool.execute {
            if (iv.tag != key) return@execute
            val b = try { ctx.contentResolver.loadThumbnail(android.net.Uri.parse(uri), android.util.Size(320, 320), null) } catch (e: Exception) { null }
            if (b != null) mem.put(key, b)
            main.post { if (iv.tag == key) { if (b != null) iv.setImageBitmap(b); onDone(b) } }
        }
    }

    /**
     * 시놀로지가 아직 썸네일을 못 만든 사진: 전에 만든 것 → 휴대폰의 같은 파일 → 사진 안에 든 작은 그림(앞부분만 받음) → 원본(8MB 이하)을 받아 줄임.
     * 만든 것은 캐시에 둠
     */
    fun loadFromOriginal(iv: ImageView, ns: String, it: Item, onDone: (Bitmap?) -> Unit) {
        val key = "$ns|orig|${it.cacheKey}|sm"
        val same = iv.tag == key && iv.drawable != null
        iv.tag = key
        mem.get(key)?.let { b -> iv.setImageBitmap(b); onDone(b); return }
        if (!same) iv.setImageDrawable(null)
        val ctx = iv.context.applicationContext
        fun done(b: Bitmap?) { if (b != null) mem.put(key, b); main.post { if (iv.tag == key) { if (b != null) iv.setImageBitmap(b); onDone(b) } } }
        pool.execute {
            if (iv.tag != key) return@execute
            val quick = try { origCache(ctx, it, 320).takeIf { f -> f.length() > 0 }?.let { f -> BitmapFactory.decodeFile(f.path) } ?: fromPhone(ctx, it, "sm") } catch (e: Exception) { null }
            if (quick != null) { done(quick); return@execute }
            if (it.video) { done(null); return@execute }
            net.execute {
                if (iv.tag != key) return@execute
                done(try { smallFromOriginal(ctx, ns, it, 320, 8L * 1024 * 1024) } catch (e: Exception) { null })
            }
        }
    }
    private fun origCache(ctx: Context, it: Item, min: Int) = File(disk(ctx), "origr_${it.cacheKey}_${min}.jpg".replace('/', '_'))

    /** 일하는 스레드에서: 썸네일이 없는 사진의 줄인 그림 (방향도 바르게). 만든 것은 디스크 캐시에. maxSize 보다 큰 원본은 통째로 받지 않음 */
    fun smallFromOriginal(ctx: Context, ns: String, it: Item, min: Int = 320, maxSize: Long = 20L * 1024 * 1024): Bitmap? {
        if (it.video || it.size <= 0) return null
        val f = origCache(ctx, it, min)
        if (f.length() > 0) return BitmapFactory.decodeFile(f.path)
        val syno = Syno(ctx)
        fun keep(b: Bitmap): Bitmap { f.outputStream().use { out -> b.compress(Bitmap.CompressFormat.JPEG, 85, out) }; trim(f.length()); return b }
        // 카메라 사진(JPEG)은 앞부분에 작은 그림이 들어 있음 → 256KB 만 받아 그것을 씀
        if (min <= 320 && it.size > 512 * 1024 && it.name.lowercase().let { n -> n.endsWith(".jpg") || n.endsWith(".jpeg") }) {
            val head = try { syno.open({ syno.originalUrl(ns, it) }, 30_000).let { c -> try { readHead(c.inputStream, 256 * 1024) } finally { c.disconnect() } } } catch (e: java.io.IOException) { null }
            head?.let { h -> exifThumb(h) }?.let { b -> return keep(b) }
        }
        if (it.size > maxSize) return null
        val bytes = syno.open({ syno.originalUrl(ns, it) }, 60_000).inputStream.use { inp -> inp.readBytes() }
        // ImageDecoder 는 사진의 방향(EXIF)대로 돌려서 줌 (BitmapFactory 는 돌리지 않아 누워 보였음)
        val b = android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(java.nio.ByteBuffer.wrap(bytes))) { dec, info, _ ->
            val s = minOf(info.size.width, info.size.height)
            if (s > min) dec.setTargetSize(maxOf(1, (info.size.width.toLong() * min / s).toInt()), maxOf(1, (info.size.height.toLong() * min / s).toInt()))
            dec.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
        }
        return keep(b)
    }
    private fun readHead(inp: java.io.InputStream, max: Int): ByteArray {
        val buf = ByteArray(max); var n = 0
        while (n < max) { val r = inp.read(buf, n, max - n); if (r < 0) break; n += r }
        return buf.copyOf(n)
    }
    /** 사진 앞부분에 든 작은 그림 (짧은 변 200 이상일 때만), 방향대로 돌려서 */
    private fun exifThumb(head: ByteArray): Bitmap? = try {
        val x = android.media.ExifInterface(java.io.ByteArrayInputStream(head))
        val b = if (x.hasThumbnail()) x.thumbnailBitmap else null
        if (b == null || minOf(b.width, b.height) < 200) null
        else upright(b, x.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1))
    } catch (e: Exception) { null }
    /** EXIF 방향 값(1~8) → 시계 방향으로 돌릴 각도와 좌우 뒤집기 (뒤집기를 먼저) */
    fun turnOf(orientation: Int): Pair<Int, Boolean> = when (orientation) {
        2 -> 0 to true; 3 -> 180 to false; 4 -> 180 to true; 5 -> 270 to true; 6 -> 90 to false; 7 -> 90 to true; 8 -> 270 to false; else -> 0 to false
    }
    private fun upright(b: Bitmap, orientation: Int): Bitmap {
        val (deg, flip) = turnOf(orientation)
        if (deg == 0 && !flip) return b
        val m = android.graphics.Matrix().apply { if (flip) postScale(-1f, 1f); postRotate(deg.toFloat()) }
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
    }

    /** 캐시가 정한 크기를 넘으면 오래 안 본 것부터 지움 */
    @Synchronized private fun trim(added: Long) {
        val d = dir ?: return
        if (diskUsed < 0) diskUsed = d.listFiles()?.sumOf { it.length() } ?: 0
        diskUsed += added
        if (diskUsed <= DISK_MAX) return
        val files = d.listFiles()?.sortedBy { it.lastModified() } ?: return
        for (x in files) { if (diskUsed <= DISK_MAX * 8 / 10) break; diskUsed -= x.length(); x.delete() }
    }

    // ---------- 원본 받기 (동영상 재생·공유·저장에 같이 씀) ----------
    private const val ORIG_MAX = 1024L * 1024 * 1024
    fun origFile(ctx: Context, it: Item): File = File(File(ctx.cacheDir, "orig").apply { mkdirs() }, "${it.id}_${it.name}")
    fun origReady(ctx: Context, it: Item): File? = origFile(ctx, it).takeIf { f -> it.size > 0 && f.length() == it.size }

    /** 원본 캐시가 1GB 를 넘지 않게 오래 안 본 것부터 지움 (it 이 들어갈 자리) */
    fun makeRoom(ctx: Context, it: Item) {
        val f = origFile(ctx, it)
        f.parentFile!!.listFiles()?.filter { x -> x != f && x.path != f.path + ".part" }?.sortedBy { x -> x.lastModified() }?.let { all ->
            var sum = all.sumOf { x -> x.length() } + it.size
            for (x in all) { if (sum < ORIG_MAX) break; sum -= x.length(); x.delete() }
        }
    }

    /**
     * 일하는 스레드에서: 원본을 앱 캐시에 받음. 받다 멈춘 것(.part)은 이어서 받음.
     * progress(받은 바이트), canceled() 가 참이면 멈추고 null (받은 데까지는 남겨 둠)
     */
    fun fetchOriginal(ctx: Context, ns: String, it: Item, progress: (Long) -> Unit = {}, canceled: () -> Boolean = { false }): File? {
        val f = origFile(ctx, it)
        // 뷰어가 받으면서 재생하는 중이면 그것이 끝나기를 기다림 (같은 .part 를 둘이 쓰지 않게)
        VideoStream.active[it.id]?.let { s -> while (!s.isDone) { if (canceled()) return null; progress(s.got); Thread.sleep(300) } }
        if (it.size > 0 && f.length() == it.size) { f.setLastModified(System.currentTimeMillis()); return f }
        makeRoom(ctx, it)
        val tmp = File(f.path + ".part")
        val syno = Syno(ctx)
        var have = tmp.length()
        var c: java.net.HttpURLConnection? = null
        if (have > 0) {   // 이어받기: 서버가 Range 를 받아 주면(206) 뒤에 붙임
            c = try {
                (java.net.URL(syno.originalUrl(ns, it)).openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = 10_000; readTimeout = 60_000; setRequestProperty("Range", "bytes=$have-")
                    if (responseCode != 206 || contentType?.startsWith("video") == false && contentType?.startsWith("application/json") == true) { disconnect(); throw java.io.IOException() }
                }
            } catch (e: Exception) { null }
            if (c == null) { tmp.delete(); have = 0 }
        }
        val conn = c ?: syno.open({ syno.originalUrl(ns, it) }, 60_000)
        try {
            conn.inputStream.use { inp ->
                java.io.FileOutputStream(tmp, have > 0).use { out ->
                    val buf = ByteArray(256 * 1024)
                    var last = 0L
                    progress(have)
                    while (true) {
                        if (canceled()) return null
                        val n = inp.read(buf); if (n < 0) break
                        out.write(buf, 0, n); have += n
                        val now = System.currentTimeMillis(); if (now - last > 150) { last = now; progress(have) }
                    }
                }
            }
        } finally { conn.disconnect() }
        progress(have)
        if (it.size > 0 && have != it.size) throw java.io.IOException("받은 크기가 맞지 않음")
        if (!tmp.renameTo(f)) throw java.io.IOException("저장하지 못함")
        return f
    }

    // ---------- 동영상 첫 화면 (시놀로지가 아직 썸네일을 못 만든 동영상) ----------
    private val vid = lifo(2)

    /** 칸에 동영상의 한 장면을 넣음: 받아 둔 원본이 있으면 거기서, 없으면 NAS 의 원본에서 필요한 부분만 읽어 (Range) */
    fun loadVideoFrame(iv: ImageView, ns: String, it: Item, onDone: (Bitmap?) -> Unit) {
        val key = "$ns|vframe|${it.id}_${it.size}|sm"
        val same = iv.tag == key && iv.drawable != null
        iv.tag = key
        mem.get(key)?.let { b -> iv.setImageBitmap(b); onDone(b); return }
        if (!same) iv.setImageDrawable(null)
        val ctx = iv.context.applicationContext
        vid.execute {
            if (iv.tag != key) return@execute
            val b = fromPhone(ctx, it, "sm")?.also { x -> mem.put(key, x) } ?: try { videoFrame(ctx, ns, it, 320) } catch (e: Throwable) { android.util.Log.w("Myphoto", "동영상 장면을 뜨지 못함: ${it.name}", e); null }
            main.post { if (iv.tag == key) { if (b != null) iv.setImageBitmap(b); onDone(b) } }
        }
    }

    /** 일하는 스레드에서: 동영상의 한 장면 (짧은 변이 min 정도). 만든 것은 디스크·메모리 캐시에 */
    fun videoFrame(ctx: Context, ns: String, it: Item, min: Int = 320): Bitmap? {
        val key = "$ns|vframe|${it.id}_${it.size}|" + (if (min <= 320) "sm" else "$min")
        mem.get(key)?.let { return it }
        val f = File(disk(ctx), "vframe_${it.id}_${it.size}_$min.jpg")
        if (f.length() > 0) BitmapFactory.decodeFile(f.path)?.let { b -> mem.put(key, b); return b }
        val mmr = android.media.MediaMetadataRetriever()
        try {
            val local = origReady(ctx, it)
            if (local != null) mmr.setDataSource(local.path)
            else if (it.local != null) mmr.setDataSource(ctx, android.net.Uri.parse(it.local))
            else mmr.setDataSource(Syno(ctx).originalUrl(ns, it), HashMap())
            val dur = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
            val at = minOf(1_000_000L, dur * 1000 / 3)   // 1초쯤 (짧으면 앞쪽 1/3) — 맨 첫 장면은 까만 경우가 많음
            val vw = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val vh = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val box = min * 3 / 2
            var b = (if (vw > 0 && vh > 0) mmr.getScaledFrameAtTime(at, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, box, box) else null)
                ?: mmr.getFrameAtTime(at, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
            // 세로로 찍은 동영상: 장면이 아직 눕혀져 있으면 돌림 (기기에 따라 이미 돌려서 줌)
            if ((rot == 90 || rot == 270) && vw > 0 && vh > 0 && (b.width > b.height) == (vw > vh))
                b = Bitmap.createBitmap(b, 0, 0, b.width, b.height, android.graphics.Matrix().apply { postRotate(rot.toFloat()) }, true)
            val s = minOf(b.width, b.height)
            if (s > min * 5 / 4) b = Bitmap.createScaledBitmap(b, b.width * min / s, b.height * min / s, true)
            f.outputStream().use { out -> b.compress(Bitmap.CompressFormat.JPEG, 85, out) }; trim(f.length())
            mem.put(key, b)
            return b
        } finally { try { mmr.release() } catch (e: Exception) {} }
    }

    fun clear(ctx: Context) { mem.evictAll(); disk(ctx).listFiles()?.forEach { it.delete() }; diskUsed = 0 }
    fun diskSize(ctx: Context): Long = disk(ctx).listFiles()?.sumOf { it.length() } ?: 0
}
