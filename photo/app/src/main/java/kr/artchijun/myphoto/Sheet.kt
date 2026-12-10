package kr.artchijun.myphoto

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 아래에서 올라오는 시트 — 앱의 글자 메뉴·고르는 창을 모두 이 모양으로.
 *   menu   : 묶음 제목 + (아이콘 · 굵은 제목 · 회색 한 줄 설명 · 오른쪽 값 · ›)
 *   choose : 하나 고르기 (고른 것 ✓·강조색, 오른쪽 값, 긴 이름은 앞을 줄임)
 *   multi  : 여럿 고르기 (✓ 켜고 끄기 + 아래 [확인])
 */
object Sheet {
    /** 메뉴 항목. right 는 나중에 채울 수 있음 (Row.setRight) */
    class Item(val title: String, val sub: String? = null, val icon: String? = null, val tint: Int = 0, val right: String? = null,
               val red: Boolean = false, val onClick: () -> Unit) {
        internal var rightView: TextView? = null
        fun setRight(s: String) { rightView?.apply { text = s; visibility = if (s.isEmpty()) View.GONE else View.VISIBLE } }
    }
    class Section(val title: String?, val items: List<Item>)
    /** 고르기 항목: 제목 · 오른쪽 값 · (회색 설명) */
    class Opt(val title: String, val right: String? = null, val sub: String? = null)

