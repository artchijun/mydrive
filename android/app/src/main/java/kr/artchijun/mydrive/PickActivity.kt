package kr.artchijun.mydrive

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.LruCache
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.Calendar
import java.util.concurrent.Executors

/**
 * 다른 앱의 '파일 첨부'에서 여는 고르기 화면 (GET_CONTENT).
 *   안드로이드 기본 파일 선택창의 ☰ 메뉴에 'Mydrive' 로 나타나고, 고른 파일을 부른 앱에 읽기 전용으로 건넴.
 *   부른 앱이 바란 형식(type · EXTRA_MIME_TYPES)만 보여 주고, 여러 개는 EXTRA_ALLOW_MULTIPLE 일 때만.
 */
class PickActivity : Activity() {
    private class Row(val head: String?, val loc: Loc?, val item: Item?)
    private class Place(val key: String, val title: String, val glyph: String)

    private lateinit var ui: Ui
    private lateinit var pf: Prefs
    private lateinit var api: Api
    private lateinit var fs: Fs
    private var mimes = listOf("*/*")
    private var multi = false
    private var localOnly = false

    private var place = "recent"
    /** 폴더를 보고 있을 때 그 위치. null = 모아 보기(최근·사진)나 NAS 연결 폴더 목록 */
    private var loc: Loc? = null
    private var rows = listOf<Row>()
    private val sel = LinkedHashMap<String, Pair<Loc, Item>>()
    private var query = ""
    @Volatile private var seq = 0
    @Volatile private var stop = false

    private val main = Handler(Looper.getMainLooper())
    private val work = Executors.newFixedThreadPool(2)
    private val thumbPool = Executors.newFixedThreadPool(3)
    private val thumbs = object : LruCache<String, Bitmap>(24 shl 20) { override fun sizeOf(k: String, b: Bitmap) = b.byteCount }

    private lateinit var chips: LinearLayout
    private lateinit var crumb: TextView
    private lateinit var grid: GridView
    private lateinit var empty: LinearLayout
    private lateinit var bar: LinearLayout
    private lateinit var send: TextView
    private val adapter = Rows()

    override fun attachBaseContext(base: android.content.Context) { super.attachBaseContext(Ui.wrap(base)) }

