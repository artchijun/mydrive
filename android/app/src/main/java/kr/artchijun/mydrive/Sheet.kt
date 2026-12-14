package kr.artchijun.mydrive

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

/**
 * 누른 자리 옆에 뜨는 메뉴 카드 — 안드로이드 기본 글자 목록 대신 (그림 · 이름 · 짧은 설명 · 지금 값 · 스위치 · ✓ · 위험 항목 빨강)
 *   Sheet.show(this, ui, "Download", "내장 저장소 · 파일 16개", "newfolder") {
 *       quick("refresh", "새로 고침") { … }                // 맨 위 그림 단추 줄 (4개까지 한 줄)
 *       head("이 폴더")                                     // 묶음 제목
 *       item("copy", "중복 파일 찾기", sub = "하위 폴더까지") { … }
 *       page("sort", "정렬", right = "이름 ↑") { … }       // 같은 판 안에서 다음 쪽으로 (‹ 로 돌아옴)
 *       toggle("eye", "숨김 파일 보기", on = showHidden) { v -> … }   // 판은 열린 채로 다시 그림
 *       choice(listOf("listview" to "목록", "grid" to "바둑판"), sel) { i -> … }   // 큰 그림 단추로 하나 고르기 (열린 채로)
 *       item("trash", "휴지통 비우기", danger = true) { … }
 *   }
 * 판 안의 글씨는 매번 build 를 다시 불러 그리므로, 스위치·고르기 뒤에는 바뀐 값이 바로 보임
 */
class Sheet private constructor(private val a: Activity, private val ui: Ui) {
    internal class Quick(val icon: String, val title: String, val on: Boolean, val act: () -> Unit)
    internal sealed class Part {
        class Head(val t: String) : Part()
        object Line : Part()
        class Note(val t: String) : Part()
        class Item(val icon: String?, val iconD: Drawable?, val title: String, val sub: String?, val right: String?, val danger: Boolean,
                   val check: Boolean, val keep: Boolean, val act: () -> Unit) : Part()
        class Toggle(val icon: String?, val title: String, val sub: String?, val on: Boolean, val act: (Boolean) -> Unit) : Part()
        class Choice(val opts: List<Pair<String?, String>>, val sel: Int, val act: (Int) -> Unit) : Part()
        class Quicks(val qs: List<Quick>) : Part()
    }

    /** 판 안에 넣을 것들 */
    inner class B {
        internal val parts = mutableListOf<Part>()
        private var quicks: MutableList<Quick>? = null
        private fun flushQ() { quicks = null }
        /** 맨 위 그림 단추 (한 줄에 4개까지, 넘으면 다음 줄) */
        fun quick(icon: String, title: String, on: Boolean = false, act: () -> Unit) {
            val q = quicks ?: mutableListOf<Quick>().also { quicks = it; parts += Part.Quicks(it) }
            q += Quick(icon, title, on, act)
        }
        fun head(t: String) { flushQ(); parts += Part.Head(t) }
        fun line() { flushQ(); if (parts.isNotEmpty() && parts.last() !is Part.Line) parts += Part.Line }
        fun note(t: String) { flushQ(); parts += Part.Note(t) }
        /** 누르면 판을 닫고 act (keep = true 면 판을 열어 둔 채 다시 그림) */
        fun item(icon: String?, title: String, sub: String? = null, right: String? = null, danger: Boolean = false,
                 check: Boolean = false, keep: Boolean = false, act: () -> Unit) { flushQ(); parts += Part.Item(icon, null, title, sub, right, danger, check, keep, act) }
        /** 그림을 직접 주는 항목 (클라우드 색 그림 등) */
        fun item(icon: Drawable, title: String, sub: String? = null, right: String? = null, act: () -> Unit) { flushQ(); parts += Part.Item(null, icon, title, sub, right, false, false, false, act) }
        fun toggle(icon: String?, title: String, sub: String? = null, on: Boolean, act: (Boolean) -> Unit) { flushQ(); parts += Part.Toggle(icon, title, sub, on, act) }
        fun choice(opts: List<Pair<String?, String>>, sel: Int, act: (Int) -> Unit) { flushQ(); parts += Part.Choice(opts, sel, act) }
        /** 같은 판 안에서 넘어가는 다음 쪽 (오른쪽에 지금 값 ›) */
        fun page(icon: String?, title: String, right: String? = null, sub: String? = null, build: B.() -> Unit) {
            flushQ(); parts += Part.Item(icon, null, title, sub, (right?.let { "$it  " } ?: "") + "›", false, false, true) { go(title, build) }
        }
        /** 하나 고르기 목록 (고른 것에 ✓) — 고르면 닫힘 */
        fun pick(names: List<String>, now: Int, icons: List<String?>? = null, subs: List<String?>? = null, act: (Int) -> Unit) {
            names.forEachIndexed { i, n -> item(icons?.getOrNull(i), n, sub = subs?.getOrNull(i), check = i == now) { act(i) } }
        }
    }

