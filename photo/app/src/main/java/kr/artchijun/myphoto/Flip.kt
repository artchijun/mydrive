package kr.artchijun.myphoto

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * 옆으로 넘기는 바탕 층: 지금 장이 손가락을 따라 밀리고, 옆 장이 바로 이어져 들어옴. 놓으면 넘어가거나 제자리로 돌아감.
 * 첫 장·마지막 장에서는 뻑뻑하게 조금만 밀림. 넘어가는 중에 또 밀면 바로 마무리하고 다음 것을 이어서 넘김.
 */
class Flip(ctx: Context) : FrameLayout(ctx) {
    var canDrag: () -> Boolean = { true }
    /** 옆 장 만들기 (-1 앞, 1 뒤). 없으면 null */
    var side: (Int) -> View? = { null }
    var onStart: () -> Unit = {}
    /** 넘어감: 방향, 들어온 장 */
    var onTurn: (Int, View) -> Unit = { _, _ -> }
    /** 더 넘길 장이 없음 */
    var onEdge: (Int) -> Unit = {}

    private var page: View? = null
    private var prev: View? = null; private var next: View? = null
    private var made = false
    private var dx = 0f; private var pull = 0f   // 장이 밀린 거리 · 손가락이 민 거리 (끝 장에서는 서로 다름)
    private var anim: ValueAnimator? = null
    private var dragging = false; private var blocked = false
    private var id = 0; private var downX = 0f; private var downY = 0f; private var from = 0f
    private var vt: VelocityTracker? = null
    private val vc = ViewConfiguration.get(ctx)
    private val slop = vc.scaledTouchSlop
    private val gap = 16 * resources.displayMetrics.density

    /** 새 장으로 바꿈 (옆 장들은 버리고 다음에 밀 때 새로 만듦) */
    fun setPage(v: View) {
        removeAllViews(); page = v; prev = null; next = null; made = false; dx = 0f
        addView(v, LayoutParams(-1, -1))
    }
    /** 아직 쓰이는 옆 장인지 (다른 스레드에서도 물음) */
    fun isSide(v: View) = v === prev || v === next || !made
    /** 길게 눌러 메뉴가 뜸: 손을 뗄 때까지 넘기지 않음 */
    fun hold() { blocked = true }

    private fun makeSides() {
        if (made) return
        prev = side(-1); next = side(1); made = true
        for (v in listOf(prev, next)) if (v != null) addView(v, LayoutParams(-1, -1))
        place()
    }
    private fun place() {
        page?.translationX = dx
        prev?.translationX = dx - width - gap; next?.translationX = dx + width + gap
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                anim?.end()   // 넘어가던 중이면 바로 마무리 — 이 뒤의 누름은 새 장이 받음
                dragging = false; blocked = false
                id = e.getPointerId(0); downX = e.x; downY = e.y
                vt?.recycle(); vt = VelocityTracker.obtain(); vt?.addMovement(e)
            }
            MotionEvent.ACTION_POINTER_DOWN -> blocked = true   // 두 손가락: 확대
            MotionEvent.ACTION_MOVE -> { vt?.addMovement(e); return tryStart(e) }
        }
        return false
    }
    private fun tryStart(e: MotionEvent): Boolean {
        if (dragging) return true
        if (blocked || e.pointerCount > 1 || width == 0) return false
        val mx = e.x - downX; val my = e.y - downY
        if (abs(mx) <= slop || abs(mx) < abs(my) * 1.2f || !canDrag()) return false
        dragging = true; from = downX + if (mx > 0) slop else -slop   // 튀지 않게 문턱만큼 빼고 시작
        pull = 0f; makeSides(); onStart()
        return true
    }

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_MOVE -> {
                vt?.addMovement(e)
                if (tryStart(e)) {
                    val i = e.findPointerIndex(id); if (i < 0) return true
                    val d = e.getX(i) - from; pull = d
                    dx = if (d > 0 && prev == null || d < 0 && next == null) d * 0.25f else d
                    place()
                }
            }
            MotionEvent.ACTION_POINTER_UP -> if (dragging && e.getPointerId(e.actionIndex) == id) release(e)
            MotionEvent.ACTION_UP -> release(e)
            MotionEvent.ACTION_CANCEL -> if (dragging) { dragging = false; settle(0, 0f) }
        }
        return true
    }
    private fun release(e: MotionEvent) {
        if (!dragging) return
        dragging = false
        vt?.addMovement(e); vt?.computeCurrentVelocity(1000, vc.scaledMaximumFlingVelocity.toFloat())
        val v = vt?.getXVelocity(id) ?: 0f
        val t = target(pull, v, width, resources.displayMetrics.density)
        val has = if (t < 0) prev != null else next != null
        if (t != 0 && !has) onEdge(t)
        settle(if (has) t else 0, v)
    }
    /** t 방향으로 마저 넘기거나 (0 이면) 제자리로 */
    private fun settle(t: Int, v: Float) {
        val to = -t * (width + gap)
        val left = abs(to - dx)
        // 빠르게 튕기면 그 빠르기에 맞춰 짧게
        val ms = if (abs(v) > 1f) (left / abs(v) * 1000 * 2).toLong().coerceIn(120, 260) else 240L
        anim = ValueAnimator.ofFloat(dx, to).apply {
            duration = ms; interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { a -> dx = a.animatedValue as Float; place() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: Animator) {
                    anim = null
                    val into = if (t < 0) prev else if (t > 0) next else null
                    if (into != null) onTurn(t, into)
                }
            })
            start()
        }
    }

    companion object {
        /** 놓았을 때 갈 곳: -1 앞, 1 뒤, 0 제자리. 튕긴 방향이 민 방향과 같으면 조금만 밀어도 넘어가고, 되돌려 튕기면 제자리 */
        fun target(dx: Float, v: Float, width: Int, density: Float): Int {
            val dir = if (dx < 0) 1 else -1
            if (abs(v) > 350 * density) return if (abs(dx) > 1f && (v < 0) == (dx < 0)) dir else 0
            return if (abs(dx) > width / 3f) dir else 0
        }
    }
}
