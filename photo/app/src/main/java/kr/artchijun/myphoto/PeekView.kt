package kr.artchijun.myphoto

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView
import kotlin.math.abs
import kotlin.math.min

/**
 * 크게 보기용 사진: 두 손가락으로 키우기(1~6배), 두 번 누르면 2.5배/원래대로, 키운 채 끌면 옮겨 보기,
 * 원래 크기에서 옆으로 밀면 앞·뒤 사진(onSwipe), 한 번 누르면 onTap (글·단추 감추기).
 */
class PeekView(ctx: Context) : ImageView(ctx) {
    private val m = Matrix()
    private var sc = 1f
    var onSwipe: ((Int) -> Unit)? = null
    var onTap: (() -> Unit)? = null

    init { scaleType = ScaleType.MATRIX }

    private val sg: ScaleGestureDetector = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val f = (sc * d.scaleFactor).coerceIn(1f, 6f) / sc
            sc *= f; m.postScale(f, f, d.focusX, d.focusY); fix(); return true
        }
    })
    private val gd: GestureDetector = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (sc > 1.01f) { m.postTranslate(-dx, -dy); fix() }
            return true
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (sc <= 1.01f && abs(vx) > abs(vy) && abs(vx) > 600) onSwipe?.invoke(if (vx < 0) 1 else -1)
            return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (sc > 1.01f) reset() else { sc = 2.5f; m.postScale(2.5f, 2.5f, e.x, e.y); fix() }
            return true
        }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { onTap?.invoke(); return true }
    })

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        sg.onTouchEvent(e)
        if (!sg.isInProgress) gd.onTouchEvent(e)
        return true
    }
    override fun setImageBitmap(bm: Bitmap?) { super.setImageBitmap(bm); reset() }
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); reset() }

    /** 화면에 꼭 맞게 */
    fun reset() {
        val d = drawable ?: return
        if (width == 0 || d.intrinsicWidth <= 0) return
        val s = min(width.toFloat() / d.intrinsicWidth, height.toFloat() / d.intrinsicHeight)
        sc = 1f; m.reset(); m.postScale(s, s)
        m.postTranslate((width - d.intrinsicWidth * s) / 2, (height - d.intrinsicHeight * s) / 2)
        imageMatrix = m
    }
    /** 사진이 화면 밖으로 밀려나지 않게 (화면보다 작으면 가운데) */
    private fun fix() {
        val d = drawable ?: return
        val r = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat()); m.mapRect(r)
        val dx = when { r.width() <= width -> (width - r.width()) / 2 - r.left; r.left > 0 -> -r.left; r.right < width -> width - r.right; else -> 0f }
        val dy = when { r.height() <= height -> (height - r.height()) / 2 - r.top; r.top > 0 -> -r.top; r.bottom < height -> height - r.bottom; else -> 0f }
        m.postTranslate(dx, dy); imageMatrix = m
    }
}
