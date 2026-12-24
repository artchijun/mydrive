package kr.artchijun.myphoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlipTest {
    private fun t(dx: Float, v: Float) = Flip.target(dx, v, 1080, 3f)
    @Test fun 튕기면_조금만_밀어도_넘어감() { assertEquals(1, t(-60f, -2000f)); assertEquals(-1, t(60f, 2000f)) }
    @Test fun 천천히_놓으면_삼분의일부터() { assertEquals(0, t(-300f, 0f)); assertEquals(1, t(-400f, 0f)); assertEquals(-1, t(400f, 100f)) }
    @Test fun 되돌려_튕기면_제자리() { assertEquals(0, t(-600f, 2000f)); assertEquals(0, t(600f, -2000f)) }
    @Test fun 그대로_붙는_그림() { assertTrue(pastable("a.JPG")); assertTrue(pastable("b.c.png")); assertFalse(pastable("a.heic")); assertFalse(pastable("이름만")) }
}
