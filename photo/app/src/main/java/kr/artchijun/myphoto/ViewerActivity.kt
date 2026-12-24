package kr.artchijun.myphoto

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.text.TextUtils
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import org.json.JSONArray
import java.io.File
import java.util.concurrent.Executors

/**
 * 사진 보기: 옆으로 넘기기 (손가락을 따라 밀리고 옆 사진이 이어져 들어옴: Flip), 길게 눌러 메뉴 (사진 복사 …), 두 손가락 확대, 두 번 눌러 확대. 먼저 큰 썸네일(1280)을 바로 보이고,
 * 확대하면 원본을 받아 바꿔 끼움. 동영상은 받으면서 바로 재생 (VideoStream: 휴대폰 안 중계기 — 재생기가 찾는 곳을
 * 먼저 받아 주고 뒤에서 끝까지 받아 캐시에 둠). 받아 둔 것은 바로 재생. 아주 큰 동영상(1.5GB 넘음)은 NAS 에서 그대로.
 * 아래 단추: 정보 · 즐겨찾기 · 휴대폰에 저장 · 공유 · 지우기
 */
class ViewerActivity : Activity() {
    override fun attachBaseContext(base: Context) { super.attachBaseContext(Ui.wrap(base)) }
    companion object {
        /** 격자에서 넘겨받는 사진 목록 (수만 장이라 Intent 대신 여기 둠) */
        var items: List<Item> = emptyList()
        var ns: String = Photos.TEAM
        /** 지우거나 즐겨찾기를 바꾼 것 (격자가 돌아와서 반영) */
        val removed = HashSet<Long>()
        val changed = HashMap<Long, Item>()
        fun open(ctx: Context, list: List<Item>, index: Int, ns: String) {
            items = ArrayList(list); this.ns = ns
            ctx.startActivity(Intent(ctx, ViewerActivity::class.java).putExtra("index", index))
        }
    }

