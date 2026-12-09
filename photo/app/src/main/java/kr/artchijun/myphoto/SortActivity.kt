package kr.artchijun.myphoto

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
 *   가운데: 묶음마다 카드 — 어느 폴더로 · 왜(근거) · 사진 · [옮기기] [다른 폴더] [아니에요]. 사진을 누르면 묶음 전체를 보고 뺄 사진을 고름
 *   아래: 설정 (새로 찍는 사진 자동 살펴보기 · 견줄 폴더 · 옮긴 사진 되돌리기)
 */
class SortActivity : Activity() {
    override fun attachBaseContext(base: android.content.Context) { super.attachBaseContext(Ui.wrap(base)) }
    private lateinit var ui: Ui
    private lateinit var st: Sort.Settings
    private lateinit var body: LinearLayout
    private val bg = Executors.newSingleThreadExecutor()
    private val thumbs = Executors.newFixedThreadPool(3)
    private var busy: String? = null          // 살펴보는 중·옮기는 중일 때 위에 보이는 글
    private var groups: List<Sort.Group> = emptyList()
    private var camN = -1                     // 카메라 폴더 사진 수
    private var showSettings = false
    @Volatile private var quit = false
    @Volatile private var halt = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = Ui(this); st = Sort.Settings(this)
        window.statusBarColor = ui.panel; window.navigationBarColor = ui.panel
        val top = ui.row(ui.iconBtn(Glyph("back", ui.text), "뒤로") { @Suppress("DEPRECATION") onBackPressed() }, ui.label("사진 정리", 18f, ui.text, bold = true).apply { layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(4) } })
            .apply { setBackgroundColor(ui.panel); setPadding(ui.dp(4), ui.dp(4), ui.dp(8), ui.dp(4)) }
        body = ui.col().apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32)) }
        val root = ui.col(top, ScrollView(this).apply { addView(body); layoutParams = ui.lp(h = 0, weight = 1f); setBackgroundColor(ui.bg) })
        ui.insets(root)
        setContentView(root)
    }
    override fun onResume() { super.onResume(); reload() }
    override fun onDestroy() { super.onDestroy(); quit = true; bg.shutdownNow(); thumbs.shutdownNow() }
    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) { super.onRequestPermissionsResult(code, perms, res); reload() }
    @Deprecated("") override fun onBackPressed() { if (showSettings) { showSettings = false; build() } else { @Suppress("DEPRECATION") super.onBackPressed() } }

    /** 제안 묶음·사진 수를 뒤에서 다시 읽고 화면을 새로 */
    private fun reload() {
        if (!canRead()) { build(); return }
        try { bg.execute {
            val g = try { Sort.groups(this) } catch (e: Throwable) { emptyList() }
            val k = try { Sort.cameraCount(this) } catch (e: Throwable) { -1 }
            runOnUiThread { groups = g; camN = k; if (!isFinishing) build() }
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
    private fun span(a: Long, b: Long): String {
        val y = SimpleDateFormat("yyyy년 M월 d일", Locale.KOREA); val md = SimpleDateFormat("M월 d일", Locale.KOREA)
        return if (y.format(Date(a)) == y.format(Date(b))) y.format(Date(a)) else y.format(Date(a)) + " ~ " + md.format(Date(b))
    }
    private fun thumb(iv: ImageView, uri: Uri) {
        iv.tag = uri
        thumbs.execute { val b = try { contentResolver.loadThumbnail(uri, Size(240, 240), null) } catch (x: Exception) { null }; if (b != null) runOnUiThread { if (!isFinishing && iv.tag == uri) iv.setImageBitmap(b) } }
    }
    /** 사진 묶음 미리보기: 한 줄에 4장, 두 줄까지 */
    private fun preview(entries: List<Sort.Entry>, onTap: () -> Unit): View {
        val gap = ui.dp(6)
        val size = (resources.displayMetrics.widthPixels - ui.dp(64) - gap * 3) / 4
        val col = ui.col()
        for (rowE in entries.take(8).chunked(4)) {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            rowE.forEachIndexed { i, e ->
                r.addView(ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = ui.round(ui.line, 6); clipToOutline = true; contentDescription = e.name
                    layoutParams = LinearLayout.LayoutParams(size, size).apply { if (i > 0) leftMargin = gap }; setOnClickListener { onTap() }; thumb(this, e.uri) })
            }
            col.addView(r, LinearLayout.LayoutParams(-1, -2).apply { topMargin = gap })
        }
        return col
    }

    // ---------- 권한 ----------
    private fun canRead() = checkSelfPermission(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    private fun canLocate() = checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED
    private fun askRead() {
        val want = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.ACCESS_MEDIA_LOCATION, Manifest.permission.POST_NOTIFICATIONS)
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

    private fun scan() {
        if (!canRead() || !canLocate()) { askRead(); return }
        halt = false
        work("사진의 찍은 곳을 읽는 중…") {
            Sort.run(this, { quit || halt }) { k, t -> say("사진의 찍은 곳을 읽는 중  ${n(k)} / ${n(t)}장\n(처음 한 번만 오래 걸립니다)") }.msg
        }
    }
    private fun moveGroup(g: Sort.Group, to: String = g.dst) {
        if (!Sort.allowed()) { askAllFiles(); return }
        work("옮기는 중…") {
            val (ok, bad) = Sort.acceptGroup(this, g, to)
            if (ok > 0 && to !in st.folders) st.folders = st.folders + to   // 새로 만든 폴더도 앞으로 견줌
            BackupSchedule.soon(this, 5_000)
            "${Learn.leaf(to)} 폴더로 ${n(ok)}장 옮김" + if (bad > 0) " · 못 옮김 ${n(bad)}장 (설정 › 옮기지 못한 사진)" else ""
        }
    }

    // ---------- 화면 ----------
    private fun build() {
        body.removeAllViews()
        if (showSettings) { settings(); return }
        val nSug = groups.sumOf { it.entries.size }

        // 위: 지금 할 일 하나
        val (title, desc, btn) = when {
            !canRead() || !canLocate() -> Triple("사진과 찍은 곳을 읽을 권한이 필요합니다", "사진 안의 위치 정보(GPS)로 어느 폴더에 갈지 찾습니다. 사진은 휴대폰 밖으로 나가지 않습니다.", "권한 주기")
            busy != null -> Triple(busy!!, "화면을 열어 두세요. 멈춰도 읽은 데까지는 남습니다.", if (busy!!.startsWith("사진의 찍은 곳")) "멈추기" else "")
            nSug > 0 -> Triple("제안 ${groups.size}묶음 · ${n(nSug)}장", "묶음마다 근거를 보고 [옮기기]나 [아니에요]를 누르세요. 사진을 누르면 묶음 전체를 보고 뺄 사진을 고를 수 있습니다.", "")
            st.lastRun > 0 -> Triple("제안할 것이 없습니다", st.lastMsg + "  (" + time(st.lastRun) + ")", "다시 살펴보기")
            else -> Triple("카메라 폴더의 사진 " + (if (camN >= 0) "${n(camN)}장을" else "을") + " 내 폴더로",
                "찍은 곳(사진 안의 GPS)으로 나눕니다.\n· 같은 때 같은 곳 사진이 이미 든 폴더가 있으면 그 폴더\n· 처음 간 곳에서 여러 장 찍었으면 새 폴더 (날짜 + 장소)\n· 위치가 없거나 애매한 사진은 그대로 둠\n살펴보기만 하고, 옮기는 것은 직접 누를 때만.", "살펴보기")
        }
        val kids = arrayListOf<View>(
            ui.label(title, 18f, if (busy != null) ui.accent else ui.text, bold = true).apply { tag = "state"; setPadding(0, ui.dp(10), 0, 0) },
            ui.label(desc, 13f, ui.sub).apply { setPadding(0, ui.dp(4), 0, ui.dp(12)) })
        if (btn.isNotEmpty()) kids += ui.button(btn) {
            when { !canRead() || !canLocate() -> askRead(); busy != null -> halt = true; else -> scan() }
        }.apply { textSize = 16f; layoutParams = ui.lp().apply { bottomMargin = ui.dp(10) } }
        body.addView(card(*kids.toTypedArray()))

        // 가운데: 묶음 카드
        for (g in groups) body.addView(groupCard(g))
        if (nSug > 0 && busy == null) {
            body.addView(ui.label(st.lastMsg, 12.5f, ui.sub).apply { setPadding(ui.dp(4), ui.dp(12), ui.dp(4), 0) })
            body.addView(ui.button("다시 살펴보기", primary = false) { scan() }.apply { layoutParams = ui.lp(top = 10) })
        }

        // 아래: 설정
        val nMoved = Sort.count(this, Sort.MOVED)
        body.addView(card(item("설정" + if (nMoved > 0) "  ·  옮긴 사진 ${n(nMoved)}장 되돌리기" else "",
            "나누는 기준 · 견줄 폴더 · 새로 찍는 사진 자동 살펴보기 " + (if (st.on) "켜짐" else "꺼짐") + "  ›") { showSettings = true; build() }).apply { layoutParams = ui.lp(top = 20) })
    }

    /** 묶음 하나: 어느 폴더로 · 언제 · 왜 · 사진 · [옮기기] [다른 폴더] [아니에요] */
    private fun groupCard(g: Sort.Group): View {
        val c = g.entries.size
        val name = if (g.isNew) "새 폴더 「${g.title}」(으)로" else "「${g.title}」 폴더로"
        return card(
            ui.label("$name   ${n(c)}장", 16f, ui.text, bold = true).apply { setPadding(0, ui.dp(10), 0, 0) },
            ui.label(span(g.from, g.to), 12.5f, ui.sub).apply { setPadding(0, ui.dp(2), 0, 0) },
            ui.label("근거: " + g.why, 13f, if (g.sure) ui.accent else ui.text).apply { setPadding(0, ui.dp(6), 0, 0) },
            preview(g.entries) { all(g) },
            ui.label((if (c > 8) "+ ${n(c - 8)}장 더  ·  " else "") + "사진을 누르면 전체를 보고 뺄 사진을 고를 수 있음", 12.5f, ui.sub).apply { setPadding(0, ui.dp(6), 0, ui.dp(8)); setOnClickListener { all(g) } },
            ui.row(small("옮기기", true) { moveGroup(g) }.apply { layoutParams = ui.lp(0, weight = 1f) },
                small(if (g.isNew) "이름 바꾸기" else "다른 폴더") { other(g) }.apply { layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(6) } },
                small("아니에요") { Sort.dismiss(this, g.entries.map { it.id }); reload() }.apply { layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(6) } })
                .apply { setPadding(0, 0, 0, ui.dp(10)) })
    }

    /** 이름 바꾸기(새 폴더) 또는 다른 폴더 고르기 */
    private fun other(g: Sort.Group) {
        if (g.isNew) {
            val e = ui.input("폴더 이름", g.title)
            AlertDialog.Builder(this).setTitle("새 폴더 이름").setMessage("DCIM 아래에 만듭니다 (갤러리에 앨범으로 보임)")
                .setView(ui.col(e).apply { setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0) })
                .setPositiveButton("바꾸기") { _, _ -> val f = Learn.clean(e.text.toString()); if (f.isEmpty()) toast("폴더 이름을 적어 주세요") else { Sort.renameGroup(this, g, f); reload() } }
                .setNegativeButton("그만", null).show()
            return
        }
        val fs = st.folders.sortedBy { it.lowercase() }
        AlertDialog.Builder(this).setTitle("어느 폴더로 옮길까요? (${n(g.entries.size)}장)")
            .setItems((fs.map { it.trimEnd('/').removePrefix("DCIM/") } + "＋ 새 폴더 만들기").toTypedArray()) { _, i ->
                if (i < fs.size) moveGroup(g, fs[i]) else {
                    val e = ui.input("폴더 이름", SimpleDateFormat("yyyyMMdd", Locale.KOREA).format(Date(g.from)) + " ")
                    AlertDialog.Builder(this).setTitle("새 폴더").setView(ui.col(e).apply { setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0) })
                        .setPositiveButton("만들고 옮기기") { _, _ -> val f = Learn.clean(e.text.toString()); if (f.isEmpty()) toast("폴더 이름을 적어 주세요") else moveGroup(g, "DCIM/$f/") }
                        .setNegativeButton("그만", null).show()
                }
            }.show()
    }

    /** 묶음 전체 보기: 누른 사진은 '뺌'으로 표시 → 닫을 때 그 사진들은 카메라 폴더에 그대로 */
    private fun all(g: Sort.Group) {
        val out = HashSet<Long>()
        val size = (resources.displayMetrics.widthPixels - ui.dp(64)) / 4
        lateinit var dlg: AlertDialog
        val adapter = object : BaseAdapter() {
            override fun getCount() = g.entries.size
            override fun getItem(p: Int) = g.entries[p]
            override fun getItemId(p: Int) = g.entries[p].id
            override fun getView(p: Int, v: View?, parent: ViewGroup?): View {
                val e = g.entries[p]
                val f = (v as? FrameLayout) ?: FrameLayout(this@SortActivity).apply {
                    layoutParams = ViewGroup.LayoutParams(size, size)
                    addView(ImageView(this@SortActivity).apply { scaleType = ImageView.ScaleType.CENTER_CROP }, FrameLayout.LayoutParams(-1, -1))
                    addView(TextView(this@SortActivity).apply { text = "뺌"; textSize = 13f; setTextColor(android.graphics.Color.WHITE); setBackgroundColor(ui.red); setPadding(ui.dp(6), ui.dp(2), ui.dp(6), ui.dp(2)) },
                        FrameLayout.LayoutParams(-2, -2, android.view.Gravity.TOP or android.view.Gravity.END))
                }
                val iv = f.getChildAt(0) as ImageView
                if (iv.tag != e.uri) { iv.setImageDrawable(null); thumb(iv, e.uri) }
                val off = e.id in out
                iv.alpha = if (off) 0.35f else 1f
                f.getChildAt(1).visibility = if (off) View.VISIBLE else View.GONE
                return f
            }
        }
        val grid = GridView(this).apply { numColumns = 4; horizontalSpacing = ui.dp(4); verticalSpacing = ui.dp(4); this.adapter = adapter; setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8))
            setOnItemClickListener { _, _, p, _ ->
                val id = g.entries[p].id; if (!out.remove(id)) out += id
                adapter.notifyDataSetChanged()
                dlg.getButton(AlertDialog.BUTTON_POSITIVE).text = if (out.isEmpty()) "닫기" else "고른 ${out.size}장 빼기"
            } }
        dlg = AlertDialog.Builder(this).setTitle((if (g.isNew) "새 폴더 「${g.title}」(으)로" else "「${g.title}」 폴더로") + " ${n(g.entries.size)}장")
            .setMessage("이 폴더에 넣지 않을 사진을 누르세요")
            .setView(grid)
            .setPositiveButton("닫기") { _, _ -> if (out.isNotEmpty()) { Sort.dismiss(this, out); toast("${out.size}장을 뺐습니다 (카메라 폴더에 그대로)"); reload() } }
            .create()
        dlg.show()
        dlg.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.85).toInt())
    }

    // ---------- 설정 ----------
    private fun settings() {
        body.addView(card(item("‹  정리 화면으로", "", ui.accent) { showSettings = false; build() }))
        body.addView(head("나누는 기준 — 찍은 곳"))
        body.addView(card(ui.label(
            "· 같은 때(7일 안) 같은 곳(1km 안)에서 찍은 사진이 이미 든 폴더 → 그 폴더 (가장 믿을 만함)\n" +
            "· 다른 때라도 그 곳 사진이 한 폴더에 몰려 있으면 → 그 폴더\n" +
            "· 집·학교처럼 자주 가는 곳은 그날 같은 곳 사진을 넣어 둔 폴더가 있을 때만\n" +
            "· 처음 간 곳에서 여러 장(12장 넘게) 찍었으면 → 새 폴더 (날짜 + 장소)\n" +
            "· 위치가 없거나, 두 폴더가 비슷하게 맞거나, 장수가 적으면 → 그대로 둠", 13f, ui.text).apply { setPadding(0, ui.dp(10), 0, ui.dp(10)) }))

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

        body.addView(head("견줄 폴더 — 전부 견줍니다. 빼고 싶은 폴더만 누르세요"))
        if (!canRead()) body.addView(card(item("사진 읽기 권한이 필요합니다", "누르면 권한을 묻습니다", ui.red) { askRead() }))
        else {
            val folders = st.folders
            val all = Sort.phoneFolders(this)
            body.addView(card(*all.map { (rel, k) ->
                val picked = rel in folders
                item((if (picked) "✓  " else "     ") + rel.trimEnd('/').removePrefix("DCIM/"), "사진 ${n(k)}장" + if (picked) "" else " · 뺌 (이 폴더로는 제안하지 않음)", if (picked) ui.text else ui.sub) {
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