    /** 시트 틀: 손잡이 + (제목) + 끌어 넘기는 내용 + (아래 단추 줄). 화면 높이의 85% 까지 */
    private fun frame(a: Activity, ui: Ui, title: String?, body: View, bottom: View? = null): Dialog {
        val d = Dialog(a)
        val handle = View(a).apply { background = ui.round(if (ui.dark) 0xFF555555.toInt() else 0xFFBBBBBB.toInt(), 2) }
        val col = ui.col().apply {
            background = GradientDrawable().apply { setColor(if (ui.dark) 0xFF262626.toInt() else Color.WHITE); val r = ui.dpf(22f); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) }
            addView(handle, LinearLayout.LayoutParams(ui.dp(40), ui.dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = ui.dp(10); bottomMargin = ui.dp(8) })
            if (title != null) addView(ui.label(title, 17f, ui.text, bold = true).apply { setPadding(ui.dp(20), ui.dp(4), ui.dp(20), ui.dp(10)) })
            val max = (a.resources.displayMetrics.heightPixels * 0.85).toInt()
            addView(object : ScrollView(a) {
                override fun onMeasure(w: Int, h: Int) { super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(max - ui.dp(if (bottom != null) 150 else 80), View.MeasureSpec.AT_MOST)) }
            }.apply { addView(body); isVerticalScrollBarEnabled = false })
            if (bottom != null) addView(bottom)
            setPadding(0, 0, 0, ui.dp(12))
        }
        // 손잡이를 아래로 끌면 닫힘
        var y0 = 0f
        handle.setOnTouchListener { _, e -> when (e.action) { 0 -> y0 = e.rawY; 1 -> if (e.rawY - y0 > ui.dp(40)) d.dismiss() }; true }
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        d.setContentView(col)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            setWindowAnimations(android.R.style.Animation_InputMethod)   // 아래에서 올라옴
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND); setDimAmount(0.55f)
        }
        return d
    }

    private fun secTitle(ui: Ui, s: String) = ui.label(s, 12.5f, ui.sub, bold = true).apply { setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(4)) }

    /** 메뉴 시트 */
    fun menu(a: Activity, ui: Ui, title: String?, sections: List<Section>): Dialog {
        val body = ui.col()
        lateinit var d: Dialog
        for (s in sections) {
            if (s.title != null) body.addView(secTitle(ui, s.title))
            for (it in s.items) {
                val r = ui.row().apply { setPadding(ui.dp(18), ui.dp(10), ui.dp(14), ui.dp(10)); background = ui.press(null); minimumHeight = ui.dp(56) }
                if (it.icon != null) {
                    val tint = if (it.tint != 0) it.tint else ui.panel2
                    r.addView(android.widget.ImageView(a).apply {
                        setImageDrawable(Glyph(it.icon, if (it.red) ui.red else ui.text)); val p = ui.dp(8); setPadding(p, p, p, p)
                        background = ui.round(tint, 12)
                    }, LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)).apply { rightMargin = ui.dp(14) })
                }
                val tx = ui.col(ui.label(it.title, 15.5f, if (it.red) ui.red else ui.text, bold = true)).apply { layoutParams = ui.lp(0, weight = 1f) }
                if (it.sub != null) tx.addView(ui.label(it.sub, 12.5f, ui.sub).apply { setPadding(0, ui.dp(2), 0, 0) })
                r.addView(tx)
                val rv = ui.label(it.right ?: "", 13.5f, ui.accent, bold = true).apply { gravity = Gravity.END; setPadding(ui.dp(8), 0, 0, 0); visibility = if (it.right.isNullOrEmpty()) View.GONE else View.VISIBLE }
                it.rightView = rv; r.addView(rv)
                r.addView(ui.label("›", 19f, ui.sub).apply { setPadding(ui.dp(8), 0, ui.dp(2), 0) })
                val item = it
                r.setOnClickListener { d.dismiss(); item.onClick() }
                body.addView(r)
            }
        }
        d = frame(a, ui, title, body)
        d.show()
        return d
    }

    private fun optRow(a: Activity, ui: Ui, o: Opt, on: Boolean, multi: Boolean): LinearLayout {
        val ck = ui.label(if (on) "✓" else "", 17f, ui.accent, bold = true).apply { gravity = Gravity.CENTER
            if (multi) background = ui.round(if (on) ui.accent else 0, 5, if (on) 0 else ui.sub); if (multi) setTextColor(ui.onAccent) }
        val tt = ui.label(o.title, 15.5f, if (on && !multi) ui.accent else ui.text, bold = on && !multi).apply {
            setSingleLine(); ellipsize = TextUtils.TruncateAt.START }
        val tx = ui.col(tt).apply { layoutParams = ui.lp(0, weight = 1f) }
        if (o.sub != null) tx.addView(ui.label(o.sub, 12.5f, ui.sub).apply { setPadding(0, ui.dp(2), 0, 0) })
        val r = ui.row(ck.apply { layoutParams = LinearLayout.LayoutParams(ui.dp(if (multi) 22 else 24), ui.dp(if (multi) 22 else 24)).apply { rightMargin = ui.dp(14) } }, tx)
        if (o.right != null) r.addView(ui.label(o.right, 13f, ui.sub).apply { setPadding(ui.dp(10), 0, 0, 0); setSingleLine() })
        r.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(12)); r.minimumHeight = ui.dp(52)
        r.background = ui.press(if (on && !multi) ColorDrawable((ui.accent and 0x00FFFFFF) or 0x1A000000) else null)
        return r
    }

    /** 하나 고르기 — selected: 지금 고른 것 (-1 이면 없음). 고르면 바로 닫힘 */
    fun choose(a: Activity, ui: Ui, title: String, opts: List<Opt>, selected: Int = -1, note: String? = null, top: View? = null, onPick: (Int) -> Unit): Dialog {
        val body = ui.col()
        if (top != null) body.addView(top)
        if (note != null) body.addView(ui.label(note, 12.5f, ui.sub).apply { setPadding(ui.dp(20), 0, ui.dp(20), ui.dp(8)) })
        lateinit var d: Dialog
        opts.forEachIndexed { i, o -> body.addView(optRow(a, ui, o, i == selected, false).apply { setOnClickListener { d.dismiss(); onPick(i) } }) }
        d = frame(a, ui, title, body)
        d.show()
        return d
    }
    @JvmName("chooseNames")
    fun choose(a: Activity, ui: Ui, title: String, names: List<String>, selected: Int = -1, onPick: (Int) -> Unit) =
        choose(a, ui, title, names.map { Opt(it) }, selected, onPick = onPick)

    /** 여럿 고르기 — on 을 바꾸며 [확인] 을 누르면 onDone */
    fun multi(a: Activity, ui: Ui, title: String, opts: List<Opt>, on: BooleanArray, ok: String = "확인", note: String? = null, onDone: (BooleanArray) -> Unit): Dialog {
        val body = ui.col()
        if (note != null) body.addView(ui.label(note, 12.5f, ui.sub).apply { setPadding(ui.dp(20), 0, ui.dp(20), ui.dp(8)) })
        val rows = ArrayList<View>()
        fun draw() {
            rows.forEach { body.removeView(it) }; rows.clear()
            opts.forEachIndexed { i, o -> optRow(a, ui, o, on[i], true).also { r -> r.setOnClickListener { on[i] = !on[i]; draw() }; rows += r; body.addView(r) } }
        }
        draw()
        lateinit var d: Dialog
        val bottom = ui.row(
            View(a).apply { layoutParams = ui.lp(0, weight = 1f) },
            ui.button("그만", primary = false) { d.dismiss() }.apply { layoutParams = LinearLayout.LayoutParams(-2, ui.dp(46)).apply { rightMargin = ui.dp(8) } },
            ui.button(ok) { d.dismiss(); onDone(on) }.apply { layoutParams = LinearLayout.LayoutParams(-2, ui.dp(46)) },
        ).apply { setPadding(ui.dp(16), ui.dp(10), ui.dp(16), 0) }
        d = frame(a, ui, title, body, bottom)
        d.show()
        return d
    }
}