    private val dlg = Dialog(a)
    private val stack = ArrayList<Pair<String, B.() -> Unit>>()   // 쪽 (제목, 그리기)
    private var topTitle = ""; private var topSub: String? = null; private var topIcon: String? = null
    private val body = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }

    companion object {
        /** 마지막으로 누른 자리 (화면 좌표) — 각 화면의 dispatchTouchEvent 에서 Sheet.touch(ev) */
        @JvmStatic var touchX = -1f; @JvmStatic var touchY = -1f
        fun touch(ev: android.view.MotionEvent) { if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) { touchX = ev.rawX; touchY = ev.rawY } }
        fun show(a: Activity, ui: Ui, title: String = "", sub: String? = null, icon: String? = null, build: Sheet.B.() -> Unit): Sheet {
            val s = Sheet(a, ui)
            s.topTitle = title; s.topSub = sub; s.topIcon = icon
            s.stack += title to build
            s.open()
            return s
        }
    }

    private fun dp(v: Int) = ui.dp(v)
    private val bg get() = if (ui.dark) Color.parseColor("#262626") else Color.WHITE
    private val tile get() = if (ui.dark) Color.parseColor("#333333") else Color.parseColor("#EEF0F4")
    private val tileOn get() = if (ui.dark) Color.parseColor("#1F3B4A") else Color.parseColor("#DCE8FB")

    // 누른 자리 옆에 뜨는 카드: 오른쪽 절반에서 눌렀으면 카드 오른쪽 끝을, 왼쪽이면 왼쪽 끝을 그 자리에 맞춤.
    //   아래에 자리가 있으면 누른 곳 바로 아래, 없으면 위로. 누른 자리를 모르면 화면 오른쪽 위
    private lateinit var root: LinearLayout
    private val cardW get() = minOf(dp(320), a.resources.displayMetrics.widthPixels - dp(24))
    private fun open() {
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val maxH = (a.resources.displayMetrics.heightPixels * 0.8f).toInt()
        val scroll = object : ScrollView(a) {
            override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST))
        }.apply { isVerticalScrollBarEnabled = false; addView(body) }
        root = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(bg); cornerRadius = dp(16).toFloat(); setStroke(dp(1), ui.line) }
            setPadding(0, dp(8), 0, dp(8))
            clipToOutline = true
            addView(scroll)
        }
        dlg.setContentView(root)
        dlg.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setWindowAnimations(android.R.style.Animation_Dialog)
            setDimAmount(0.25f)
        }
        render()
        dlg.show()
    }
    /** 카드 크기를 재고 누른 자리 옆에 놓음 (쪽이 바뀌어 높이가 달라져도 다시) */
    private fun place() {
        val w = dlg.window ?: return
        val dm = a.resources.displayMetrics
        val sw = dm.widthPixels; val sh = dm.heightPixels
        val top = a.window.decorView.rootWindowInsets?.let { if (android.os.Build.VERSION.SDK_INT >= 30) it.getInsets(android.view.WindowInsets.Type.statusBars()).top else @Suppress("DEPRECATION") it.systemWindowInsetTop } ?: 0
        root.measure(View.MeasureSpec.makeMeasureSpec(cardW, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec((sh * 0.8f).toInt(), View.MeasureSpec.AT_MOST))
        val h = root.measuredHeight
        val tx = if (touchX >= 0) touchX.toInt() else sw - dp(24)
        val ty = if (touchY >= 0) touchY.toInt() else top + dp(40)
        var x = if (tx > sw / 2) tx + dp(16) - cardW else tx - dp(16)
        x = x.coerceIn(dp(12), sw - cardW - dp(12))
        var y = if (ty + dp(12) + h < sh - dp(16)) ty + dp(12) else ty - dp(12) - h   // 아래에 자리가 없으면 위로
        y = y.coerceIn(top + dp(8), maxOf(top + dp(8), sh - h - dp(16)))
        val lp = w.attributes
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = x; lp.y = y - top   // 창 좌표는 상태 표시줄 아래부터
        lp.width = cardW; lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
        w.attributes = lp
    }

    private fun go(title: String, build: B.() -> Unit) { stack += title to build; render() }
    private fun back() { if (stack.size > 1) { stack.removeAt(stack.size - 1); render() } else dlg.dismiss() }

    private fun render() {
        body.removeAllViews()
        val (title, build) = stack.last()
        if (stack.size > 1) header(null, title, null, true)
        else if (topTitle.isNotEmpty()) header(topIcon, topTitle, topSub, false)
        val b = B(); b.build()
        if (b.parts.lastOrNull() is Part.Line) b.parts.removeAt(b.parts.size - 1)
        for (p in b.parts) when (p) {
            is Part.Head -> body.addView(ui.label(p.t, 12.5f, ui.sub).apply { setPadding(dp(18), dp(10), dp(18), dp(4)) })
            is Part.Line -> body.addView(View(a).apply { setBackgroundColor(ui.line); layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply { setMargins(dp(20), dp(6), dp(20), dp(6)) } })
            is Part.Note -> body.addView(ui.label(p.t, 12.5f, ui.sub).apply { setPadding(dp(22), dp(6), dp(22), dp(6)) })
            is Part.Quicks -> quicks(p.qs)
            is Part.Item -> itemRow(p)
            is Part.Toggle -> toggleRow(p)
            is Part.Choice -> choiceRow(p)
        }
        place()
    }

    private fun glyph(kind: String, color: Int, size: Int = 22) = ImageView(a).apply {
        setImageDrawable(Glyph(kind, color)); layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
    }

    private fun header(icon: String?, title: String, sub: String?, sub2: Boolean) {
        val r = ui.row().apply { setPadding(dp(if (sub2) 4 else 18), dp(4), dp(16), dp(8)) }
        if (sub2) r.addView(ui.iconBtn(Glyph("back", ui.text), "뒤로") { back() })
        else if (icon != null) r.addView(glyph(icon, ui.accent).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(12) })
        val t = ui.col(ui.label(title, 16.5f, ui.text, bold = true).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.MIDDLE })
        if (!sub.isNullOrEmpty() && sub != title) t.addView(ui.label(sub, 12.5f, ui.sub).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.END })
        t.layoutParams = ui.lp(0, weight = 1f).apply { if (sub2) leftMargin = dp(4) }
        r.addView(t)
        body.addView(r)
    }

    private fun quicks(qs: List<Quick>) {
        qs.chunked(4).forEach { line ->
            val r = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(10), dp(2), dp(10), dp(8)) }
            line.forEach { q ->
                val col = if (q.on) ui.accent else ui.text
                val cell = LinearLayout(a).apply {
                    orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                    background = ui.press(ui.round(if (q.on) tileOn else tile, 14), 14)
                    setPadding(dp(4), dp(10), dp(4), dp(9)); contentDescription = q.title
                    addView(glyph(q.icon, col))
                    addView(ui.label(q.title, 12f, col).apply { gravity = Gravity.CENTER; setSingleLine(); ellipsize = TextUtils.TruncateAt.END; layoutParams = ui.lp(top = 6) })
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(4), 0, dp(4), 0) }
                    setOnClickListener { dlg.dismiss(); q.act() }
                }
                r.addView(cell)
            }
            repeat(4 - line.size) { r.addView(View(a).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply { setMargins(dp(4), 0, dp(4), 0) } }) }
            body.addView(r)
        }
    }

    private fun textCol(title: String, sub: String?, color: Int, bold: Boolean = false): LinearLayout {
        val t = ui.col(ui.label(title, 15.5f, color, bold).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.MIDDLE })
        if (!sub.isNullOrEmpty()) t.addView(ui.label(sub, 12.5f, if (color == ui.red) (if (ui.dark) Color.parseColor("#D9958F") else Color.parseColor("#B0443F")) else ui.sub).apply { layoutParams = ui.lp(top = 1) })
        t.layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = dp(16) }
        return t
    }

    private fun itemRow(p: Part.Item) {
        val color = if (p.danger) ui.red else if (p.check) ui.accent else ui.text
        val r = ui.row().apply {
            setPadding(dp(18), dp(if (p.sub.isNullOrEmpty()) 12 else 9), dp(16), dp(if (p.sub.isNullOrEmpty()) 12 else 9))
            minimumHeight = dp(48)
            background = if (p.check) ui.press(ColorDrawable(tileOn)) else ui.press(null)
        }
        when {
            p.iconD != null -> r.addView(ImageView(a).apply { setImageDrawable(p.iconD); layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)) })
            p.check -> r.addView(glyph("check", ui.accent))
            p.icon != null -> r.addView(glyph(p.icon, if (p.danger) ui.red else ui.sub))
            else -> r.addView(View(a).apply { layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)) })
        }
        r.addView(textCol(p.title, p.sub, color, p.check))
        if (!p.right.isNullOrEmpty()) r.addView(ui.label(p.right, 13.5f, ui.sub).apply { setSingleLine(); layoutParams = LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(10) } })
        r.setOnClickListener { if (p.keep) { p.act(); render() } else { dlg.dismiss(); p.act() } }   // keep: 판을 연 채 바로 다시 그림 (체크·딸린 글자가 바로 바뀌게)
        body.addView(r)
    }

    private fun toggleRow(p: Part.Toggle) {
        val r = ui.row().apply { setPadding(dp(18), dp(9), dp(12), dp(9)); minimumHeight = dp(48); background = ui.press(null) }
        r.addView(if (p.icon != null) glyph(p.icon, ui.sub) else View(a).apply { layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)) })
        r.addView(textCol(p.title, p.sub, ui.text))
        r.addView(Switch(a).apply { isChecked = p.on; isClickable = false; isFocusable = false; layoutParams = LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(10) } })
        r.setOnClickListener { p.act(!p.on); render() }
        body.addView(r)
    }

    private fun choiceRow(p: Part.Choice) {
        val r = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(14), dp(2), dp(14), dp(10)) }
        p.opts.forEachIndexed { i, (icon, label) ->
            val on = i == p.sel; val col = if (on) ui.accent else ui.text
            val cell = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; contentDescription = label
                background = ui.press(GradientDrawable().apply { setColor(if (on) tileOn else tile); cornerRadius = dp(14).toFloat(); if (on) setStroke(dp(2), ui.accent) }, 14)
                setPadding(dp(4), dp(if (icon != null) 12 else 14), dp(4), dp(if (icon != null) 10 else 14))
                if (icon != null) addView(glyph(icon, col))
                addView(ui.label(label, 13f, col, on).apply { gravity = Gravity.CENTER; setSingleLine(); ellipsize = TextUtils.TruncateAt.END; if (icon != null) layoutParams = ui.lp(top = 6) })
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(4), 0, dp(4), 0) }
                setOnClickListener { if (!on) { p.act(i); render() } }
            }
            r.addView(cell)
        }
        body.addView(r)
    }

    fun dismiss() = dlg.dismiss()
}