    override fun onCreate(b: Bundle?) {
        ui = Ui(this)
        if (!ui.dark) setTheme(R.style.AppTheme_Light)
        super.onCreate(b)
        setResult(RESULT_CANCELED)
        pf = Prefs(this); api = pf.api(); fs = Fs(this, api)
        multi = intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
        localOnly = intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false)
        mimes = (intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toList()?.filter { it.isNotBlank() }?.ifEmpty { null } ?: listOf(intent.type ?: "*/*")).map { it.lowercase() }
        cleanCache()
        build()
        open(if (mimes.all { it.startsWith("image/") }) "photo" else "recent")
    }

    override fun onResume() { super.onResume(); if (::grid.isInitialized && rows.isEmpty()) load() }   // 권한을 주고 돌아왔을 때
    override fun onDestroy() { stop = true; work.shutdownNow(); thumbPool.shutdownNow(); super.onDestroy() }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val l = loc
        when {
            l == null -> { @Suppress("DEPRECATION") super.onBackPressed() }
            l.parent() != null && l != startOf(place) -> { loc = l.parent(); load() }
            place == "nas" -> { loc = null; load() }
            else -> { @Suppress("DEPRECATION") super.onBackPressed() }
        }
    }

    // ---------- 화면 ----------
    private fun build() {
        val find = ui.input("파일 이름 검색").apply {
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable) { query = s.toString().trim(); main.removeCallbacks(later); main.postDelayed(later, 350) }
            })
        }
        val top = ui.row(ui.iconBtn(Glyph("close", ui.text), "닫기") { finish() }, find.apply { layoutParams = ui.lp(0, weight = 1f) })
        top.setPadding(ui.dp(4), ui.dp(8), ui.dp(12), ui.dp(4))
        chips = ui.row().apply { setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6)) }
        crumb = ui.label("", 13f, ui.sub).apply {
            setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(6)); isSingleLine = true; ellipsize = TextUtils.TruncateAt.START
        }
        grid = GridView(this).apply {
            adapter = this@PickActivity.adapter; selector = ui.press(); isVerticalScrollBarEnabled = true; isFastScrollEnabled = true
            setOnItemClickListener { _, _, i, _ -> rows.getOrNull(i)?.let { tap(it) } }
        }
        empty = ui.col().apply { gravity = Gravity.CENTER; setPadding(ui.dp(32), 0, ui.dp(32), 0) }
        val body = FrameLayout(this).apply { addView(grid); addView(empty, FrameLayout.LayoutParams(-1, -1)) }
        send = ui.label("", 15f, ui.onAccent, true).apply {
            gravity = Gravity.CENTER; background = ui.press(ui.round(ui.accent, 10), 10); setPadding(0, ui.dp(13), 0, ui.dp(13))
            setOnClickListener { deliver(sel.values.toList()) }
        }
        val clear = ui.label("선택 해제", 14f, ui.sub).apply { setPadding(ui.dp(14), ui.dp(13), ui.dp(14), ui.dp(13)); setOnClickListener { sel.clear(); changed() } }
        bar = ui.row(clear, send.apply { layoutParams = ui.lp(0, weight = 1f) }).apply { setPadding(ui.dp(8), ui.dp(8), ui.dp(12), ui.dp(8)); setBackgroundColor(ui.panel); visibility = View.GONE }
        val all = ui.col(top, chips, crumb,
            body.apply { layoutParams = ui.lp(h = 0, weight = 1f) }, bar)
        all.setBackgroundColor(ui.bg)
        ui.insets(all)
        setContentView(all)
    }

    private val later = Runnable { load() }

    private fun places() = listOfNotNull(Place("recent", "최근", "history"), Place("download", "다운로드", "download"), Place("photo", "사진", "image"),
        Place("phone", "휴대폰", "phone"), if (pf.paired && !localOnly) Place("nas", "NAS", "nas") else null)

    private fun drawChips() {
        chips.removeAllViews()
        for (p in places()) {
            val on = p.key == place
            val fg = if (on) ui.onAccent else ui.text
            chips.addView(ui.col(
                ImageView(this).apply { setImageDrawable(Glyph(p.glyph, fg)); layoutParams = LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)) },
                ui.label(p.title, 12f, fg).apply { gravity = Gravity.CENTER; isSingleLine = true; setPadding(0, ui.dp(4), 0, 0) }
            ).apply {
                gravity = Gravity.CENTER; contentDescription = p.title; isSelected = on
                background = ui.press(ui.round(if (on) ui.accent else ui.panel2, 12), 12)
                layoutParams = LinearLayout.LayoutParams(0, ui.dp(62), 1f).apply { leftMargin = ui.dp(4); rightMargin = ui.dp(4) }
                setOnClickListener { open(p.key) }
            })
        }
    }

    private fun startOf(p: String): Loc? {
        val root = fs.volumes().first().root.path
        return when (p) { "download" -> Loc("local", root, "Download"); "phone" -> Loc("local", root); else -> null }
    }

    private fun open(p: String) { place = p; loc = startOf(p); drawChips(); load() }

    private fun okType(name: String): Boolean {
        val m = FilesProvider.mimeOf(name).lowercase()
        return mimes.any { it == "*/*" || it == m || (it.endsWith("/*") && m.startsWith(it.dropLast(1))) }
    }

    private fun load() {
        val my = ++seq; val l = loc; val p = place; val q = query
        crumb.text = when {
            l != null -> (if (l.kind == "nas") "NAS › " + l.root else "휴대폰") + (if (l.path.isEmpty()) "" else " › " + l.path.replace("/", " › "))
            p == "nas" -> "NAS"; p == "photo" -> "사진 · 최신순"; else -> "최근 파일"
        }
        if (p != "nas" && !fs.canReadAll()) { show(emptyList()); needAccess(); return }
        note("불러오는 중…")
        rows = emptyList(); adapter.notifyDataSetChanged()
        work.execute {
            val r = try { Result.success(fetchRows(l, p, q) { my != seq || stop }) } catch (e: Exception) { Result.failure(e) }
            main.post {
                if (my != seq || stop) return@post
                r.onSuccess { show(it); if (it.isEmpty()) note(if (q.isEmpty()) "보여 줄 파일이 없습니다" else "‘$q’ 을(를) 찾지 못했습니다") }
                    .onFailure { show(emptyList()); note(it.message ?: "불러오지 못했습니다") }
            }
        }
    }

    private fun fetchRows(l: Loc?, p: String, q: String, canceled: () -> Boolean): List<Row> {
        fun hit(n: String) = q.isEmpty() || n.contains(q, true)
        if (l != null) {
            val list = if (q.isEmpty()) fs.list(l, false) else fs.search(l, q, "", false, canceled).first
            return list.filter { it.dir || okType(it.name) }
                .sortedWith(compareBy<Item> { !it.dir }.thenByDescending { if (it.dir) 0L else it.mtimeMs }.thenBy { it.name.lowercase() })
                .map { Row(null, l, it) }
        }
        if (p == "nas") return api.roots().filter { hit(it.name) }.map { Row(null, null, Item(it.name, true, 0, 0, "")) }
        val root = fs.volumes().first().root.path; val base = Loc("local", root)
        if (p == "photo") return (Lib.list(this, root, "image") + Lib.list(this, root, "video")).filter { okType(it.name) && hit(it.name) }
            .sortedByDescending { it.mtimeMs }.map { Row(null, base, it) }
        val out = ArrayList<Row>(); var last = ""
        for (it in Lib.recent(this, root) { n -> okType(n) && hit(n) }) {
            val d = dayName(it.mtimeMs)
            if (d != last) { out += Row(d, null, null); last = d }
            out += Row(null, base, it)
        }
        return out
    }

    private fun dayName(ms: Long): String {
        val c = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
        val today = c.timeInMillis
        c.add(Calendar.DATE, -1); val yesterday = c.timeInMillis
        c.add(Calendar.DATE, -5); val week = c.timeInMillis
        return when { ms >= today -> "오늘"; ms >= yesterday -> "어제"; ms >= week -> "지난 7일"; else -> "그 이전" }
    }

    private fun show(r: List<Row>) {
        rows = r; empty.removeAllViews()
        val pics = place == "photo"
        grid.numColumns = if (pics) 3 else 1
        grid.horizontalSpacing = if (pics) ui.dp(2) else 0; grid.verticalSpacing = grid.horizontalSpacing
        grid.adapter = adapter   // 칸 모양이 바뀌므로 처음부터 다시
    }

    private fun note(s: String) { empty.removeAllViews(); empty.addView(ui.label(s, 14f, ui.sub).apply { gravity = Gravity.CENTER }) }

    private fun needAccess() {
        note("휴대폰 파일을 보려면 ‘모든 파일 접근’을 허용해 주세요")
        empty.addView(ui.button("허용하러 가기") {
            try {
                if (android.os.Build.VERSION.SDK_INT >= 30) startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
                else requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE, android.Manifest.permission.READ_EXTERNAL_STORAGE), 1)
            } catch (e: Exception) { toast("설정 › 앱 › Mydrive 에서 허용해 주세요") }
        }.apply { layoutParams = ui.lp(top = 16) })
    }

    // ---------- 고르기 ----------
    private fun key(l: Loc, it: Item) = l.kind + "\u0002" + l.root + "\u0002" + it.path

    private fun tap(r: Row) {
        val it = r.item ?: return
        if (r.loc == null) { loc = Loc("nas", it.name); load(); return }            // NAS 연결 폴더
        if (it.dir) { loc = r.loc.copy(path = it.path); load(); return }
        if (!multi) { deliver(listOf(r.loc to it)); return }
        val k = key(r.loc, it)
        if (sel.remove(k) == null) sel[k] = r.loc to it
        changed()
    }

    private fun changed() {
        bar.visibility = if (sel.isEmpty()) View.GONE else View.VISIBLE
        send.text = "${sel.size}개 첨부 · ${Fmt.size(sel.values.sumOf { it.second.size })}"
        adapter.notifyDataSetChanged()
    }

    /** 부른 앱에 건넴. NAS 파일은 먼저 앱 캐시로 받아서 */
    private fun deliver(files: List<Pair<Loc, Item>>) {
        if (files.none { it.first.kind == "nas" }) { finishWith(files.map { File(it.first.root, it.second.path) }); return }
        var cancel = false
        val msg = ui.label("준비 중…", 14f).apply { setPadding(ui.dp(24), ui.dp(16), ui.dp(24), ui.dp(8)) }
        val dlg = AlertDialog.Builder(this).setTitle("NAS 에서 가져오는 중").setView(msg).setCancelable(false)
            .setNegativeButton("취소") { _, _ -> cancel = true }.show()
        work.execute {
            val r = try {
                Result.success(files.mapIndexed { n, (l, it) ->
                    if (l.kind != "nas") File(l.root, it.path) else {
                        val dir = File(cacheDir, "pick/${Api.newId()}").apply { mkdirs() }
                        val out = File(dir, it.name)
                        val e = api.stat(l.root, it.path) ?: throw java.io.IOException("NAS 에 파일이 없습니다: ${it.name}")
                        var at = 0L
                        api.download(l.root, e, out, { done, total ->
                            val now = System.currentTimeMillis()
                            if (now - at > 200) { at = now; main.post { msg.text = "${n + 1}/${files.size}  ${it.name}\n${Fmt.size(done)} / ${Fmt.size(total)}" } }
                        }, { cancel || stop })
                        out
                    }
                })
            } catch (e: Exception) { Result.failure(e) }
            main.post {
                if (stop) return@post
                try { dlg.dismiss() } catch (e: Exception) { }
                r.onSuccess { if (!cancel) finishWith(it) }.onFailure { if (!cancel) toast(it.message ?: "가져오지 못했습니다") }
            }
        }
    }

    private fun finishWith(files: List<File>) {
        val gone = files.firstOrNull { !it.isFile }
        if (gone != null) { toast("파일이 없습니다: ${gone.name}"); return }
        val uris = files.map { FilesProvider.uriFor(this, it) }
        val i = Intent().addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (intent.action == Intent.ACTION_OPEN_DOCUMENT) i.addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)   // 부른 앱이 권한을 계속 쥐려 할 때
        i.clipData = ClipData(files[0].name, files.map { FilesProvider.mimeOf(it.name) }.distinct().toTypedArray(), ClipData.Item(uris[0]))
            .apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        if (uris.size == 1) i.setDataAndType(uris[0], FilesProvider.mimeOf(files[0].name))
        setResult(RESULT_OK, i); finish()
    }

    /** 하루 지난 받은 파일 지움 (부른 앱이 다 읽었을 때) */
    private fun cleanCache() = work.execute {
        val cut = System.currentTimeMillis() - 86_400_000L
        File(cacheDir, "pick").listFiles()?.forEach { if (it.lastModified() < cut) it.deleteRecursively() }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    // ---------- 목록 ----------
    private fun thumb(iv: ImageView, l: Loc, it: Item, px: Int) {
        val k = key(l, it) + "\u0002" + px
        iv.tag = k
        val kind = FileIcon.kindOf(it.name)
        if (kind != "image" && kind != "video") return
        thumbs.get(k)?.let { b -> set(iv, b); return }
        thumbPool.execute {
            if (iv.tag != k || stop) return@execute
            val b = try {
                if (l.kind == "nas") api.thumb(l.root, it.path, px.coerceIn(160, 640))?.let { d -> BitmapFactory.decodeByteArray(d, 0, d.size) }
                else File(l.root, it.path).let { f -> if (kind == "image") ThumbnailUtils.createImageThumbnail(f, Size(px, px), null) else ThumbnailUtils.createVideoThumbnail(f, Size(px, px), null) }
            } catch (e: Exception) { null } ?: return@execute
            main.post { thumbs.put(k, b); if (iv.tag == k) set(iv, b) }
        }
    }
    private fun set(iv: ImageView, b: Bitmap) { iv.scaleType = ImageView.ScaleType.CENTER_CROP; iv.setImageBitmap(b) }

    private inner class Rows : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(i: Int) = rows[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun areAllItemsEnabled() = false
        override fun isEnabled(i: Int) = rows.getOrNull(i)?.head == null
        override fun getViewTypeCount() = 3
        override fun getItemViewType(i: Int) = when { rows[i].head != null -> 0; place == "photo" -> 2; else -> 1 }

        override fun getView(i: Int, old: View?, parent: ViewGroup): View {
            val r = rows[i]
            return when (getItemViewType(i)) {
                0 -> ((old as? TextView) ?: ui.label("", 13f, ui.accent, true).apply { setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(4)) }).apply { text = r.head }
                1 -> line(r, old as? LinearLayout)
                else -> tile(r, old as? FrameLayout, parent.width / 3)
            }
        }

        private fun mark(v: ImageView, on: Boolean) {
            v.visibility = if (multi) View.VISIBLE else View.GONE
            v.background = if (on) ui.round(ui.accent, 12) else ui.round(0x33000000, 12, ui.sub)
            v.setImageDrawable(if (on) Glyph("check", ui.onAccent) else null)
        }
        private fun markView() = ImageView(this@PickActivity).apply { val p = ui.dp(3); setPadding(p, p, p, p) }

        private fun line(r: Row, old: LinearLayout?): View {
            val it = r.item!!
            val v = old ?: ui.row(
                ImageView(this@PickActivity).apply { layoutParams = LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)); clipToOutline = true; background = ui.round(0, 6) },
                ui.col(ui.label("", 15f).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.MIDDLE }, ui.label("", 12f, ui.sub).apply { isSingleLine = true; ellipsize = TextUtils.TruncateAt.START })
                    .apply { layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(12); rightMargin = ui.dp(12) } },
                markView().apply { layoutParams = LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)) }
            ).apply { setPadding(ui.dp(16), ui.dp(7), ui.dp(16), ui.dp(7)); minimumHeight = ui.dp(54) }
            val icon = v.getChildAt(0) as ImageView; val texts = v.getChildAt(1) as LinearLayout; val m = v.getChildAt(2) as ImageView
            icon.scaleType = ImageView.ScaleType.FIT_CENTER; icon.tag = null
            icon.setImageDrawable(FileIcon(it.dir, it.name, if (r.loc == null) "nas" else ""))
            (texts.getChildAt(0) as TextView).text = it.name
            val folder = it.path.substringBeforeLast('/', "")
            val info = if (it.dir) (if (it.mtimeMs > 0) Fmt.shortTime(it.mtimeMs) else "")
                else listOf(Fmt.size(it.size), Fmt.shortTime(it.mtimeMs), if (loc == null || query.isNotEmpty()) folder else "").filter { s -> s.isNotEmpty() }.joinToString(" · ")
            (texts.getChildAt(1) as TextView).apply { text = info; visibility = if (info.isEmpty()) View.GONE else View.VISIBLE }
            val on = r.loc != null && sel.containsKey(key(r.loc, it))
            if (it.dir) m.visibility = View.GONE else mark(m, on)
            v.setBackgroundColor(if (on) ui.hover else 0)
            if (!it.dir && r.loc != null) thumb(icon, r.loc, it, ui.dp(40))
            return v
        }

        private fun tile(r: Row, old: FrameLayout?, w: Int): View {
            val it = r.item!!; val l = r.loc!!
            val v = old ?: FrameLayout(this@PickActivity).apply {
                addView(ImageView(context), FrameLayout.LayoutParams(-1, -1))
                addView(markView(), FrameLayout.LayoutParams(ui.dp(24), ui.dp(24), Gravity.TOP or Gravity.END).apply { topMargin = ui.dp(6); rightMargin = ui.dp(6) })
            }
            v.layoutParams = AbsListView.LayoutParams(-1, w)
            v.contentDescription = it.name
            val icon = v.getChildAt(0) as ImageView
            icon.scaleType = ImageView.ScaleType.CENTER_INSIDE; icon.setImageDrawable(FileIcon(false, it.name)); icon.setBackgroundColor(ui.panel2)
            val on = sel.containsKey(key(l, it))
            icon.alpha = if (on) 0.6f else 1f
            mark(v.getChildAt(1) as ImageView, on)
            thumb(icon, l, it, w)
            return v
        }
    }
}