    private lateinit var ui: Ui
    private lateinit var ph: Photos
    private val bg = Executors.newFixedThreadPool(3)
    private val ahead = Executors.newFixedThreadPool(4)   // 이웃 사진 미리 받기
    private var index = 0
    @Volatile private var seq = 0
    private var stream: VideoStream? = null
    private lateinit var stage: Flip
    private lateinit var page: FrameLayout          // 지금 보는 사진·동영상이 들어 있는 장
    private var zoom: ZoomView? = null
    private var mediaBar: MediaController? = null
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var title: TextView
    private lateinit var sub: TextView
    private lateinit var spin: ProgressBar
    private lateinit var heart: ImageView
    private var bars = true

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(android.R.style.Theme_Material_NoActionBar)
        super.onCreate(savedInstanceState)
        ui = Ui(this); ph = Photos(this)
        if (items.isEmpty()) { finish(); return }
        index = (savedInstanceState?.getInt("index") ?: intent.getIntExtra("index", 0)).coerceIn(0, items.size - 1)
        window.statusBarColor = Color.BLACK; window.navigationBarColor = Color.BLACK
        val w = Color.WHITE
        title = ui.label("", 15f, w).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.MIDDLE }
        sub = ui.label("", 12f, 0xFFBBBBBB.toInt()).apply { setSingleLine() }
        topBar = ui.row(ui.iconBtn(Glyph("back", w), "닫기") { finish() }, ui.col(title, sub).apply { layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(6) } }).apply {
            setBackgroundColor(0x99000000.toInt()); setPadding(ui.dp(4), ui.dp(4), ui.dp(8), ui.dp(4))
        }
        heart = ui.iconBtn(Glyph("heart", w), "즐겨찾기") { toggleFav() }
        fun slot(v: View) = v.apply { layoutParams = LinearLayout.LayoutParams(0, ui.dp(52), 1f) }
        bottomBar = ui.row(
            slot(ui.iconBtn(Glyph("info", w), "정보") { info() }), slot(heart),
            slot(ui.iconBtn(Glyph("download", w), "휴대폰에 저장") { save() }),
            slot(ui.iconBtn(Glyph("share", w), "공유") { share() }),
            slot(ui.iconBtn(Glyph("trash", w), "지우기") { delete() }),
        ).apply { setBackgroundColor(0x99000000.toInt()) }
        spin = ProgressBar(this).apply { visibility = View.GONE }
        stage = Flip(this).apply {
            setBackgroundColor(Color.BLACK)
            canDrag = { zoom?.atBase ?: true }
            side = { d -> sidePage(d) }
            onStart = { mediaBar?.hide() }
            onTurn = { d, v -> if (!isDestroyed) { index += d; show(((v as? ViewGroup)?.getChildAt(0) as? ImageView)?.drawable as? BitmapDrawable) } }
            onEdge = { d -> Toast.makeText(this@ViewerActivity, if (d < 0) "첫 사진" else "마지막 사진", Toast.LENGTH_SHORT).show() }
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(stage)
            addView(spin, FrameLayout.LayoutParams(ui.dp(44), ui.dp(44), Gravity.CENTER))
            addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
            addView(bottomBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        }
        ui.insets(root)
        setContentView(root)
        show()
    }

    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putInt("index", index) }
    override fun onDestroy() { super.onDestroy(); stream?.close(); stream = null; bg.shutdownNow(); ahead.shutdownNow() }

    private val cur get() = items[index]

    private fun toggleBars() {
        bars = !bars
        val v = if (bars) View.VISIBLE else View.GONE
        topBar.visibility = v; bottomBar.visibility = v
    }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean { Sheet.track(e); return super.dispatchTouchEvent(e) }

    /** 넘길 때 옆에서 이어져 들어오는 장 (d: -1 앞, 1 뒤). 가진 그림을 바로 보이고, 큰 그림이 준비되면 바꿔 끼움. 없으면 null */
    private fun sidePage(d: Int): View? {
        val it = items.getOrNull(index + d) ?: return null
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        val box = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); addView(iv, FrameLayout.LayoutParams(-1, -1)) }
        if (it.video) box.addView(ImageView(this).apply { setImageDrawable(Glyph("play", Color.WHITE)); alpha = 0.85f }, FrameLayout.LayoutParams(ui.dp(56), ui.dp(56), Gravity.CENTER))
        val ns = ViewerActivity.ns
        val small = if (it.video && it.noServerThumb) Thumbs.cached("$ns|vframe|${it.id}_${it.size}|sm") else Thumbs.anyCached(ns, it)
        small?.let { b -> iv.setImageDrawable(BitmapDrawable(resources, b)) }
        try { ahead.execute {
            if (stage.isSide(box)) {
                val b = when {
                    it.video -> null
                    it.local != null -> decodeUri(Uri.parse(it.local), 2048)
                    else -> fromPhone(it, 2048) ?: if (it.noServerThumb) null else try { Thumbs.get(this, ns, it.unitId, it.cacheKey, "xl") } catch (_: Exception) { null }
                }
                if (b != null) runOnUiThread { iv.setImageDrawable(BitmapDrawable(resources, b)) }
            }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {}
        return box
    }

    /** 지금 차례의 사진을 보임. ready: 넘기면서 이미 보이던 그림 (깜빡이지 않게 그대로 이어서 보임) */
    private fun show(ready: BitmapDrawable? = null) {
        val my = ++seq
        val it = cur
        title.text = it.name
        sub.text = PhotoGrid.stamp(it.time) + "  ·  " + Fmt.size(it.size) + "  ·  ${index + 1}/${items.size}" + (if (it.local != null) "  ·  휴대폰에만 (백업 안 됨)" else "")
        heart.setImageDrawable(Glyph(if (it.fav) "heartOn" else "heart", Color.WHITE))
        page = FrameLayout(this); stage.setPage(page); zoom = null; mediaBar = null
        stream?.let { s -> bg.execute { s.close() } }; stream = null
        if (it.video) { playVideo(it); return }
        if (it.local != null) { showLocal(it, my, ready); return }
        val zv = ZoomView(this, { toggleBars() }, { holdMenu() }, { loadOriginal(it, my) }); zoom = zv
        page.addView(zv, FrameLayout.LayoutParams(-1, -1))
        if (ready != null) zv.set(ready, ready.bitmap.width, ready.bitmap.height, true)
        else Thumbs.anyCached(ViewerActivity.ns, it)?.let { zv.set(BitmapDrawable(resources, it), it.width, it.height, true) }
        spin.visibility = View.VISIBLE
        bg.execute {
            if (my != seq) return@execute   // 기다리는 사이에 이미 다른 사진으로 넘어감
            // 같은 파일이 휴대폰에 있으면 그것을 바로, 없으면 서버의 큰 썸네일 (아직 못 만든 것은 묻지 않고 원본으로)
            val b = fromPhone(it, 2048) ?: if (it.noServerThumb) null else try { Thumbs.get(this, ViewerActivity.ns, it.unitId, it.cacheKey, "xl") } catch (e: Exception) { null }
            runOnUiThread {
                if (my != seq) return@runOnUiThread
                spin.visibility = View.GONE
                if (b != null) zv.set(BitmapDrawable(resources, b), b.width, b.height, true)
                else loadOriginal(it, my, failToast = true)   // 시놀로지가 아직 썸네일을 못 만든 사진: 원본으로 보여 줌
            }
            // 이웃 사진 5장(뒤 3 · 앞 2)을 따로 함께 미리 받기 — 지금 보는 사진이 미리 받기를 기다리지 않게, 이미 넘어갔으면 건너뜀
            val at = items.indexOf(it)
            if (my == seq && !isDestroyed) for (k in intArrayOf(at + 1, at - 1, at + 2, at + 3, at - 2)) {
                val n = items.getOrNull(k)?.takeIf { n -> !n.video && n.local == null && !n.noServerThumb && Library.phoneSame(n) == null } ?: continue
                try { ahead.execute {
                    if (Math.abs(index - k) <= 3) try { Thumbs.get(this, ViewerActivity.ns, n.unitId, n.cacheKey, "xl") } catch (_: Exception) {}
                } } catch (_: java.util.concurrent.RejectedExecutionException) { break }
            }
        }
    }

    /** 일하는 스레드에서: 휴대폰에 있는 똑같은 파일을 열어 줄인 그림 (방향도 바르게). 없거나 못 열면 null */
    private fun fromPhone(it: Item, max: Int): Bitmap? = Library.phoneSame(it)?.let { p -> decodeUri(p.uri, max) }
    private fun decodeUri(uri: Uri, max: Int): Bitmap? = try {
        android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(contentResolver, uri)) { dec, info, _ ->
            val s = maxOf(info.size.width, info.size.height)
            if (s > max) dec.setTargetSize(maxOf(1, info.size.width * max / s), maxOf(1, info.size.height * max / s))
            dec.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
        }
    } catch (e: Exception) { null }

    /** 휴대폰에만 있는 사진: 휴대폰의 파일을 바로 보여 줌 */
    private fun showLocal(it: Item, my: Int, ready: BitmapDrawable?) {
        val zv = ZoomView(this, { toggleBars() }, { holdMenu() }, {}); zoom = zv
        page.addView(zv, FrameLayout.LayoutParams(-1, -1))
        if (ready != null) zv.set(ready, ready.bitmap.width, ready.bitmap.height, true)
        spin.visibility = View.VISIBLE
        bg.execute {
            val b = decodeUri(Uri.parse(it.local), 4096)
            runOnUiThread {
                if (my != seq) return@runOnUiThread
                spin.visibility = View.GONE
                if (b != null) zv.set(BitmapDrawable(resources, b), b.width, b.height, false) else Toast.makeText(this, "사진을 열지 못했습니다", Toast.LENGTH_SHORT).show()
            }
        }
    }
    private fun localOnly(): Boolean { if (cur.local == null) return false; Toast.makeText(this, "휴대폰에만 있는 사진입니다 (아직 백업 안 됨)", Toast.LENGTH_SHORT).show(); return true }

    /** 크게 확대했을 때: 원본을 받아 더 선명하게 (한 번만) */
    private fun loadOriginal(it: Item, my: Int, failToast: Boolean = false) {
        if (it.size > 60L * 1024 * 1024) { if (failToast) Toast.makeText(this, "사진을 불러오지 못했습니다", Toast.LENGTH_SHORT).show(); return }
        spin.visibility = View.VISIBLE
        bg.execute {
            if (my != seq) return@execute
            val b = fromPhone(it, 4096) ?: try { decodeLimited(fetchOriginal(it)) } catch (e: Exception) { null }
            runOnUiThread {
                if (my != seq) return@runOnUiThread
                spin.visibility = View.GONE
                val zv = zoom ?: return@runOnUiThread
                if (b != null) zv.set(BitmapDrawable(resources, b), b.width, b.height, false)
                else if (failToast) Toast.makeText(this, "사진을 불러오지 못했습니다", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** 원본을 앱 캐시에 받음 (공유·저장에도 씀) */
    private fun fetchOriginal(it: Item): File = Thumbs.fetchOriginal(this, ViewerActivity.ns, it) ?: throw java.io.IOException("멈춤")

    /** 원본이 너무 크면 화면에 맞게 줄여서 (메모리 보호) — 방향(EXIF)도 바르게 */
    private fun decodeLimited(f: File): Bitmap? = try {
        val src = android.graphics.ImageDecoder.createSource(f)
        android.graphics.ImageDecoder.decodeBitmap(src) { dec, info, _ ->
            val max = 4096
            val s = maxOf(info.size.width, info.size.height)
            if (s > max) dec.setTargetSize(info.size.width * max / s, info.size.height * max / s)
            dec.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
        }
    } catch (e: Exception) { null }

    private fun playVideo(it: Item) {
        val my = seq
        val vv = VideoView(this)
        val mc = MediaController(this); mc.setAnchorView(vv); vv.setMediaController(mc); mediaBar = mc
        page.addView(vv, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        // 재생이 시작될 때까지 보이는 그림: 시놀로지 썸네일 또는 직접 뜬 장면
        val poster = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.BLACK) }
        page.addView(poster, FrameLayout.LayoutParams(-1, -1))
        val ns = ViewerActivity.ns
        (if (it.noServerThumb) Thumbs.cached("$ns|vframe|${it.id}_${it.size}|sm") else Thumbs.cached("$ns|unit|${it.cacheKey}|sm"))?.let { b -> poster.setImageBitmap(b) }
        if (it.local == null) bg.execute {
            val b = (if (it.noServerThumb) null else try { Thumbs.get(this, ns, it.unitId, it.cacheKey, "xl") } catch (e: Exception) { null })
                ?: try { Thumbs.videoFrame(this, ns, it, 720) } catch (e: Throwable) { null }
            runOnUiThread { if (my == seq && b != null && poster.visibility == View.VISIBLE) poster.setImageBitmap(b) }
        }
        // 받는 중 표시: 진행 막대 + "12.3 / 42.5 MB"
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
        val note = ui.label("", 13f, Color.WHITE).apply { gravity = Gravity.CENTER; setShadowLayer(4f, 0f, 1f, Color.BLACK) }
        val box = ui.col(note, bar).apply { setPadding(ui.dp(40), 0, ui.dp(40), 0); visibility = View.GONE }
        page.addView(box, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        spin.visibility = View.VISIBLE

        fun start(uri: Uri) {
            box.visibility = View.GONE
            vv.setVideoURI(uri)
            vv.setOnPreparedListener { mp ->
                spin.visibility = View.GONE
                mp.setOnInfoListener { _, what, _ ->
                    when (what) {
                        android.media.MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> poster.visibility = View.GONE
                        android.media.MediaPlayer.MEDIA_INFO_BUFFERING_START -> spin.visibility = View.VISIBLE   // 받기를 기다리는 중
                        android.media.MediaPlayer.MEDIA_INFO_BUFFERING_END -> spin.visibility = View.GONE
                    }
                    false
                }
                vv.start()
            }
            vv.setOnErrorListener { _, _, _ -> spin.visibility = View.GONE; Toast.makeText(this, "이 동영상은 재생하지 못했습니다 — 공유로 다른 앱에서 열어 보세요", Toast.LENGTH_LONG).show(); true }
        }
        when {
            it.local != null -> start(Uri.parse(it.local))
            Thumbs.origReady(this, it) != null -> start(Uri.fromFile(Thumbs.origReady(this, it)))
            it.size > 1536L * 1024 * 1024 -> bg.execute {   // 아주 큰 것은 캐시에 두지 않고 NAS 에서 그대로
                val url = try { Syno(this).originalUrl(ns, it) } catch (e: Exception) { null }
                runOnUiThread { if (my != seq) return@runOnUiThread; if (url == null) { spin.visibility = View.GONE; Toast.makeText(this, "동영상을 열지 못했습니다", Toast.LENGTH_SHORT).show() } else start(Uri.parse(url)) }
            }
            else -> bg.execute {   // 받으면서 재생
                val st = VideoStream(this, ns, it)
                val url = try { st.start() } catch (e: Exception) { null }
                runOnUiThread {
                    if (my != seq || isDestroyed) { bg.execute { st.close() }; return@runOnUiThread }
                    if (url == null) { spin.visibility = View.GONE; Toast.makeText(this, "동영상을 열지 못했습니다", Toast.LENGTH_SHORT).show(); return@runOnUiThread }
                    stream = st
                    start(Uri.parse(url))
                    // 받은 양 (재생 막대 위 작은 글씨) — 다 받으면 사라짐
                    note.textSize = 11f; box.setPadding(ui.dp(16), 0, ui.dp(16), 0)
                    (box.layoutParams as FrameLayout.LayoutParams).apply { gravity = Gravity.TOP or Gravity.END; topMargin = ui.dp(64) }
                    bar.visibility = View.GONE
                    val hist = ArrayDeque<Pair<Long, Long>>()   // (때, 받은 양) — 최근 3초 속도
                    val tick = object : Runnable { override fun run() {
                        if (my != seq || stream !== st) return
                        if (st.got >= it.size) { box.visibility = View.GONE; return }
                        val now = System.currentTimeMillis(); hist.addLast(now to st.got); while (hist.size > 7) hist.removeFirst()
                        val sp = hist.first().let { (t, g) -> if (now - t > 400) (st.got - g) * 1000 / (now - t) else -1 }
                        box.visibility = View.VISIBLE
                        note.text = "받는 중 ${Fmt.size(st.got)} / ${Fmt.size(it.size)}" + (if (sp >= 0) " · ${Fmt.size(sp)}/s" else "")
                        note.postDelayed(this, 500)
                    } }
                    tick.run()
                }
            }
        }
        // 한 번 누르면 재생 막대, 길게 누르면 메뉴 (옆으로 넘기기는 바탕 층 Flip 이 맡음)
        val gd = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean { if (mc.isShowing) mc.hide() else mc.show(); return true }
            override fun onLongPress(e: MotionEvent) = holdMenu()
        })
        val touch = View.OnTouchListener { _, e -> gd.onTouchEvent(e); true }
        vv.setOnTouchListener(touch); poster.setOnTouchListener(touch)
    }

    // ---------- 길게 누르기 ----------
    private fun holdMenu() {
        val it = cur
        stage.hold(); stage.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        val list = ArrayList<Sheet.Item>()
        if (!it.video) list += Sheet.Item("사진 복사", "다른 앱에 붙여 넣을 수 있게 복사합니다", "copy") { copy(it) }
        list += Sheet.Item("공유", "다른 앱으로 바로 보냅니다", "share") { share() }
        if (it.local == null) list += Sheet.Item("휴대폰에 저장", "원본을 휴대폰에 받아 둡니다", "download") { save() }
        list += Sheet.Item("정보", "찍은 때 · 폴더 · 장소", "info") { info() }
        Sheet.menu(this, ui, null, listOf(Sheet.Section(null, list)))
    }

    /** 사진을 클립보드에. 앱 캐시에 따로 둔 사본을 건네므로 원본 캐시를 비워도 붙여넣기가 됨 */
    private fun copy(it: Item) {
        val here = it.local != null || Thumbs.origReady(this, it) != null || Library.phoneSame(it) != null
        if (!here) Toast.makeText(this, "받는 중…", Toast.LENGTH_SHORT).show()
        bg.execute {
            val uri = try { FilesProvider.uriFor(this, clipFile(it)) } catch (e: Exception) { null }
            runOnUiThread {
                val err = if (uri == null) "사진을 받지 못해 복사하지 못했습니다" else try {
                    getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newUri(contentResolver, it.name, uri)); null
                } catch (e: Exception) { "복사하지 못했습니다" }
                Toast.makeText(this, err ?: "사진을 복사했습니다", Toast.LENGTH_SHORT).show()
            }
        }
    }
    /** 복사용 사본: JPG·PNG·GIF·WEBP 는 원본 그대로, 그 밖(HEIC 등)은 어디에나 붙도록 JPG 로. 최근 5장만 남김 */
    private fun clipFile(it: Item): File {
        val dir = File(cacheDir, "clip").apply { mkdirs() }
        dir.listFiles()?.sortedByDescending { f -> f.lastModified() }?.drop(4)?.forEach { f -> f.deleteRecursively() }
        val sub = File(dir, System.currentTimeMillis().toString()).apply { mkdirs() }   // 이름이 같은 사진끼리 덮어쓰지 않게
        val local = if (it.local != null) Uri.parse(it.local) else Library.phoneSame(it)?.uri
        val asIs = pastable(it.name)
        val out = File(sub, if (asIs) it.name else it.name.substringBeforeLast('.') + ".jpg")
        val src = if (local == null) fetchOriginal(it) else null
        if (asIs) (if (src != null) src.inputStream() else contentResolver.openInputStream(local!!)!!).use { i -> out.outputStream().use { o -> i.copyTo(o) } }
        else {
            val b = (if (src != null) decodeLimited(src) else decodeUri(local!!, 4096)) ?: throw java.io.IOException("열지 못함")
            out.outputStream().use { o -> b.compress(Bitmap.CompressFormat.JPEG, 93, o) }
        }
        return out
    }

    // ---------- 단추 ----------
    private fun info() {
        val it = cur
        if (it.local != null) {
            val p = Library.phone(this).firstOrNull { x -> -x.key == it.id }
            AlertDialog.Builder(this).setTitle("정보").setMessage("이름: ${it.name}\n찍은 때: ${PhotoGrid.stamp(it.time)}\n크기: ${Fmt.size(it.size)}\n휴대폰 폴더: ${p?.rel?.trimEnd('/') ?: "?"}\n\n서버에서 같은 사진을 찾지 못했습니다 (백업 안 됨).").setPositiveButton("닫기", null).show()
            return
        }
        val lines = arrayListOf("이름: ${it.name}", "찍은 때: ${PhotoGrid.stamp(it.time)}", "크기: ${Fmt.size(it.size)}" + (if (it.w > 0) "  ·  ${it.w}×${it.h}" else ""))
        val dlg = AlertDialog.Builder(this).setTitle("정보").setMessage(lines.joinToString("\n") + "\n\n더 불러오는 중…").setPositiveButton("닫기", null).show()
        bg.execute {
            val more = try {
                val d = ph.syno.call("${ViewerActivity.ns}.Browse.Item", "get", 7, mapOf("id" to JSONArray(listOf(it.id)), "additional" to listOf("exif", "address", "description", "tag", "person")))
                val item = d.optJSONArray("list")?.optJSONObject(0)
                val o = item?.optJSONObject("additional")
                val out = ArrayList<String>()
                // 자리: 서버 폴더와 휴대폰 폴더 (휴대폰 것이 편집돼 크기가 다르면 알림)
                val fid = item?.optLong("folder_id")?.takeIf { f -> f > 0 } ?: it.folderId
                if (fid > 0) out += "서버 폴더: " + Library.folderPath(this, fid)
                Library.phone(this)
                val copies = Library.phoneCopies(it)
                out += if (copies.isEmpty()) "휴대폰: 없음 (지웠거나 휴지통)"
                    else copies.joinToString("\n") { c -> "휴대폰 폴더: " + c.rel.trimEnd('/') + (if (c.size != it.size) "  (편집됨 · ${Fmt.size(c.size)})" else "") }
                out += ""
                o?.optJSONObject("exif")?.let { e -> listOf("camera" to "카메라", "lens" to "렌즈", "aperture" to "조리개", "exposure_time" to "셔터", "iso" to "ISO", "focal_length" to "초점거리")
                    .forEach { (k, n) -> e.optString(k).takeIf { v -> v.isNotEmpty() }?.let { v -> out += "$n: $v" } } }
                o?.optJSONObject("address")?.let { a -> listOf("country", "state", "city", "district", "route").map { k -> a.optString(k) }.filter { v -> v.isNotEmpty() }.distinct().joinToString(" ").takeIf { v -> v.isNotEmpty() }?.let { v -> out += "장소: $v" } }
                o?.optJSONArray("person")?.let { p -> List(p.length()) { i -> p.getJSONObject(i).optString("name") }.filter { n -> n.isNotEmpty() }.takeIf { n -> n.isNotEmpty() }?.let { n -> out += "인물: " + n.joinToString(", ") } }
                o?.optString("description")?.takeIf { v -> v.isNotEmpty() }?.let { v -> out += "설명: $v" }
                out.joinToString("\n")
            } catch (e: Exception) { "더 불러오지 못했습니다 (${e.message})" }
            runOnUiThread { if (dlg.isShowing) dlg.setMessage(lines.joinToString("\n") + (if (more.isNotEmpty()) "\n\n$more" else "")) }
        }
    }

    private fun toggleFav() {
        if (localOnly()) return
        val it = cur; val on = !it.fav
        bg.execute {
            val err = try { ph.setFavorite(ViewerActivity.ns, listOf(it.id), on); null } catch (e: Exception) { e.message }
            runOnUiThread {
                if (err != null) { Toast.makeText(this, "즐겨찾기를 바꾸지 못했습니다: $err", Toast.LENGTH_SHORT).show(); return@runOnUiThread }
                val n = it.copy(fav = on); (items as? MutableList<Item>)?.set(items.indexOf(it), n); changed[n.id] = n
                if (cur.id == n.id) heart.setImageDrawable(Glyph(if (on) "heartOn" else "heart", Color.WHITE))
            }
        }
    }

    /** 휴대폰의 사진 폴더(Pictures/Myphoto)에 원본 저장 */
    private fun save() {
        if (localOnly()) return
        val it = cur
        Toast.makeText(this, "받는 중…", Toast.LENGTH_SHORT).show()
        bg.execute {
            val err = try {
                val f = fetchOriginal(it)
                val video = it.video
                val v = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, it.name)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, (if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES) + "/Myphoto")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val coll = if (video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val uri = contentResolver.insert(coll, v) ?: throw java.io.IOException("저장할 곳을 만들지 못함")
                contentResolver.openOutputStream(uri)!!.use { o -> f.inputStream().use { inp -> inp.copyTo(o) } }
                contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                null
            } catch (e: Exception) { e.message ?: "저장하지 못했습니다" }
            runOnUiThread { Toast.makeText(this, err ?: "휴대폰에 저장했습니다 (${if (it.video) "Movies" else "Pictures"}/Myphoto)", Toast.LENGTH_SHORT).show() }
        }
    }

    private fun share() {
        val it = cur
        if (it.local != null) {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(if (it.video) "video/*" else "image/*").putExtra(Intent.EXTRA_STREAM, Uri.parse(it.local))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "공유"))
            return
        }
        Toast.makeText(this, "받는 중…", Toast.LENGTH_SHORT).show()
        bg.execute {
            val f = try { fetchOriginal(it) } catch (e: Exception) { null }
            runOnUiThread {
                if (f == null) { Toast.makeText(this, "받지 못했습니다", Toast.LENGTH_SHORT).show(); return@runOnUiThread }
                val uri = FilesProvider.uriFor(this, f)
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(FilesProvider.mimeOf(f.name)).putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "공유"))
            }
        }
    }

    private fun delete() {
        if (localOnly()) return
        val it = cur
        AlertDialog.Builder(this).setTitle("지울까요?").setMessage("${it.name}\n\n시놀로지에서 지웁니다. 공유 폴더 휴지통이 켜져 있으면 DSM 휴지통에서 되살릴 수 있습니다.")
            .setPositiveButton("지우기") { _, _ ->
                bg.execute {
                    val err = try { ph.delete(ViewerActivity.ns, listOf(it.id)); null } catch (e: Exception) { e.message }
                    runOnUiThread {
                        if (err != null) { Toast.makeText(this, "지우지 못했습니다: $err", Toast.LENGTH_SHORT).show(); return@runOnUiThread }
                        removed += it.id
                        val list = ArrayList(items); list.removeAll { x -> x.id == it.id }; items = list
                        if (items.isEmpty()) { finish(); return@runOnUiThread }
                        index = index.coerceAtMost(items.size - 1); show()
                    }
                }
            }.setNegativeButton("그만", null).show()
    }
}

