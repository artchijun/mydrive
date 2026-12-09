package kr.artchijun.myphoto

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.widget.ScrollView

/**
 * 잡아 끌 수 있는 스크롤 손잡이가 달린 스크롤 화면.
 * 내용이 화면 두 장보다 길 때만 오른쪽에 손잡이가 보이고, 오른쪽 가장자리(손가락 폭)를 누른 채 끌면 그 자리로 바로 감.
 * 가만히 두면 흐려짐.
 */
class GripScroll(ctx: Context) : ScrollView(ctx) {
    private val dp = resources.displayMetrics.density
    private val zone = 28 * dp            // 손잡이를 잡는 폭
    private val th = 56 * dp              // 손잡이 높이
    private var drag = false
    private var moved = 0L
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF8A8F98.toInt() }

    init { isVerticalScrollBarEnabled = false; setWillNotDraw(false) }

    private fun range() = (getChildAt(0)?.height ?: 0) - height
    private fun long() = range() > height
    private fun grab(e: MotionEvent) = e.actionMasked == MotionEvent.ACTION_DOWN && long() && e.x >= width - zone

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        if (grab(e)) { drag = true; follow(e); return true }
        return super.onInterceptTouchEvent(e)
    }

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!drag && grab(e)) drag = true
        if (drag) {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> { parent?.requestDisallowInterceptTouchEvent(true); follow(e) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { drag = false; poke() }
            }
            return true
        }
        return super.onTouchEvent(e)
    }

    private fun follow(e: MotionEvent) {
        val f = ((e.y - th / 2) / (height - th)).coerceIn(0f, 1f)
        scrollTo(0, (f * range()).toInt()); poke()
    }
    private fun poke() { moved = System.currentTimeMillis(); invalidate(); postDelayed({ invalidate() }, 1600) }

    override fun onScrollChanged(l: Int, t: Int, ol: Int, ot: Int) { super.onScrollChanged(l, t, ol, ot); poke() }

    override fun draw(c: Canvas) {
        super.draw(c)
        if (!long()) return
        val active = drag || System.currentTimeMillis() - moved < 1500
        paint.alpha = if (drag) 230 else if (active) 170 else 70
        val w = (if (drag) 10 else if (active) 6 else 4) * dp
        val top = scrollY + (height - th) * scrollY.toFloat() / range()
        val right = width - 3 * dp
        c.drawRoundRect(right - w, top, right, top + th, w / 2, w / 2, paint)
    }
}
