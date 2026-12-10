package kr.artchijun.myphoto

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 서버 위치 맞추기 화면 — 백업된 사진의 서버 자리를 휴대폰 폴더와 같게.
 *   열면 바로 견줌(옮기지 않음) → ① 같음(초록) ② 옮길 것이 있음(지금 폴더 → 옮길 폴더 표 + [N장 옮기기]) ③ 하는 중(막대·단계·[멈추기])
 *   맞추기는 Backup 안에서 돌아서 이 화면을 닫아도 계속됨.
 */
class AlignActivity : Activity() {
    override fun attachBaseContext(base: android.content.Context) { super.attachBaseContext(Ui.wrap(base)) }
    private lateinit var ui: Ui
    private lateinit var body: LinearLayout
    private lateinit var st: Backup.Settings
    private val h = Handler(android.os.Looper.getMainLooper())
    private var full = false
    private var shownRun = false          // 지금 '하는 중' 화면인가
    private var moreOpen = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = Ui(this); st = Backup.Settings(this)
        window.statusBarColor = ui.panel; window.navigationBarColor = ui.panel
        val top = ui.row(ui.iconBtn(Glyph("back", ui.text), "뒤로") { finish() }, ui.label("서버 위치 맞추기", 18f, ui.text, bold = true).apply { layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(4) } })
            .apply { setBackgroundColor(ui.panel); setPadding(ui.dp(4), ui.dp(4), ui.dp(8), ui.dp(4)) }
        body = ui.col().apply { setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(32)) }
        val root = ui.col(top, GripScroll(this).apply { addView(body); layoutParams = ui.lp(h = 0, weight = 1f); setBackgroundColor(ui.bg) })
        ui.insets(root)
        setContentView(root)
        if (!Backup.alignRunning) Backup.startAlign(this, dry = true)   // 열 때마다 새로 견줌 (하는 중이면 그것을 보여 줌)
    }
    override fun onResume() { super.onResume(); tick.run() }
    override fun onPause() { super.onPause(); h.removeCallbacks(tick) }

    private val tick = object : Runnable {
        override fun run() {
            if (Backup.alignRunning) { running(); h.postDelayed(this, 500) }
            else { shownRun = false; window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); result() }
        }
    }

    private fun n(v: Int) = "%,d".format(v)
    private fun short(p: String) = p.removePrefix("/" + st.root + "/").removePrefix("/" + st.root).ifEmpty { "(맨 위)" }
    private fun hero(bg: Int, vararg kids: View) = ui.col(*kids).apply { background = ui.round(bg, 14); setPadding(ui.dp(16), ui.dp(18), ui.dp(16), ui.dp(18)); gravity = android.view.Gravity.CENTER_HORIZONTAL }
    private fun center(t: String, size: Float, color: Int, bold: Boolean = false) = ui.label(t, size, color, bold = bold).apply { gravity = android.view.Gravity.CENTER; layoutParams = ui.lp() }
    private fun head(t: String) = ui.label(t, 12.5f, ui.sub).apply { setPadding(ui.dp(4), ui.dp(18), 0, ui.dp(6)) }
    private fun card() = ui.col().apply { background = ui.round(ui.panel2, 12) }
    private fun line(card: LinearLayout, title: String, sub: String?, right: String?, onClick: (() -> Unit)?) {
        if (card.childCount > 0) card.addView(View(this).apply { setBackgroundColor(ui.line) }, LinearLayout.LayoutParams(-1, 1))
        val l = ui.col(ui.label(title, 14f, ui.text)).apply { layoutParams = ui.lp(0, weight = 1f) }
        if (sub != null) l.addView(ui.label(sub, 12f, ui.sub).apply { setPadding(0, ui.dp(2), 0, 0) })
        val r = ui.row(l).apply { setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12)); gravity = android.view.Gravity.CENTER_VERTICAL }
        if (right != null) r.addView(ui.label(right, 14f, ui.text, bold = true).apply { setPadding(ui.dp(8), 0, 0, 0) })
        if (onClick != null) { r.addView(ui.label("›", 18f, ui.sub).apply { setPadding(ui.dp(8), 0, 0, 0) }); r.background = ui.press(null); r.setOnClickListener { onClick() } }
        card.addView(r)
    }
    private fun list(title: String, items: List<String>) {
        AlertDialog.Builder(this).setTitle(title).setMessage(items.joinToString("\n\n").ifEmpty { "없음" } + if (items.size >= 300) "\n\n… (300장까지만 보임)" else "")
            .setPositiveButton("닫기", null).show()
    }

    /**
     * 휴대폰 안 중복 보기: 같은 이름·크기 사진이 휴대폰 두 폴더 이상에 있는 것을 '폴더 짝'별 카드로
     *   카드마다 사진 줄(가로로 넘김) — 사진을 누르면 그 사진의 휴대폰 사본들을 크게 봄
     */
    private fun phoneDups() {
        val box = ui.col().apply { setPadding(ui.dp(14), ui.dp(4), ui.dp(14), ui.dp(8)) }
        val dlg = AlertDialog.Builder(this).setTitle("휴대폰 안 중복").setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("닫기", null).setNeutralButton("중복 정리에서 지우기") { _, _ -> startActivity(android.content.Intent(this, DupActivity::class.java)) }.create()
        box.addView(ui.label("읽는 중…", 13.5f, ui.sub))
        dlg.show()
        Thread {
            // 이름·크기가 같은 휴대폰 파일 중 폴더가 둘 이상인 것 → 폴더 짝별로
            val sets = Library.phone(this, force = true).groupBy { it.name.lowercase() + "|" + it.size }.values
                .filter { l -> l.map { it.rel.trimEnd('/') }.distinct().size > 1 }
                .map { l -> l.sortedBy { it.rel } }
            val byPair = sets.groupBy { l -> l.map { it.rel.trimEnd('/') }.distinct().sorted().joinToString("  ↔  ") }
                .entries.sortedByDescending { it.value.size }
            runOnUiThread { if (!isFinishing) drawDups(box, byPair.map { it.key to it.value }, sets.size) }
        }.start()
    }

    private val thumbs = java.util.concurrent.Executors.newFixedThreadPool(3)
    override fun onDestroy() { super.onDestroy(); thumbs.shutdownNow() }

    private fun drawDups(box: LinearLayout, pairs: List<Pair<String, List<List<Library.Phone>>>>, total: Int) {
        box.removeAllViews()
        box.addView(ui.label(if (total == 0) "지금은 없습니다." else
            "같은 사진 ${n(total)}장이 휴대폰 두 폴더에 있습니다. 서버 사본은 하나라 어느 쪽으로도 옮기지 않았습니다. [중복 정리에서 지우기]를 누르면 한쪽을 휴대폰 휴지통으로 옮길 수 있고, 그러면 다음 맞추기 때 정리됩니다.", 13f, ui.sub))
        val w = ui.dp(76)
        for ((pair, sets) in pairs) {
            val strip = ui.row().apply { setPadding(ui.dp(10), 0, ui.dp(10), ui.dp(10)) }
            for (l in sets.take(60)) {
                val iv = android.widget.ImageView(this).apply { scaleType = android.widget.ImageView.ScaleType.CENTER_CROP; background = ui.round(ui.panel2, 6); clipToOutline = true }
                val uri = l[0].uri; iv.tag = uri
                thumbs.execute { val b = try { contentResolver.loadThumbnail(uri, android.util.Size(200, 200), null) } catch (x: Exception) { null }; if (b != null) runOnUiThread { if (!isFinishing && iv.tag == uri) iv.setImageBitmap(b) } }
                strip.addView(ui.col(iv.apply { layoutParams = LinearLayout.LayoutParams(w, w) },
                    ui.label(l[0].name, 10.5f, ui.sub).apply { setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.MIDDLE; layoutParams = LinearLayout.LayoutParams(w, -2).apply { topMargin = ui.dp(3) } }
                ).apply { setPadding(0, 0, ui.dp(6), 0); background = ui.press(null); setOnClickListener { ViewerActivity.open(this@AlignActivity, l.map { it.toItem() }, 0, Photos.TEAM) } })
            }
            if (sets.size > 60) strip.addView(ui.label("외 ${n(sets.size - 60)}장", 12f, ui.sub).apply { setPadding(ui.dp(6), ui.dp(28), ui.dp(6), 0) })
            val c = ui.col(
                ui.row(ui.label(pair, 14f, ui.text, bold = true).apply { layoutParams = ui.lp(0, weight = 1f) },
                    ui.label("${n(sets.size)}장", 14f, ui.accent, bold = true).apply { setPadding(ui.dp(8), 0, 0, 0) })
                    .apply { setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(8)); gravity = android.view.Gravity.CENTER_VERTICAL },
                android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(strip) },
            ).apply { background = ui.round(ui.panel, 12); layoutParams = ui.lp(top = 12) }
            box.addView(c)
        }
    }

    /** ③ 하는 중 */
    private fun running() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val s = Backup.alignStage; val done = Backup.alignDone; val tot = Backup.alignTotal
        val stages = listOf("휴대폰 목록 확인", "서버 백업 폴더 읽기", "서버 사진과 견주기", "서버에서 옮기기", "옮겨졌는지 확인")
        val big = when {
            s >= 3 && tot > 0 -> "${n(done)} / ${n(tot)}장"
            s == 2 && tot > 0 -> "견주는 중 ${n(done)} / ${n(tot)}장"
            s == 1 && done > 0 -> "서버 목록 ${n(done)}장 읽음"
            else -> stages.getOrElse(s.coerceAtLeast(0)) { "준비 중" } + "…"
        }
        body.removeAllViews()
        val bar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000; progress = if (tot > 0) (done * 1000L / tot).toInt() else 0; isIndeterminate = tot <= 0
            progressTintList = android.content.res.ColorStateList.valueOf(ui.accent)
        }
        val steps = ui.col().apply { setPadding(ui.dp(6), ui.dp(12), 0, 0) }
        val showStages = if (Backup.alignDry) stages.take(3) else stages
        showStages.forEachIndexed { i, t ->
            val mark = when { i < s -> "✓  "; i == s -> "●  "; else -> "○  " }
            steps.addView(ui.label(mark + t + (if (i == s && Backup.alignNote.isNotEmpty()) "  ·  " + Backup.alignNote else ""), 13f, when { i < s -> ui.accent; i == s -> ui.text; else -> ui.sub }).apply { setPadding(0, ui.dp(3), 0, ui.dp(3)) })
        }
        body.addView(hero(ui.panel2, center(big, 20f, ui.text, true), bar.apply { layoutParams = ui.lp(top = 12) }, steps))
        body.addView(center("다른 화면으로 가도 계속합니다. 멈춰도 옮긴 것은 그대로입니다.", 12.5f, ui.sub).apply { setPadding(0, ui.dp(12), 0, 0) })
        body.addView(ui.button(if (Backup.alignStop) "멈추는 중…" else "멈추기", primary = false) { Backup.alignStop = true }.apply { layoutParams = ui.lp(top = 12) })
        shownRun = true
    }

    /** ① ② 결과 */
    private fun result() {
        body.removeAllViews()
        Backup.alignError?.let { e ->
            body.addView(hero(0xFF3A1E1E.toInt(), center("하지 못했습니다", 19f, ui.text, true), center(e, 13f, ui.sub).apply { setPadding(0, ui.dp(6), 0, 0) }))
            body.addView(ui.button("다시 해 보기", primary = true) { Backup.startAlign(this, dry = true, full = full); tick.run() }.apply { layoutParams = ui.lp(top = 14) })
            return
        }
        val a = Backup.alignResult ?: return
        // 방금 옮겼으면 결과를 알리고 다시 견줌
        if (!Backup.alignDry) {
            body.addView(hero(0xFF132A3A.toInt(), center("${n(a.moved)}장 옮겼습니다", 20f, ui.text, true),
                center(if (a.failed > 0) "못 옮김 ${n(a.failed)}장 — 서버에는 원래 자리에 그대로" else "서버에서 자리만 바꿈 (다시 올리지 않음)", 12.5f, ui.sub).apply { setPadding(0, ui.dp(4), 0, 0) }))
            body.addView(ui.button("다시 확인하기", primary = true) { Backup.startAlign(this, dry = true); tick.run() }.apply { layoutParams = ui.lp(top = 14) })
            return
        }
        if (a.total == 0) {
            body.addView(hero(0xFF16351F.toInt(), center("✓", 30f, 0xFF7CE38B.toInt(), true), center("휴대폰과 같습니다", 20f, ui.text, true),
                center("백업된 ${n(a.checked)}장" + (if (a.skipped > 0) " · 전에 확인한 ${n(a.skipped)}장은 건너뜀" else ""), 12.5f, ui.sub).apply { setPadding(0, ui.dp(4), 0, 0) }))
        } else {
            body.addView(hero(0xFF132A3A.toInt(), center("${n(a.total)}장을 옮기면 같아집니다", 20f, ui.text, true),
                center("다시 올리지 않고 서버 안에서 자리만 바꿈", 12.5f, ui.sub).apply { setPadding(0, ui.dp(4), 0, 0) }))
            body.addView(head("지금 서버 폴더 → 휴대폰과 같은 폴더"))
            val c = card()
            val pairs = a.pairs.entries.sortedByDescending { it.value }
            val shown = if (moreOpen || pairs.size <= 6) pairs else pairs.take(5)
            for (e in shown) { val (from, to) = e.key.split('\t'); line(c, "${short(from)}  →  ${short(to)}", null, n(e.value), null) }
            if (shown.size < pairs.size) line(c, "그 밖 ${pairs.size - shown.size}곳", null, n(pairs.drop(shown.size).sumOf { it.value })) { moreOpen = true; result() }
            body.addView(c)
            body.addView(ui.button("${n(a.total)}장 옮기기", primary = true) { Backup.startAlign(this, dry = false, full = full); tick.run() }.apply { layoutParams = ui.lp(top = 14) })
        }
        // 그대로 둔 사진
        if (a.phoneDup + a.dup + a.clash > 0) {
            body.addView(head("그대로 둔 사진"))
            val c = card()
            if (a.phoneDup > 0) line(c, "휴대폰에 같은 사진이 여러 폴더에 · ${n(a.phoneDup)}장", "서버 사본은 하나라 어느 쪽으로도 옮기지 않음 — 누르면 목록", null) { phoneDups() }
            if (a.dup > 0) line(c, "서버에 이미 두 군데 · ${n(a.dup)}장", "옮길 곳에 같은 사진이 있음 — 누르면 목록", null) { list("서버에 이미 두 군데", a.dupList) }
            if (a.clash > 0) line(c, "이름만 같은 다른 사진 · ${n(a.clash)}장", "옮길 폴더에 이름이 같은 다른 사진이 있어 못 옮김 — 누르면 목록", null) { list("이름만 같은 다른 사진", a.clashList) }
            body.addView(c)
        }
        body.addView(ui.button("전체 다시 견주기", primary = false) { full = true; Backup.startAlign(this, dry = true, full = true); tick.run() }.apply { layoutParams = ui.lp(top = 18) })
        body.addView(center("서버에서 직접 폴더를 바꿨을 때만 필요합니다. 기기 폴더(${st.root}) 밖의 서버 사진과, 서버에서 지우는 일은 하지 않습니다.", 12f, ui.sub).apply { setPadding(ui.dp(8), ui.dp(8), ui.dp(8), 0) })
    }
}
