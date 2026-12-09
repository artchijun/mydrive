package kr.artchijun.myphoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LearnTest {
    private fun v(vararg x: Float) = Learn.unit(floatArrayOf(*x))
    private val nan = Double.NaN
    /** 시험용: 세 칸짜리 숫자 줄에 맞는 기준값 (실제 기준값은 1024칸짜리 그림 비교 모델에 맞춘 것이라 여기 숫자와 안 맞음) */
    private fun g(p: Learn.Photo, ex: List<Learn.Example>) = Learn.guess(p, ex, 0.5f, 0.68f, 0f, 0.07f)
    private fun ex(folder: String, vec: FloatArray, lat: Double = nan, lon: Double = nan, taken: Long = 0) = Learn.Example(folder, vec, lat, lon, taken)
    // 로봇 사진은 첫 축, 아이 사진은 둘째 축, 문서는 셋째 축 쪽이라고 치자
    private val base = listOf(
        ex("DCIM/ROBOT/", v(1f, 0.1f, 0f)), ex("DCIM/ROBOT/", v(1f, 0f, 0.1f)), ex("DCIM/ROBOT/", v(0.9f, 0.1f, 0.1f)),
        ex("DCIM/하연/", v(0.1f, 1f, 0f)), ex("DCIM/하연/", v(0f, 1f, 0.1f)), ex("DCIM/하연/", v(0.1f, 0.9f, 0f)),
        ex("DCIM/문서보관/", v(0f, 0.1f, 1f)), ex("DCIM/문서보관/", v(0.1f, 0f, 1f)), ex("DCIM/문서보관/", v(0f, 0f, 1f)),
    )

    @Test fun 닮은_폴더를_고름() {
        val g = g(Learn.Photo(v(1f, 0.05f, 0.05f), nan, nan, 0), base)
        assertEquals("DCIM/ROBOT/", g.folder); assertTrue(g.sure)
        assertEquals("DCIM/하연/", g(Learn.Photo(v(0f, 1f, 0f), nan, nan, 0), base).folder)
    }
    @Test fun 애매하면_제안만_아주_다르면_그대로() {
        val mid = g(Learn.Photo(v(1f, 0.9f, 0f), nan, nan, 0), base)     // 로봇과 아이 사이
        assertEquals("DCIM/ROBOT/", mid.folder); assertFalse(mid.sure)             // 둘째와 차이가 작음 → 제안은 하되 확실하지 않음
        assertNull(Learn.guess(Learn.Photo(v(1f, 0.9f, 0f), nan, nan, 0), base, 0.5f, 0.68f, 0.2f, 0.3f).folder)   // 둘째보다 넉넉히 앞서야 한다고 하면 → 제안하지 않음
        assertNull(g(Learn.Photo(v(-1f, -1f, -1f), nan, nan, 0), base).folder)   // 어느 폴더와도 안 닮음
        assertNull(g(Learn.Photo(v(1f, 0f, 0f), nan, nan, 0), emptyList()).folder)
    }
    @Test fun 본보기가_적은_폴더는_짐작하지_않음() {
        val few = base + ex("DCIM/토끼/", v(0.6f, 0.6f, 0.6f)) + ex("DCIM/토끼/", v(0.6f, 0.6f, 0.6f))
        val g = g(Learn.Photo(v(0.6f, 0.6f, 0.6f), nan, nan, 0), few)
        assertTrue(g.folder != "DCIM/토끼/")
    }
    @Test fun 곳과_때가_가까우면_더_쳐_줌() {
        val t = 1_700_000_000_000L
        val ex2 = base + ex("DCIM/수업/", v(1f, 0.2f, 0f), 37.5838, 127.0590, t) + ex("DCIM/수업/", v(1f, 0.3f, 0f), 37.5839, 127.0591, t) + ex("DCIM/수업/", v(0.9f, 0.2f, 0.1f), 37.5838, 127.0589, t)
        val far = g(Learn.Photo(v(1f, 0.1f, 0f), 48.74, 9.10, t + 90 * 86400_000L), ex2)      // 다른 곳·다른 때 → 모습만
        assertEquals("DCIM/ROBOT/", far.folder)
        val near = g(Learn.Photo(v(1f, 0.1f, 0f), 37.58385, 127.05905, t + 3600_000L), ex2)   // 같은 곳·같은 무렵 → 수업
        assertEquals("DCIM/수업/", near.folder)
        val s = near.scores.first(); assertTrue(s.place && s.time)
    }
    @Test fun 거리와_적어_두기() {
        assertEquals(111.3, Learn.meters(37.0, 127.0, 37.001, 127.0), 1.0)
        val a = v(0.3f, -0.5f, 0.8f); val b = Learn.unpack(Learn.pack(a))
        assertTrue(Learn.dot(a, b) > 0.999f)
        // 실제 크기(1024칸): 칸마다 값이 작아도 적었다 읽으면 거의 그대로여야 함
        val rnd = java.util.Random(7); val big = Learn.unit(FloatArray(1024) { rnd.nextGaussian().toFloat() }); val other = Learn.unit(FloatArray(1024) { rnd.nextGaussian().toFloat() })
        assertTrue(Learn.dot(big, Learn.unpack(Learn.pack(big))) > 0.995f)
        assertEquals(Learn.dot(big, other), Learn.dot(big, Learn.unpack(Learn.pack(other))), 0.01f)
        assertEquals("WORK", Learn.leaf("DCIM/WORK/"))
        assertEquals("음식", Learn.clean("  음/식:* "))
        assertTrue(Learn.covered(setOf("DCIM/Camera/"), "DCIM/Camera/a/")); assertFalse(Learn.covered(setOf("DCIM/Camera/"), "DCIM/WORK/"))
    }
    @Test fun 새_폴더감_찾기() {
        val h = 3600_000L; val t = 1_700_000_000_000L
        val items = ArrayList<Learn.Loose>()
        // 하루 답사: 30분 간격 7장, 같은 곳
        for (i in 0 until 7) items += Learn.Loose(100L + i, v(1f, i * 0.3f, 0.2f), 48.74 + i * 0.0005, 9.10, t + i * h / 2)
        // 열흘 뒤 드문드문 찍은, 서로 닮은 사진 6장 (하루 한 장)
        for (i in 0 until 6) items += Learn.Loose(200L + i, v(0f, 0.05f * i, 1f), nan, nan, t + 10 * 24 * h + i * 24 * h)
        // 제각각인 사진 3장
        items += Learn.Loose(300, v(1f, 0f, 0f), nan, nan, t + 40 * 24 * h); items += Learn.Loose(301, v(0f, 1f, 0f), nan, nan, t + 50 * 24 * h); items += Learn.Loose(302, v(-1f, 0f, 0f), nan, nan, t + 60 * 24 * h)
        val g = Learn.groups(items)
        assertEquals(2, g.size)
        assertEquals((100L..106L).toList(), g[0].ids.sorted()); assertEquals("같은 때 · 같은 곳", g[0].why)
        assertEquals((200L..205L).toList(), g[1].ids.sorted()); assertEquals("닮은 사진", g[1].why)
        // 같은 무렵이라도 곳이 멀어지면 끊음 (5장 + 5장 → 둘 다 모자람)
        val split = (0 until 10).map { Learn.Loose(it.toLong(), v(it.toFloat(), 1f, -it.toFloat()), if (it < 5) 48.74 else 48.90, 9.10, t + it * h / 4) }
        assertTrue(Learn.groups(split).none { it.why.startsWith("같은 때") })
        assertTrue(Learn.groups(emptyList()).isEmpty())
    }
}
