package kr.artchijun.myphoto

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.util.Size
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 사진 정리 화면: 카메라 폴더의 사진을 "찍은 곳"으로 내 폴더에 나눠 담기.
 *   위: 지금 할 일 하나 (살펴보기 / 제안 확인)
 *   가운데: 곳↔폴더 짝 확인 카드, 묶음마다 카드 — 어느 폴더로 · 왜(근거) · 지금 자리(휴대폰·서버) · 날짜마다 사진 한 줄
 *          (+N 을 누르면 그날 전체, ✕ 는 그 사진 빼기, 사진을 누르면 크게 보기) · [옮기기] [다른 폴더] [아니에요]
 *   아래: 설정 (곳 규칙 · 새로 찍는 사진 자동 살펴보기 · 견줄 폴더 · 옮긴 사진 되돌리기)
 */
class SortActivity : Activity() {
    override fun attachBaseContext(base: android.content.Context) { super.attachBaseContext(Ui.wrap(base)) }
    override fun dispatchTouchEvent(e: android.view.MotionEvent): Boolean { Sheet.track(e); return super.dispatchTouchEvent(e) }   // 팝업 카드를 누른 자리 근처에
    private lateinit var ui: Ui
    private lateinit var st: Sort.Settings
    private lateinit var body: LinearLayout
    private val bg = Executors.newSingleThreadExecutor()
    private val thumbs = Executors.newFixedThreadPool(3)
    private val STRIP = 10   // 사진 줄에 넣는 칸 수
    private val openStrips = HashSet<Long>()   // '모두 보기'로 펼친 사진 줄 (첫 사진 번호)
    @Volatile private var gen = 0   // 화면을 다시 그릴 때마다 +1 (예전 칸의 썸네일 읽기는 건너뜀)
    private var busy: String? = null          // 살펴보는 중·옮기는 중일 때 위에 보이는 글
    private var groups: List<Sort.Group> = emptyList()
    private var pairs: List<Sort.Place> = emptyList()           // 곳↔폴더 짝 후보
    private var srv: Map<Long, Pair<String, Boolean>> = emptyMap()   // 사진 → 서버 자리
    private val opened = HashSet<String>()     // 펼친 날 (묶음+날)
    private val fold = HashMap<String, Boolean>()   // 카드 접힘 (정하지 않았으면 카드가 많을 때 접음)
    private var camN = -1                     // 카메라 폴더 사진 수
    private var showSettings = false
    private var tab = 0                       // 0 옮길 사진 · 1 곳 짝 확인
    @Volatile private var quit = false
    @Volatile private var halt = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = Ui(this); st = Sort.Settings(this)
        window.statusBarColor = ui.panel; window.navigationBarColor = ui.panel
        val top = ui.row(ui.iconBtn(Glyph("back", ui.text), "뒤로") { @Suppress("DEPRECATION") onBackPressed() }, ui.label("사진 정리", 18f, ui.text, bold = true).apply { layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(4) } })
            .apply { setBackgroundColor(ui.panel); setPadding(ui.dp(4), ui.dp(4), ui.dp(8), ui.dp(4)) }
        body = ui.col().apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32)) }
        val root = ui.col(top, GripScroll(this).apply { addView(body); layoutParams = ui.lp(h = 0, weight = 1f); setBackgroundColor(ui.bg) })
        ui.insets(root)
        setContentView(root)
    }
    override fun onResume() { super.onResume(); reload() }
    override fun onDestroy() { super.onDestroy(); quit = true; bg.shutdownNow(); thumbs.shutdownNow() }
    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (scanAfterAsk && canRead()) { scanAfterAsk = false; scan() } else reload()
    }
    @Deprecated("") override fun onBackPressed() { if (showSettings) { showSettings = false; build() } else { @Suppress("DEPRECATION") super.onBackPressed() } }

    /** 제안 묶음·사진 수를 뒤에서 다시 읽고 화면을 새로 */
    private fun reload() {
        if (!canRead()) { build(); return }
        try { bg.execute {
            val stale = try { Sort.dropStale(this) } catch (e: Throwable) { false }
            if (stale) runOnUiThread { toast("나누는 기준이 바뀌어 예전 제안을 지웠습니다. 다시 살펴보세요") }
            val g = try { Sort.groups(this) } catch (e: Throwable) { emptyList() }
            val p = try { Sort.places(this, 0) } catch (e: Throwable) { emptyList() }
            val sv = try { Sort.serverOf(this, g.flatMap { x -> x.entries }) } catch (e: Throwable) { emptyMap() }
            val k = try { Sort.cameraCount(this) } catch (e: Throwable) { -1 }
            runOnUiThread { groups = g; pairs = p; srv = sv; camN = k; if (!isFinishing) build() }
        } } catch (e: Exception) {}
    }

    // ---------- 작은 도우미 ----------
    private fun head(s: String) = ui.label(s, 13f, ui.accent, bold = true).apply { layoutParams = ui.lp(top = 20) }
    private fun card(vararg kids: View) = ui.col(*kids).apply { background = ui.round(ui.panel2, 12); setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(6)); layoutParams = ui.lp(top = 10) }
    private fun item(title: String, desc: String, color: Int = ui.text, onClick: () -> Unit) =
        ui.col(ui.label(title, 15f, color), ui.label(desc, 12.5f, ui.sub)).apply { setPadding(0, ui.dp(10), 0, ui.dp(10)); background = ui.press(null); setOnClickListener { onClick() } }
    private fun small(t: String, primary: Boolean = false, onClick: () -> Unit) = ui.button(t, primary = primary, onClick = onClick).apply {
        textSize = 14f; minHeight = 0; minimumHeight = 0; setPadding(ui.dp(6), ui.dp(9), ui.dp(6), ui.dp(9)) }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    private fun time(t: Long) = SimpleDateFormat("M/d HH:mm", Locale.KOREA).format(Date(t))
    private fun n(k: Int) = "%,d".format(k)
    /** 장수: 동영상이 섞이면 "사진 12장 · 동영상 3개" */
    private fun cnt(l: List<Sort.Entry>): String {
        val v = l.count { it.video }
        return if (v == 0) "${n(l.size)}장" else if (v == l.size) "동영상 ${n(v)}개" else "사진 ${n(l.size - v)}장 · 동영상 ${n(v)}개"
    }
    /** 동영상 길이 0:42 · 1:02:03 */
    private fun clock(ms: Long): String { val t = ms / 1000; return if (t >= 3600) "%d:%02d:%02d".format(t / 3600, t / 60 % 60, t % 60) else "%d:%02d".format(t / 60, t % 60) }
    /** 동영상 재생 (휴대폰의 동영상 앱으로) */
    private fun play(e: Sort.Entry) {
        try { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(e.uri, "video/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
        catch (x: Exception) { toast("동영상을 열 앱이 없습니다") }
    }
    private fun span(a: Long, b: Long): String {
        val y = SimpleDateFormat("yyyy년 M월 d일", Locale.KOREA); val md = SimpleDateFormat("M월 d일", Locale.KOREA)
        return if (y.format(Date(a)) == y.format(Date(b))) y.format(Date(a)) else y.format(Date(a)) + " ~ " + md.format(Date(b))
    }
    /** 읽은 썸네일 기억 (다시 그려도 새로 읽지 않음) — 앱 메모리의 1/8 까지 */
    private val thumbCache = object : android.util.LruCache<Uri, android.graphics.Bitmap>((Runtime.getRuntime().maxMemory() / 8 / 1024).toInt()) {
        override fun sizeOf(k: Uri, v: android.graphics.Bitmap) = v.byteCount / 1024 }
    private fun thumb(iv: ImageView, uri: Uri) {
        iv.tag = uri
        thumbCache.get(uri)?.let { iv.setImageBitmap(it); return }
        val g = gen
        thumbs.execute {
            if (isFinishing || iv.tag != uri || g != gen) return@execute   // 화면을 다시 그려 없어진 칸은 건너뜀
            val b = try { contentResolver.loadThumbnail(uri, Size(240, 240), null) } catch (x: Exception) { null }
            if (b != null) { thumbCache.put(uri, b); runOnUiThread { if (!isFinishing && iv.tag == uri) iv.setImageBitmap(b) } } }
    }
    private fun uriOf(id: Long, vids: Set<Long>) = Sort.uriOf(id, id in vids)
    /** 보기 사진 한 줄 (4장까지) */
    private fun preview(ids: List<Long>): View {
        val gap = ui.dp(6)
        val size = (resources.displayMetrics.widthPixels - ui.dp(64) - gap * 3) / 4
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, gap, 0, 0) }
        val vids = Sort.videos(this, ids.take(4))
        ids.take(4).forEachIndexed { i, id ->
            r.addView(ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = ui.round(ui.line, 6); clipToOutline = true
                layoutParams = LinearLayout.LayoutParams(size, size).apply { if (i > 0) leftMargin = gap }; thumb(this, uriOf(id, vids)) })
        }
        return r
    }
    /** 폴더 여럿 고르기 (pre = 미리 고른 것) */
    private fun pickFolders(title: String, pre: List<String>, onOk: (List<String>) -> Unit) {
        val fs = (st.folders + pre).toSortedSet(compareBy { it.lowercase() }).toList()
        val on = BooleanArray(fs.size) { fs[it] in pre }
        Sheet.multi(this, ui, title, fs.map { Sheet.Opt(it.trimEnd('/').removePrefix("DCIM/")) }, on, "정하기") { o ->
            val sel = fs.filterIndexed { i, _ -> o[i] }; if (sel.isEmpty()) toast("폴더를 하나 넘게 고르세요") else onOk(sel) }
    }

    // ---------- 권한 ----------
    private fun canRead() = checkSelfPermission(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    /** 동영상 읽기 (안드로이드 13 이상은 사진과 따로 묻는 권한). 없으면 동영상은 정리에서 빠짐 */
    private fun canVideo() = Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
    private var askedVideo = false
    private fun canLocate() = checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED
    private fun askRead() {
        val want = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.ACCESS_MEDIA_LOCATION, Manifest.permission.POST_NOTIFICATIONS)
                   else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.ACCESS_MEDIA_LOCATION)
        requestPermissions(want, 8)
    }
    private fun askAllFiles() {
        if (Build.VERSION.SDK_INT < 30) { toast("안드로이드 11 이상에서만 됩니다"); return }
        AlertDialog.Builder(this).setTitle("'모든 파일 접근' 권한")
            .setMessage("카메라가 찍은 사진을 다른 폴더로 옮기려면 이 권한이 필요합니다.\n\n다음 화면에서 Myphoto 를 '허용'으로 바꿔 주세요.\n\nMyphoto 는 이 권한으로 카메라 폴더의 사진을 옮기는 일만 합니다. 사진을 지우지 않습니다.")
            .setPositiveButton("설정 열기") { _, _ ->
                try { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))) }
                catch (e: Exception) { try { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } catch (e2: Exception) { toast("설정 화면을 열지 못했습니다") } }
            }.setNegativeButton("그만", null).show()
    }

    /** 뒤에서 하는 일 (살펴보기·옮기기): 하는 동안 위에 글을 보이고, 끝나면 다시 읽음 */
    private fun work(what: String, job: () -> String?) {
        if (busy != null) { toast("하던 일이 끝난 뒤에 눌러 주세요"); return }
        busy = what; build()
        bg.execute {
            val msg = try { job() } catch (e: Throwable) { android.util.Log.e("Myphoto", "사진 정리", e); "하지 못했습니다: ${Sort.cause(e)}" }
            runOnUiThread { busy = null; if (!isFinishing) { if (msg != null) toast(msg); reload() } }
        }
    }
    private fun say(s: String) = runOnUiThread { busy = s; body.findViewWithTag<TextView>("state")?.text = s }

    private var scanAfterAsk = false
    private fun scan() {
        if (!canVideo() && !askedVideo) {   // 예전에 사진 권한만 준 경우: 한 번 묻고, 답한 뒤 이어서 살펴봄
            askedVideo = true; scanAfterAsk = true
            toast("동영상도 함께 정리하려면 '동영상' 권한을 허용해 주세요 (허용하지 않으면 사진만)"); askRead(); return
        }
        if (!canRead() || !canLocate()) { askRead(); return }
        halt = false
        work("사진의 찍은 곳을 읽는 중…") {
            Sort.run(this, { quit || halt }) { k, t -> say("사진의 찍은 곳을 읽는 중  ${n(k)} / ${n(t)}장\n(처음 한 번만 오래 걸립니다)") }.msg
        }
    }
    /** to = null 이면 사진마다 고른 곳으로 (곳 규칙 카드) */
    private fun moveGroup(g: Sort.Group, to: String? = if (g.kind == Learn.RULE) null else g.dst) {
        if (!Sort.allowed()) { askAllFiles(); return }
        val dsts = if (to != null) setOf(to) else g.entries.map { it.dst }.filter { it.isNotEmpty() }.toSet()
        if (dsts.isEmpty()) { toast("날짜마다 폴더를 먼저 고르세요"); return }
        work("옮기는 중…") {
            val (ok, bad) = Sort.acceptGroup(this, g, to)
            if (ok > 0) { val f = st.folders; if (!f.containsAll(dsts)) st.folders = f + dsts }   // 새로 만든 폴더도 앞으로 견줌
            BackupSchedule.soon(this, 5_000)
            dsts.joinToString(" · ") { Learn.leaf(it) } + " 폴더로 ${n(ok)}장 옮김" + if (bad > 0) " · 못 옮김 ${n(bad)}장 (설정 › 옮기지 못한 사진)" else ""
        }
    }

    // ---------- 화면 ----------
    private fun build() {
        gen++
        body.removeAllViews()
        if (showSettings) { settings(); return }
        val nSug = groups.sumOf { it.entries.size }
        // 맨 위: 탭 두 개
        fun tabBtn(t: String, i: Int) = ui.button(t, primary = tab == i) { if (tab != i) { tab = i; build() } }.apply { textSize = 14.5f }
        body.addView(ui.row(tabBtn("옮길 사진" + if (nSug > 0) " ${n(nSug)}장" else "", 0).apply { layoutParams = ui.lp(0, weight = 1f) },
            tabBtn("곳 짝 확인" + if (pairs.isNotEmpty()) " ${pairs.size}" else "", 1).apply { layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(8) } })
            .apply { setPadding(0, ui.dp(4), 0, ui.dp(4)) })
        if (tab == 1) { placesPage(); return }

        // 위: 지금 할 일 하나
        val (title, desc, btn) = when {
            !canRead() || !canLocate() -> Triple("사진과 찍은 곳을 읽을 권한이 필요합니다", "사진 안의 위치 정보(GPS)로 어느 폴더에 갈지 찾습니다. 사진은 휴대폰 밖으로 나가지 않습니다.", "권한 주기")
            busy != null -> Triple(busy!!, "화면을 열어 두세요. 멈춰도 읽은 데까지는 남습니다.", if (busy!!.startsWith("사진의 찍은 곳")) "멈추기" else "")
            nSug > 0 -> Triple("제안 ${groups.size}묶음 · ${n(nSug)}장", "묶음마다 근거를 보고 [옮기기]나 [아니에요]를 누르세요. 사진 줄은 옆으로 밀어 보고, ✕ 는 그 사진 빼기, 사진을 누르면 크게 보기 (▶ 는 동영상 — 크게 보기에서 재생).", "")
            st.lastRun > 0 -> Triple("제안할 것이 없습니다", st.lastMsg + "  (" + time(st.lastRun) + ")", "다시 살펴보기")
            else -> Triple(srcName() + "의 사진 " + (if (camN >= 0) "${n(camN)}장을" else "을") + " 내 폴더로",
                "찍은 곳(사진·동영상 안의 위치)으로 나눕니다.\n· 같은 때 같은 곳 사진이 이미 든 폴더가 있으면 그 폴더\n· 내가 정한 곳 규칙(예: 연구소 → 연구소 폴더)\n· 처음 가 본 곳이 이어지면 여행 폴더 하나\n· 위치 없는 동영상은 앞뒤 30분 안에 찍은 사진을 따라감\n· 위치가 없거나 애매한 사진은 그대로 둠\n살펴보기만 하고, 옮기는 것은 직접 누를 때만.", "살펴보기")
        }
        val kids = arrayListOf<View>(
            ui.label(title, 18f, if (busy != null) ui.accent else ui.text, bold = true).apply { tag = "state"; setPadding(0, ui.dp(10), 0, 0) },
            ui.label(desc, 13f, ui.sub).apply { setPadding(0, ui.dp(4), 0, ui.dp(12)) })
        if (btn.isNotEmpty()) kids += ui.button(btn) {
            when { !canRead() || !canLocate() -> askRead(); busy != null -> halt = true; else -> scan() }
        }.apply { textSize = 16f; layoutParams = ui.lp().apply { bottomMargin = ui.dp(10) } }
        body.addView(card(*kids.toTypedArray()))

        // 가운데: 묶음 카드 (많으면 접어 둠 — 제목을 누르면 펼침)
        if (groups.size > 2) body.addView(ui.row(
            ui.label("모두 펼치기", 13f, ui.accent).apply { setPadding(ui.dp(4), ui.dp(12), ui.dp(16), 0); setOnClickListener { groups.forEach { fold[it.key] = false }; build() } },
            ui.label("모두 접기", 13f, ui.accent).apply { setPadding(ui.dp(4), ui.dp(12), ui.dp(4), 0); setOnClickListener { groups.forEach { fold[it.key] = true }; build() } }))
        for (g in groups) body.addView(groupCard(g))
        if (nSug > 0 && busy == null) {
            body.addView(ui.label(st.lastMsg, 12.5f, ui.sub).apply { setPadding(ui.dp(4), ui.dp(12), ui.dp(4), 0) })
            body.addView(ui.row(
                ui.button("다시 살펴보기", primary = false) { scan() }.apply { layoutParams = ui.lp(0, weight = 1f) },
                ui.button("제안 모두 지우기", primary = false) {
                    AlertDialog.Builder(this).setTitle("제안을 모두 지울까요?").setMessage("사진은 그대로 있습니다. 옮긴 사진 기록(되돌리기)과 '아니에요' 한 기록은 남습니다.")
                        .setPositiveButton("지우기") { _, _ -> Sort.clearSuggest(this); reload() }.setNegativeButton("그만", null).show()
                }.apply { layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(8) } }).apply { layoutParams = ui.lp(top = 10) })
        }

        // 아래: 설정
        val nMoved = Sort.count(this, Sort.MOVED)
        body.addView(card(item("설정" + if (nMoved > 0) "  ·  옮긴 사진 ${n(nMoved)}장 되돌리기" else "",
            "나누는 기준 · 견줄 폴더 · 새로 찍는 사진 자동 살펴보기 " + (if (st.on) "켜짐" else "꺼짐") + "  ›") { showSettings = true; build() }).apply { layoutParams = ui.lp(top = 20) })
    }

    /** 곳 짝 확인 탭: 짝 후보 전부 + 정한 곳 규칙 */
    private fun placesPage() {
        if (busy != null) body.addView(card(ui.label(busy!!, 15f, ui.accent, bold = true).apply { tag = "state"; setPadding(0, ui.dp(10), 0, ui.dp(10)) }))
        body.addView(ui.label("내 폴더 사진을 보고 \"이 곳 사진은 주로 이 폴더에\" 있는 곳을 찾았습니다. 맞다고 하면 앞으로 그 곳(둘레 1.5km)에서 찍은 카메라 사진을 그 폴더로 제안합니다 (옮길 사진 탭).", 13f, ui.sub)
            .apply { setPadding(ui.dp(4), ui.dp(8), ui.dp(4), 0) })
        if (pairs.isEmpty()) body.addView(card(ui.label(if (st.lastRun > 0) "새 짝 후보가 없습니다" else "옮길 사진 탭에서 [살펴보기]를 누르면 짝 후보를 찾습니다", 14f, ui.text).apply { setPadding(0, ui.dp(12), 0, ui.dp(12)) }))
        else { body.addView(head("짝 후보 ${pairs.size}곳")); for (p in pairs) body.addView(pairCard(p)) }
        body.addView(head("정한 곳 규칙 — 이 곳에서 찍은 사진은 이 폴더로"))
        val rules = Sort.places(this, 1)
        body.addView(card(*(rules.map { r ->
            item("${r.name.ifEmpty { "이름 모를 곳" }} → " + r.folders.joinToString(" / ") { Learn.leaf(it) }, "둘레 1.5km — 누르면 폴더·이름 고치기, 지우기") {
                Sheet.menu(this, ui, r.name.ifEmpty { "이 곳" }, listOf(Sheet.Section(null, listOf(
                    Sheet.Item("폴더 고치기", "이 곳 사진을 넣을 폴더 고르기", "newfolder") { pickFolders("이 곳 사진을 넣을 폴더", r.folders) { sel -> Sort.setRule(this, r.id, sel); toast("고쳤습니다 — 살펴보기를 누르면 맞춰 제안합니다"); build() } },
                    Sheet.Item("이름 바꾸기", null, "edit") { renamePlace(r) },
                    Sheet.Item("규칙 지우기", "이 곳은 짝 후보로도 다시 묻지 않음", "trash", red = true) { Sort.dropRule(this, r.id); toast("지웠습니다 (이 곳은 짝 후보로도 다시 묻지 않음)"); build() }))))
            }
        } + item("＋ 규칙 더하기", "사진 하나를 고르면 그 사진을 찍은 곳(둘레 1.5km)에 폴더를 짝지어 둡니다", ui.accent) {
            @Suppress("DEPRECATION") try { startActivityForResult(Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI), 21) } catch (e: Exception) { toast("사진 고르기를 열지 못했습니다") }
        } + item("짝 다시 찾기", "'아니에요' 한 곳·지운 규칙도 다시 짝 후보로 봅니다 — 누르면 다시 살펴봄") {
            Sort.forgetPairs(this); scan()
        }).toTypedArray()))

    }

    /** 짝 후보 하나: 이 곳 사진이 주로 든 폴더들 · [맞아요] [다른 폴더] [아니에요] */
    private fun pairCard(p: Sort.Place): View = card(
        ui.label("「${p.name.ifEmpty { "이름 모를 곳" }}」에서 찍은 사진  ✎", 16f, ui.text, bold = true).apply { setPadding(0, ui.dp(10), 0, 0); setOnClickListener { renamePlace(p) } },
        ui.label("둘레 1.5km · ${n(p.total)}장 · ${p.days}일 · ${span(p.from, p.to)}", 12.5f, ui.sub).apply { setPadding(0, ui.dp(2), 0, 0) },
        ui.label("주로 든 폴더: " + p.folders.zip(p.counts).joinToString(" · ") { (f, k) -> "${Learn.leaf(f)} ${n(k)}장" }, 14f, ui.accent).apply { setPadding(0, ui.dp(6), 0, 0) },
        ui.label("맞다고 하면, 앞으로 이 곳에서 찍은 카메라 사진을 " + (if (p.folders.size > 1) "이 폴더들 가운데 하나로 날짜마다 골라" else "이 폴더로") + " 제안합니다.", 12.5f, ui.sub).apply { setPadding(0, ui.dp(4), 0, 0) },
        preview(p.sample),
        ui.row(small("맞아요", true) { Sort.setRule(this, p.id, p.folders); toast("곳 규칙을 만들었습니다 — 다시 살펴본 뒤 옮길 사진 탭에 제안이 생깁니다"); scan() }.apply { layoutParams = ui.lp(0, weight = 1f) },
            small("다른 폴더") { pickFolders("이 곳 사진을 넣을 폴더 (여럿 고를 수 있음)", p.folders) { sel -> Sort.setRule(this, p.id, sel); toast("곳 규칙을 만들었습니다 — 다시 살펴본 뒤 옮길 사진 탭에 제안이 생깁니다"); scan() } }
                .apply { layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(6) } },
            small("아니에요") { Sort.dropRule(this, p.id); reload() }.apply { layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(6) } })
            .apply { setPadding(0, ui.dp(10), 0, ui.dp(10)) })

    /** 곳 이름 바꾸기 (예: 동대문구 전농동 → 서울시립대) */
    private fun renamePlace(p: Sort.Place) {
        val e = ui.input("곳 이름", p.name)
        AlertDialog.Builder(this).setTitle("곳 이름").setMessage("카드와 곳 규칙에 보이는 이름입니다 (폴더 이름은 바뀌지 않음)")
            .setView(ui.col(e).apply { setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0) })
            .setPositiveButton("바꾸기") { _, _ -> val f = Learn.clean(e.text.toString()); if (f.isEmpty()) toast("이름을 적어 주세요") else { Sort.renamePlace(this, p.id, f); reload() } }
            .setNegativeButton("그만", null).show()
    }
    /** 정리할 폴더 이름 (기본이면 '카메라 폴더') */
    private fun srcName() = st.sources.let { if (it == setOf(Learn.WATCH)) "카메라 폴더(DCIM/Camera)" else it.joinToString(" · ") { s -> s.trimEnd('/') } }
    private fun where(e: Sort.Entry) = e.dst.trimEnd('/').ifEmpty { "(아직 안 고름)" }
    private fun server(e: Sort.Entry) = srv[e.id]?.let { (p, ok) -> "서버   " + p.trimEnd('/').ifEmpty { "?" } + if (ok) " (백업됨)" else " (백업 안 됨)" } ?: "서버   (백업 안 됨)"

    /** 묶음 하나: 어느 폴더로 · 언제 · 왜 · 지금 자리 · 날짜마다 사진 · 단추 */
    private fun groupCard(g: Sort.Group): View {
        val c = g.entries.size
        val name = when (g.kind) {
            Learn.TRIP -> "새 폴더 「${g.title}」(으)로"
            Learn.RULE -> "「${g.title}」"
            else -> "「${g.title}」 폴더로"
        }
        val folded = fold[g.key] ?: (groups.size > 2)          // 카드가 많으면 처음엔 접어 둠
        val kids = arrayListOf<View>(
            ui.row(ui.label((if (folded) "▸ " else "▾ ") + "$name   ${cnt(g.entries)}", 16f, ui.text, bold = true).apply { layoutParams = ui.lp(0, weight = 1f) })
                .apply { setPadding(0, ui.dp(10), 0, 0); background = ui.press(null); setOnClickListener { fold[g.key] = !folded; build() } },
            ui.label(span(g.from, g.to), 12.5f, ui.sub).apply { setPadding(0, ui.dp(2), 0, 0) })
        // 옮길 곳 한 줄: 폴더가 하나면 그 폴더, 날마다 고르는 카드면 고른 날·안 고른 날 수
        val ds = byDay(g.entries).let { if (g.kind == Learn.RULE) it.reversed() else it }   // 곳 카드는 오래 걸치므로 새 날부터
        val choose = g.kind == Learn.RULE && g.cands.size > 1
        val to = if (choose) {
            val none = ds.count { it.second.first().dst.isEmpty() }
            "날마다 고른 폴더로 — 고른 날 ${n(ds.size - none)}일" + if (none > 0) " · 안 고른 날 ${n(none)}일 (그대로 둠)" else ""
        } else Learn.leaf(g.dst) + " 폴더로"
        kids += ui.label(g.entries.map { it.src }.toSet().singleOrNull().let { if (it == null || it == Learn.WATCH) "카메라 폴더" else it.trimEnd('/') } + " → $to", 13f, ui.accent).apply { setPadding(0, ui.dp(6), 0, 0) }
        if (folded) {
            kids += strip(g.entries) { idx -> viewer(g, g.entries, idx) }.apply { setPadding(0, ui.dp(6), 0, 0) }
        } else {
            kids += ui.label("근거: " + (if (choose) "곳 규칙: 이 곳(1.5km 안) 사진은 ${g.cands.size}개 폴더 가운데 하나로 — 날짜마다 고름" else g.why), 13f, if (g.sure) ui.accent else ui.text)
                .apply { setPadding(0, ui.dp(6), 0, 0) }
            if (choose && ds.size > 1) {
                // 모두 한 폴더로: 누르면 이 카드의 모든 날을 그 폴더로 (날마다 다시 바꿀 수 있음)
                val all = g.entries.map { it.dst }.toSet().singleOrNull().orEmpty()
                kids += ui.label("모든 날을 한 폴더로 (아래에서 날마다 바꿀 수 있음)", 12.5f, ui.sub).apply { setPadding(0, ui.dp(10), 0, 0) }
                kids += chipRows(g, all, g.entries.map { it.id })
            }
            val more = g.key + "#days"
            val shown = if (ds.size > 10 && more !in opened) ds.take(10) else ds
            for ((label, l) in shown) kids += daySection(g, label, l)
            if (ds.size > 10) kids += ui.label(if (more in opened) "날 접기 ▲" else "날 ${n(ds.size - 10)}일 더 보기 ▼", 13f, ui.accent).apply {
                setPadding(0, ui.dp(10), 0, 0); setOnClickListener { if (!opened.remove(more)) opened += more; build() } }
        }
        val picked = g.entries.count { it.dst.isNotEmpty() }
        kids += when (g.kind) {
            Learn.RULE -> ui.row(small(if (picked == 0) "폴더를 고르세요" else if (picked == c) "고른 대로 옮기기" else "고른 ${n(picked)}장 옮기기", true) { moveGroup(g) }.apply { layoutParams = ui.lp(0, weight = 2f) },
                small("아니에요") { Sort.dismiss(this, g.entries.map { it.id }); reload() }.apply { layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(6) } })
            else -> ui.row(small(if (g.isNew) "만들고 옮기기" else "옮기기", true) { moveGroup(g) }.apply { layoutParams = ui.lp(0, weight = 1f) },
                small(if (g.isNew) "이름·폴더" else "다른 폴더") { other(g) }.apply { layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(6) } },
                small("아니에요") { Sort.dismiss(this, g.entries.map { it.id }); reload() }.apply { layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(6) } })
        }.apply { setPadding(0, ui.dp(12), 0, ui.dp(10)) }
        return card(*kids.toTypedArray())
    }

    private val dayFmt = SimpleDateFormat("M월 d일 (E)", Locale.KOREA)
    private val dayKey = SimpleDateFormat("yyyyMMdd", Locale.KOREA)
    /** 묶음 안의 사진을 찍은 날로 나눔 (날짜순) */
    private fun byDay(l: List<Sort.Entry>): List<Pair<String, List<Sort.Entry>>> =
        l.groupBy { if (it.taken > 0) dayKey.format(Date(it.taken)) else "" }.entries.sortedBy { it.key }.map { (k, v) -> (if (k.isEmpty()) "날짜 모름" else dayFmt.format(Date(v.first().taken))) to v }

    /**
     * 하루치를 상자 하나로: 왼쪽 띠(고른 날 파랑 · 안 고른 날 회색), 머리줄(날짜 · 장수 · 도시, 옮길 곳 표시, [빼기]),
     * 사진 한 줄(4장 — 넘으면 넷째 칸에 +N, 누르면 그날 전체), 곳 규칙이면 폴더 단추(많으면 옆으로 밀기).
     * 사진의 ✕ 는 그 사진만 빼기, 사진을 누르면 크게 보기.
     */
    private fun daySection(g: Sort.Group, label: String, l: List<Sort.Entry>): View {
        val key = g.key + label
        val open = key in opened
        val col = ui.col().apply { setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(10)) }
        val tag = if (g.kind == Learn.TRIP) l.firstOrNull { it.tag.isNotEmpty() }?.tag.orEmpty() else ""
        val choose = g.kind == Learn.RULE && g.cands.size > 1
        val cur = l.first().dst
        val picked = !choose || cur.isNotEmpty()
        val head = ui.row(ui.label("$label · ${cnt(l)}" + (if (tag.isNotEmpty()) " · $tag" else ""), 14f, ui.text, bold = true).apply {
            setOnClickListener { if (!opened.remove(key)) opened += key; build() } })
        if (choose) {
            head.addView(TextView(this).apply {
                text = if (picked) "→ " + Learn.leaf(cur) else "아직 안 고름"; textSize = 12.5f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(if (picked) 0xFF111111.toInt() else ui.sub); if (picked) paint.isFakeBoldText = true
                background = ui.round(if (picked) ui.accent else ui.line, 10); setPadding(ui.dp(8), ui.dp(2), ui.dp(8), ui.dp(2))
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { leftMargin = ui.dp(6) }
            })
            val note = l.first().tag
            if (picked && note.isNotEmpty() && note != "규칙" && note != "고르세요") head.addView(ui.label("미리 고름", 11f, ui.sub).apply { setPadding(ui.dp(6), 0, 0, 0) })
        }
        head.addView(View(this).apply { layoutParams = ui.lp(0, weight = 1f) })
        head.addView(small("빼기") { Sort.dismiss(this, l.map { it.id }); toast("$label ${cnt(l)}을 뺐습니다 (카메라 폴더에 그대로)"); reload() }
            .apply { layoutParams = LinearLayout.LayoutParams(ui.dp(60), -2) })
        col.addView(head)
        col.addView(strip(l) { idx -> viewer(g, l, idx) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(6) })
        if (g.kind == Learn.RULE) col.addView(chipRows(g, cur, l.map { it.id }).apply { setPadding(0, ui.dp(4), 0, 0) })
        // 상자: 왼쪽 띠 + 내용
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; background = ui.round(ui.bg, 10); clipToOutline = true
            addView(View(this@SortActivity).apply { setBackgroundColor(if (picked) ui.accent else ui.line) }, LinearLayout.LayoutParams(ui.dp(4), -1))
            addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            layoutParams = ui.lp(top = 10)
        }
    }

    /** 사진 한 줄: 옆으로 밀어 모두 봄 (다섯째가 조금 보여 더 있음을 알림). ✕ = 그 사진 빼기, 누르면 크게 보기 */
    private fun strip(l: List<Sort.Entry>, onTap: (Int) -> Unit): View {
        val gap = ui.dp(5)
        val size = ((resources.displayMetrics.widthPixels - ui.dp(64 + 24)) / 4.35).toInt()
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        // 앞 10장만 칸으로 (많은 묶음도 빠르게) — 끝의 '+N장 모두 보기'를 누르면 그 자리에서 나머지 칸도 붙임 (다시 그려도 펼친 채로)
        val key = l.firstOrNull()?.id ?: 0L
        fun cellOf(i: Int, e: Sort.Entry): View {
            val cell = FrameLayout(this).apply { layoutParams = LinearLayout.LayoutParams(size, size).apply { if (i > 0) leftMargin = gap } }
            cell.addView(ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = ui.round(ui.line, 6); clipToOutline = true; contentDescription = e.name; thumb(this, e.uri)
                setOnClickListener { onTap(i) } }, FrameLayout.LayoutParams(-1, -1))
            if (e.video) cell.addView(TextView(this).apply {   // 동영상: ▶ 길이
                text = "▶ " + if (e.dur > 0) clock(e.dur) else ""; textSize = 11f; setTextColor(android.graphics.Color.WHITE)
                background = ui.round(0xAA000000.toInt(), 8); setPadding(ui.dp(5), ui.dp(1), ui.dp(5), ui.dp(1))
            }, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.BOTTOM or android.view.Gravity.START).apply { leftMargin = ui.dp(4); bottomMargin = ui.dp(4) })
            cell.addView(TextView(this).apply {
                text = "✕"; textSize = 12f; setTextColor(android.graphics.Color.WHITE); gravity = android.view.Gravity.CENTER
                background = ui.round(0xAA000000.toInt(), 12); contentDescription = if (e.video) "이 동영상 빼기" else "이 사진 빼기"
                setOnClickListener { Sort.dismiss(this@SortActivity, listOf(e.id)); toast("${e.name} 뺌 (그대로 둠)"); reload() }
            }, FrameLayout.LayoutParams(ui.dp(24), ui.dp(24), android.view.Gravity.TOP or android.view.Gravity.END).apply { topMargin = ui.dp(3); rightMargin = ui.dp(3) })
            return cell
        }
        val shown = if (key in openStrips) l.size else minOf(STRIP, l.size)
        for (i in 0 until shown) r.addView(cellOf(i, l[i]))
        if (shown < l.size) r.addView(TextView(this).apply {
            text = "+${n(l.size - shown)}\n모두 보기"; textSize = 13f; setTextColor(ui.text); gravity = android.view.Gravity.CENTER
            background = ui.press(ui.round(ui.panel2, 6, ui.line), 6)
            setOnClickListener { v ->   // 이 칸을 빼고 나머지 사진 칸을 붙임 (썸네일은 보이는 대로 차례로 읽음)
                openStrips += key; r.removeView(v)
                for (i in shown until l.size) r.addView(cellOf(i, l[i]))
            }
        }, LinearLayout.LayoutParams(size, size).apply { leftMargin = gap })
        return android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(r) }
    }

    /** 폴더 단추들 + [＋]: 누르면 그 사진들(ids)을 그 폴더로 고름, 다시 누르면 풂. 4개가 넘으면 한 줄로 두고 옆으로 밀어 봄 */
    private fun chipRows(g: Sort.Group, cur: String, ids: List<Long>): View {
        val items = g.cands.map { it as String? } + null
        val wide = items.size > 4
        val row = ui.row().apply { setPadding(0, ui.dp(4), 0, 0) }
        items.forEachIndexed { i, f ->
            val b = if (f == null) small("＋") { addFolder(g, ids) }
                    else small((if (f == cur) "✓ " else "") + Learn.leaf(f), f == cur) { Sort.pickDay(this, ids, if (f == cur) "" else f); reload() }
                        .apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
            if (wide) { b.minWidth = ui.dp(if (f == null) 52 else 84); b.setPadding(ui.dp(12), ui.dp(9), ui.dp(12), ui.dp(9)) }
            row.addView(b.apply { layoutParams = (if (wide) LinearLayout.LayoutParams(-2, -2) else ui.lp(0, weight = 1f)).apply { if (i > 0) leftMargin = ui.dp(6) } })
        }
        if (!wide) for (k in items.size until 4) row.addView(View(this).apply { layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(6) } })
        return if (!wide) row else android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(row) }
    }

    /** [＋]: 있는 폴더를 고르거나 새 폴더를 만들어 이 사진들을 그리로. '이 곳 규칙에도 넣기'면 다음에도 단추로 */
    private fun addFolder(g: Sort.Group, ids: List<Long>) {
        val fs = st.folders.filter { it !in g.cands }.sortedBy { it.lowercase() }
        val keep = android.widget.CheckBox(this).apply { text = "이 곳 규칙에도 넣기 (다음에도 단추로)"; isChecked = true; setTextColor(ui.text) }
        fun apply(f: String) {
            if (keep.isChecked && g.rule > 0) Sort.addRuleFolder(this, g.rule, f)
            Sort.pickDay(this, ids, f); reload()
        }
        Sheet.choose(this, ui, "어느 폴더로? (${n(ids.size)}장)", listOf(Sheet.Opt("＋ 새 폴더 만들기", sub = "DCIM 아래에")) + fs.map { Sheet.Opt(it.trimEnd('/').removePrefix("DCIM/")) },
            top = ui.col(keep).apply { setPadding(ui.dp(16), 0, ui.dp(20), ui.dp(4)) }) { k ->
                if (k > 0) { apply(fs[k - 1]); return@choose }
                val e = ui.input("폴더 이름", SimpleDateFormat("yyyyMMdd", Locale.KOREA).format(Date(g.entries.firstOrNull { it.id in ids }?.taken ?: g.from)) + " ")
                AlertDialog.Builder(this).setTitle("새 폴더").setMessage("DCIM 아래에 만듭니다 (옮길 때 생김)")
                    .setView(ui.col(e).apply { setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0) })
                    .setPositiveButton("정하기") { _, _ -> val f = Learn.clean(e.text.toString()); if (f.isEmpty()) toast("폴더 이름을 적어 주세요") else apply("DCIM/$f/") }
                    .setNegativeButton("그만", null).show()
            }
    }

    /** 크게 보기: 두 손가락·두 번 눌러 키움, 옆으로 밀면 그날 앞·뒤 사진, 위에 지금 자리 */
    private fun viewer(g: Sort.Group, day: List<Sort.Entry>, start: Int) {
        val list = day.toMutableList()
        var i = start
        var changed = false
        val d = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val zv = PeekView(this).apply { setBackgroundColor(android.graphics.Color.BLACK) }
        val playBtn = TextView(this).apply {   // 동영상: 가운데 ▶ (누르면 동영상 앱으로 재생)
            text = "▶"; textSize = 30f; setTextColor(android.graphics.Color.WHITE); gravity = android.view.Gravity.CENTER
            background = ui.round(0x99000000.toInt(), 40); contentDescription = "동영상 재생"; visibility = View.GONE
        }
        val info = TextView(this).apply { setTextColor(android.graphics.Color.WHITE); textSize = 13f; setBackgroundColor(0x99000000.toInt()); setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12)); setLineSpacing(0f, 1.15f) }
        fun show() {
            val e = list[i]
            zv.setImageDrawable(null); zv.tag = e.uri
            playBtn.visibility = if (e.video) View.VISIBLE else View.GONE
            playBtn.setOnClickListener { play(e) }
            info.text = "${e.name}" + (if (e.video) "   동영상 ${clock(e.dur)}" else "") + "   (${i + 1}/${list.size})\n휴대폰 ${e.src.trimEnd('/')} → ${where(e)}\n${server(e)}"
            thumbs.execute {
                val b = try { contentResolver.loadThumbnail(e.uri, Size(2048, 2048), null) } catch (x: Exception) { null }
                if (b != null) runOnUiThread { if (zv.tag == e.uri) zv.setImageBitmap(b) }
            }
        }
        val bar = ui.row(
            ui.button("빼기", primary = false) {
                val e = list.removeAt(i); Sort.dismiss(this, listOf(e.id)); changed = true; toast("${e.name} 뺌 (카메라 폴더에 그대로)")
                if (list.isEmpty()) d.dismiss() else { i = i.coerceAtMost(list.size - 1); show() }
            }.apply { layoutParams = ui.lp(0, weight = 1f) },
            ui.button("닫기") { d.dismiss() }.apply { layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(8) } })
            .apply { setBackgroundColor(0x99000000.toInt()); setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(16)) }
        zv.onSwipe = { k -> val j = i + k; if (j in list.indices) { i = j; show() } }
        zv.onTap = { val v = if (info.visibility == View.VISIBLE) View.GONE else View.VISIBLE; info.visibility = v; bar.visibility = v }
        d.setContentView(FrameLayout(this).apply {
            addView(zv, FrameLayout.LayoutParams(-1, -1))
            addView(playBtn, FrameLayout.LayoutParams(ui.dp(80), ui.dp(80), android.view.Gravity.CENTER))
            addView(info, FrameLayout.LayoutParams(-1, -2, android.view.Gravity.TOP))
            addView(bar, FrameLayout.LayoutParams(-1, -2, android.view.Gravity.BOTTOM))
            // 위 상태 표시줄·아래 막대(내비게이션)에 글과 단추가 가리지 않게 그만큼 비킴
            setOnApplyWindowInsetsListener { _, ins ->
                val t: Int; val bt: Int
                if (Build.VERSION.SDK_INT >= 30) { val s = ins.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout()); t = s.top; bt = s.bottom }
                else @Suppress("DEPRECATION") { t = ins.systemWindowInsetTop; bt = ins.systemWindowInsetBottom }
                info.setPadding(ui.dp(14), ui.dp(12) + t, ui.dp(14), ui.dp(12))
                bar.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(12) + bt)
                ins
            }
        })
        if (Build.VERSION.SDK_INT >= 30) d.window?.setDecorFitsSystemWindows(false)
        d.setOnDismissListener { if (changed) reload() }
        d.show()
        show()
    }

    /** 이름·폴더 바꾸기(새 폴더) 또는 다른 폴더 고르기 */
    private fun other(g: Sort.Group) {
        val fs = st.folders.sortedBy { it.lowercase() }
        fun rename() {
            val e = ui.input("폴더 이름", g.title)
            AlertDialog.Builder(this).setTitle("새 폴더 이름").setMessage("DCIM 아래에 만듭니다 (갤러리에 앨범으로 보임)")
                .setView(ui.col(e).apply { setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0) })
                .setPositiveButton("바꾸기") { _, _ -> val f = Learn.clean(e.text.toString()); if (f.isEmpty()) toast("폴더 이름을 적어 주세요") else { Sort.renameGroup(this, g, f); reload() } }
                .setNegativeButton("그만", null).show()
        }
        val names = fs.map { it.trimEnd('/').removePrefix("DCIM/") }
        val items = if (g.isNew) listOf(Sheet.Opt("✎ 새 폴더 이름 바꾸기")) + names.map { Sheet.Opt(it) } else names.map { Sheet.Opt(it) } + Sheet.Opt("＋ 새 폴더 만들기", sub = "DCIM 아래에")
        Sheet.choose(this, ui, "어느 폴더로 옮길까요? (${n(g.entries.size)}장)", items) { k ->
                if (g.isNew) { if (k == 0) rename() else moveGroup(g, fs[k - 1]); return@choose }
                if (k < fs.size) moveGroup(g, fs[k]) else {
                    val e = ui.input("폴더 이름", SimpleDateFormat("yyyyMMdd", Locale.KOREA).format(Date(g.from)) + " ")
                    AlertDialog.Builder(this).setTitle("새 폴더").setView(ui.col(e).apply { setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0) })
                        .setPositiveButton("만들고 옮기기") { _, _ -> val f = Learn.clean(e.text.toString()); if (f.isEmpty()) toast("폴더 이름을 적어 주세요") else moveGroup(g, "DCIM/$f/") }
                        .setNegativeButton("그만", null).show()
                }
            }
    }

    // ---------- 곳 규칙 더하기 (사진 고르기) ----------
    @Deprecated("")
    override fun onActivityResult(code: Int, res: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(code, res, data)
        val uri = data?.data ?: return
        if (code != 21 || res != RESULT_OK) return
        bg.execute {
            val loc = try { Sort.locOf(this, uri) } catch (e: Exception) { null }
            runOnUiThread {
                if (loc == null) { toast("이 사진에는 찍은 곳(GPS)이 없습니다"); return@runOnUiThread }
                pickFolders("이 곳(둘레 1.5km) 사진을 넣을 폴더", emptyList()) { sel ->
                    bg.execute {
                        val id = try { android.content.ContentUris.parseId(uri) } catch (e: Exception) { 0L }
                        val name = Sort.addRule(this, loc.first, loc.second, sel, id)
                        runOnUiThread { toast("「$name」 곳 규칙을 만들었습니다 — 살펴보기를 누르면 맞춰 제안합니다"); build() }
                    }
                }
            }
        }
    }

    // ---------- 설정 ----------
    private fun settings() {
        body.addView(card(item("‹  정리 화면으로", "", ui.accent) { showSettings = false; build() }))
        body.addView(head("나누는 기준 — 찍은 곳"))
        body.addView(card(ui.label(
            "① 같은 때(7일 안) 같은 곳(1km 안)에서 찍은 사진이 이미 든 폴더 → 그 폴더 (가장 믿을 만함)\n" +
            "   집·학교처럼 자주 가는 곳은 그날 같은 곳 사진을 넣어 둔 폴더가 있을 때만\n" +
            "② 곳 규칙(곳 짝 확인 탭): 그 곳 둘레 1.5km 사진 → 그 폴더. 곳마다 카드 하나, 폴더가 여럿이면 한 번에 고르거나 날짜마다 고름 (±7일 안 같은 곳 사진이 든 폴더를 미리 골라 둠)\n" +
            "③ 처음 가 본 곳(앞서 30km 안에서 찍은 사진 없음) 사진이 20장 넘게 이어지면(하루라도) 여행 → 새 폴더 '날짜 나라 여행' 하나\n" +
            "· 위치가 없거나, 두 폴더가 비슷하게 맞으면 → 그대로 둠", 13f, ui.text).apply { setPadding(0, ui.dp(10), 0, ui.dp(10)) }))

        body.addView(card(item("곳 규칙 ${n(Sort.places(this, 1).size)}곳  ›", "곳 규칙 보기·고치기·더하기는 위쪽 '곳 짝 확인' 탭에 있습니다", ui.accent) { showSettings = false; tab = 1; build() }))

        body.addView(head("자동"))
        body.addView(card(
            item("새로 찍는 사진 자동 살펴보기: " + if (st.on) "켜짐" else "꺼짐",
                if (st.on) "사진을 찍으면 1~2분 안에 살펴 제안을 만들고 알림으로 알려 줍니다 — 누르면 끔"
                else "켜 두면 사진 정리를 누르지 않아도 새로 찍은 사진에 제안이 생깁니다 — 누르면 켬", if (st.on) ui.accent else ui.text) {
                if (!st.on) st.since = System.currentTimeMillis()
                st.on = !st.on; SortSchedule.schedule(this); build()
            },
            item("같은 때 같은 곳 근거가 있는 새 사진: " + if (st.auto) "묻지 않고 옮김" else "제안만 (기본)",
                "자동 살펴보기가 켜져 있을 때만. 제안이 잘 맞는 것을 본 뒤에 바꾸기를 권합니다 — 누르면 바꿈") {
                if (!st.auto && !Sort.allowed()) { askAllFiles(); return@item }
                st.auto = !st.auto; build()
            },
            item("'모든 파일 접근' 권한: " + if (Sort.allowed()) "허용됨" else "아직 없음",
                "사진을 옮길 때 필요합니다 (제안을 보기만 할 때는 없어도 됨) — 누르면 설정 화면", if (Sort.allowed()) ui.text else ui.sub) { askAllFiles() },
            Backup.Settings(this).let { bk -> item("서버에서도 따라 옮기기: " + if (bk.followMoves) "켜짐 (기본)" else "꺼짐",
                "휴대폰에서 사진을 다른 폴더로 옮기면, 이미 백업된 서버의 사진도 같은 폴더로 옮깁니다 (다시 올리지 않음). 다음 백업 때 맞춥니다 — 누르면 바꿈") { bk.followMoves = !bk.followMoves; build() } },
        ))

        body.addView(head("정리할 폴더 — 여기 바로 있는 사진만 옮깁니다"))
        val srcs = st.sources
        body.addView(card(*(srcs.sorted().map { f ->
            item("✓  " + f.trimEnd('/') + if (f == Learn.WATCH) "  (기본)" else "", if (srcs.size > 1) "누르면 정리할 폴더에서 뺌" else "하나는 남겨야 합니다", ui.text) {
                if (srcs.size > 1) { st.sources = srcs - f; build() } else toast("정리할 폴더는 하나는 있어야 합니다")
            }
        } + item("＋ 폴더 더하기", "예: Pictures/Screenshots, Download — 다른 폴더의 사진도 찍은 곳으로 나눌 때", ui.accent) {
            bg.execute {
                val all = try { Sort.allFolders(this) } catch (e: Exception) { emptyList() }.filter { it.first !in srcs }
                runOnUiThread {
                    if (all.isEmpty()) { toast("더할 폴더가 없습니다"); return@runOnUiThread }
                    Sheet.choose(this, ui, "정리할 폴더 더하기", all.map { Sheet.Opt(it.first.trimEnd('/'), "${n(it.second)}장") }) { k -> st.sources = srcs + all[k].first; build() }
                }
            }
        }).toTypedArray()))

        body.addView(head("견줄 폴더 — 전부 견줍니다. 빼고 싶은 폴더만 누르세요"))
        if (!canRead()) body.addView(card(item("사진 읽기 권한이 필요합니다", "누르면 권한을 묻습니다", ui.red) { askRead() }))
        else {
            val folders = st.folders
            val all = Sort.phoneFolders(this)
            body.addView(card(*all.map { (rel, k) ->
                val picked = rel in folders
                item((if (picked) "✓  " else "     ") + rel.trimEnd('/').removePrefix("DCIM/"), "사진·동영상 ${n(k)}개" + if (picked) "" else " · 뺌 (이 폴더로는 제안하지 않음)", if (picked) ui.text else ui.sub) {
                    st.folders = if (picked) folders - rel else folders + rel; build()
                }
            }.toTypedArray()))
        }
        val nNo = Sort.count(this, Sort.NO)
        if (nNo > 0) body.addView(card(item("'아니에요' 한 사진 ${n(nNo)}장 다시 제안 받기", "다음에 살펴볼 때 다시 넣어 셉니다") { Sort.forgetNo(this); toast("다음 살펴보기 때 다시 셉니다"); build() }))

        val moved = Sort.recent(this, 50, Sort.MOVED)
        if (moved.isNotEmpty()) {
            body.addView(head("최근에 옮긴 사진 (모두 ${n(Sort.count(this, Sort.MOVED))}장) — 누르면 되돌리기"))
            body.addView(card(*moved.map { e ->
                item(e.name, "→ " + e.dst.trimEnd('/') + "  ·  " + time(e.at)) {
                    AlertDialog.Builder(this).setTitle("되돌릴까요?").setMessage("${e.name}\n${e.dst.trimEnd('/')} → ${e.src.trimEnd('/')}\n\n되돌린 사진은 다시 제안하지 않습니다.")
                        .setPositiveButton("되돌리기") { _, _ -> work("되돌리는 중…") { Sort.undo(this, e) ?: "되돌렸습니다" } }
                        .setNegativeButton("그만", null).show()
                }
            }.toTypedArray()))
        }
        val failed = Sort.recent(this, 10, Sort.FAILED)
        if (failed.isNotEmpty()) {
            body.addView(head("옮기지 못한 사진"))
            body.addView(card(*failed.map { e -> item(e.name, "→ " + e.dst.trimEnd('/') + " — " + e.err, ui.red) {} }.toTypedArray()))
        }
    }
}
