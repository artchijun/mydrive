package kr.artchijun.mydrive

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.LinearInterpolator
import android.widget.AbsListView
import android.widget.FrameLayout
import android.widget.ImageView

/**
 * 당겨서 새로 고침 — 목록 맨 위에서 아래로 당겼다 놓으면 [onRefresh].
 *   당기는 동안 둥근 새로 고침 표시가 위에서 내려오며 돌고, 충분히 당기면 짧게 떨림 → 놓으면 도는 채로 기다림.
 *   다 불러오면 [done] 을 불러 표시를 올려 보냄. 덜 당기고 놓으면 그냥 올라감.
 *   (외부 라이브러리 없이 목록의 손가락 움직임만 봄. 목록이 맨 위가 아니면 보통 스크롤 그대로)
 */
class Pull(private val list: AbsListView, box: FrameLayout, private val ui: Ui, private val onRefresh: () -> Unit) {
    private val size = ui.dp(40)
    private val trigger = ui.dp(72).toFloat()        // 이만큼 당기면 놓을 때 새로 고침
    private val maxPull = ui.dp(120).toFloat()
    private val rest = ui.dp(16).toFloat()           // 새로 고치는 동안 머무는 자리 (목록 위 끝에서)
    private val slop = ViewConfiguration.get(list.context).scaledTouchSlop
    private val mark = ImageView(list.context).apply {
        setImageDrawable(Glyph("refresh", ui.accent))
        val p = ui.dp(9); setPadding(p, p, p, p)
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(ui.panel) }
        elevation = ui.dpf(4f); alpha = 0f; translationY = -size.toFloat()
        contentDescription = "새로 고침"
    }
    private var downY = 0f; private var startY = 0f
    private var pulling = false; private var armed = false
    var busy = false; private set
    private var spin: ObjectAnimator? = null

    init {
        box.addView(mark, FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        list.setOnTouchListener { _, ev -> touch(ev) }
    }

    private fun atTop(): Boolean = list.childCount == 0 || (list.firstVisiblePosition == 0 && list.getChildAt(0).top >= list.paddingTop)

    private fun touch(ev: MotionEvent): Boolean {
        if (busy) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downY = ev.y; pulling = false; armed = false }
            MotionEvent.ACTION_MOVE -> {
                if (!pulling) {
                    if (ev.y - downY > slop && atTop()) {
                        pulling = true; startY = ev.y
                        // 목록이 누른 줄을 '눌림'으로 남기거나 길게 누르기로 보지 않게 취소를 알림
                        val c = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                        list.onTouchEvent(c); c.recycle()
                    } else return false
                }
                val d = ((ev.y - startY) * 0.55f).coerceIn(0f, maxPull)
                if (ev.y < startY) { pulling = false; hide(); return false }   // 당기기 시작한 곳보다 위로 밀면 보통 스크롤로
                show(d)
                val now = d >= trigger
                if (now && !armed) list.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                armed = now
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!pulling) return false
                pulling = false
                if (armed && ev.actionMasked == MotionEvent.ACTION_UP) start() else hide()
                return true
            }
        }
        return false
    }

    private fun show(d: Float) {
        mark.animate().cancel()
        mark.translationY = d - size
        mark.alpha = (d / trigger).coerceIn(0f, 1f)
        mark.rotation = d * 2.4f
        mark.scaleX = if (d >= trigger) 1f else 0.85f; mark.scaleY = mark.scaleX
    }

    private fun start() {
        busy = true
        mark.animate().translationY(rest).alpha(1f).scaleX(1f).scaleY(1f).setDuration(150).start()
        spin = ObjectAnimator.ofFloat(mark, View.ROTATION, mark.rotation, mark.rotation + 360f).apply {
            duration = 700; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator(); start()
        }
        onRefresh()
    }

    /** 다 불러왔을 때 (너무 빨리 끝나도 0.4초는 돌아 보여 줌) */
    fun done() {
        if (!busy) return
        mark.postDelayed({ spin?.cancel(); spin = null; busy = false; hide() }, 400)
    }

    private fun hide() {
        mark.animate().translationY(-size.toFloat()).alpha(0f).setDuration(180).start()
    }
}