/** 다른 앱에 원본 그대로 붙여 넣어도 되는 그림 종류인지 */
internal fun pastable(name: String) = name.substringAfterLast('.', "").lowercase() in setOf("jpg", "jpeg", "png", "gif", "webp")

/** 확대·이동되는 그림 칸. 원래 크기일 때 옆으로 넘기는 것은 바깥의 Flip 이 맡음. 길게 누르면 hold, 크게 확대하면 onDeep (원본 받기) */
class ZoomView(ctx: Context, private val tap: () -> Unit, private val hold: () -> Unit, private val onDeep: () -> Unit) : ImageView(ctx) {
    private val m = Matrix()
    private var base = 1f
    private var cur = 1f
    private var dw = 0; private var dh = 0
    private var deepAsked = false
    private var preview = true
    /** 확대하지 않은 상태 (옆으로 밀면 넘겨도 됨) */
    val atBase get() = cur <= base * 1.02f

    init { scaleType = ScaleType.MATRIX; setBackgroundColor(Color.BLACK) }

    /** 그림 넣기. 미리보기(썸네일)에서 원본으로 바꿀 때는 지금 확대 상태를 그대로 이어감 */
    fun set(d: Drawable, w: Int, h: Int, isPreview: Boolean) {
        val keep = drawable != null && !isPreview && dw > 0 && cur > base * 1.02f
        val oldDw = dw; val vals = FloatArray(9); m.getValues(vals)
        setImageDrawable(d); dw = w; dh = h; preview = isPreview
        if (keep) {   // 같은 화면 비율로 이어서
            val k = oldDw.toFloat() / w
            m.preScale(k, k); cur *= k; base = minOf(width.toFloat() / dw, height.toFloat() / dh); imageMatrix = m
        } else fit()   // 바로 맞춤 (한 박자 늦으면 넘길 때 깜빡임). 아직 크기가 없으면 onSizeChanged 에서
    }

    private fun fit() {
        if (dw <= 0 || width == 0) return
        base = minOf(width.toFloat() / dw, height.toFloat() / dh); cur = base
        m.reset(); m.postScale(base, base); m.postTranslate((width - dw * base) / 2, (height - dh * base) / 2); imageMatrix = m
    }
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); fit() }

    private fun clamp() {
        val r = RectF(0f, 0f, dw.toFloat(), dh.toFloat()); m.mapRect(r)
        val dx = if (r.width() <= width) (width - r.width()) / 2 - r.left else if (r.left > 0) -r.left else if (r.right < width) width - r.right else 0f
        val dy = if (r.height() <= height) (height - r.height()) / 2 - r.top else if (r.top > 0) -r.top else if (r.bottom < height) height - r.bottom else 0f
        m.postTranslate(dx, dy); imageMatrix = m
        if (preview && !deepAsked && cur > base * 1.8f) { deepAsked = true; onDeep() }
    }

    private val sg = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val k = (cur * d.scaleFactor).coerceIn(base, base * 10) / cur
            cur *= k; m.postScale(k, k, d.focusX, d.focusY); clamp(); return true
        }
    })
    private val gd = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { tap(); return true }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (cur > base * 1.05f) fit() else { val k = 2.5f; cur *= k; m.postScale(k, k, e.x, e.y); clamp() }
            return true
        }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (cur > base * 1.02f) { m.postTranslate(-dx, -dy); clamp() }
            return true
        }
        override fun onLongPress(e: MotionEvent) { if (!sg.isInProgress) hold() }
    })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        sg.onTouchEvent(e); if (!sg.isInProgress) gd.onTouchEvent(e)
        return true
    }
}
