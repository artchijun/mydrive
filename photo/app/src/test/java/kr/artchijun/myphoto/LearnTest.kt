package kr.artchijun.myphoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LearnTest {
    private val h = 3_600_000L; private val d = 24 * h
    private val t0 = 1_752_300_000_000L          // 2025년 7월
    private val nan = Double.NaN
    // 곳: 집(슈투트가르트), 학교(서울시립대), 그라나다, 다른 답사지
    private val home = 48.7758 to 9.1829
    private val school = 37.5838 to 127.0590
    private val granada = 37.1761 to -3.5881
    private val site = 48.40 to 9.98             // 울름 근처 (집에서 80km)
    private var nid = 1L
    private fun spot(p: Pair<Double, Double>, t: Long, dx: Double = 0.0) = Learn.Spot(nid++, p.first + dx, p.second + dx, t)
    private fun placed(f: String, p: Pair<Double, Double>, t: Long, dx: Double = 0.0) = Learn.Placed(f, p.first + dx, p.second + dx, t)
    /** 집에서 30일 동안 날마다 찍은 사진 (집이 '자주 가는 곳'이 되게) */
    private fun daily(p: Pair<Double, Double>) = (0 until 30).map { spot(p, t0 - 100 * d + it * d) }

    @Test fun 처음_가는_여행은_그대로_두고_켜면_새_폴더() {
        val trip = (0 until 40).map { spot(granada, t0 + it * 2 * h, (it % 5) * 0.003) }   // 3일 동안 40장, 몇백 m 안팎
        val folders = listOf(placed("DCIM/건축학과/", school, t0 - 300 * d))
        assertTrue(Learn.plan(daily(home) + trip, folders).isEmpty())   // 기본: 여행마다 폴더를 만들지 않음
        val plans = Learn.plan(daily(home) + trip, folders, newFolders = true)
        assertEquals(1, plans.size)
        val p = plans[0]
        assertNull(p.folder)                                  // 건축학과(서울)와 상관없음 → 새 폴더
        assertEquals(40, p.ids.size); assertEquals(trip.first().taken, p.from); assertEquals(trip.last().taken, p.to)
        assertEquals(granada.first, p.lat, 0.01)
    }

    @Test fun 같은_때_같은_곳_사진이_든_폴더로() {
        val trip = (0 until 5).map { spot(site, t0 + it * h) }
        val folders = listOf(placed("DCIM/답사/", site, t0 - 2 * d), placed("DCIM/답사/", site, t0 + 3 * d, 0.002), placed("DCIM/WORK/", school, t0))
        val p = Learn.plan(daily(home) + trip, folders).single()
        assertEquals("DCIM/답사/", p.folder); assertTrue(p.sure)
        assertTrue(p.why.startsWith("같은 때"))
    }

    @Test fun 다른_때_같은_곳_폴더로는_넣지_않음() {
        // 몇 해 전 같은 곳 사진이 든 폴더(예: 20221229 제주도여행)에 이번 여행 사진을 넣지 않음 → 장수가 넉넉하면 새 폴더
        val folders = (0 until 4).map { placed("DCIM/20221229 제주도여행/", site, t0 - 400 * d) }
        assertTrue(Learn.plan((0 until 5).map { spot(site, t0 + it * h) }, folders).isEmpty())
        assertTrue(Learn.plan((0 until 15).map { spot(site, t0 + it * h) }, folders).isEmpty())
        val p = Learn.plan((0 until 15).map { spot(site, t0 + it * h) }, folders, newFolders = true).single()
        assertNull(p.folder)
    }

    @Test fun 두_폴더가_비슷하면_고르지_않고_적으면_그대로() {
        val trip = (0 until 5).map { spot(site, t0 + it * h) }
        val tie = listOf(placed("DCIM/A/", site, t0), placed("DCIM/A/", site, t0), placed("DCIM/B/", site, t0), placed("DCIM/B/", site, t0))
        assertTrue(Learn.plan(trip, tie).isEmpty())           // A 2장, B 2장 → 못 고름, 5장은 새 폴더로도 모자람 → 그대로
    }

    @Test fun 자주_가는_곳은_그날_넣어_둔_폴더만() {
        val days = daily(home)
        // 집 사진이 '하연' 폴더에 있지만 다른 날 것 → 집 사진을 하연으로 몰지 않음
        val oldKid = listOf(placed("DCIM/하연/", home, t0 - 200 * d), placed("DCIM/하연/", home, t0 - 201 * d), placed("DCIM/하연/", home, t0 - 202 * d))
        assertTrue(Learn.plan(days, oldKid).isEmpty())
        // 그날 집에서 찍은 사진을 하연에 2장 넣어 두었으면 → 그날 나머지 집 사진을 하연으로
        val party = (0 until 6).map { spot(home, t0 + it * 20 * 60_000L) }
        val sameDay = listOf(placed("DCIM/하연/", home, t0 + 10 * 60_000L), placed("DCIM/하연/", home, t0 + 50 * 60_000L))
        val p = Learn.plan(days + party, sameDay).single()
        assertEquals("DCIM/하연/", p.folder); assertEquals(party.map { it.id }, p.ids); assertTrue(p.sure)
    }

    @Test fun 위치_없는_사진은_건드리지_않음() {
        val noGps = (0 until 50).map { Learn.Spot(nid++, nan, nan, t0 + it * h) } + (0 until 20).map { Learn.Spot(nid++, 0.0, 0.0, t0 + it * h) }
        assertTrue(Learn.plan(noGps, emptyList()).isEmpty())
    }

    @Test fun 여행이_끊기면_다른_묶음() {
        val a = (0 until 15).map { spot(granada, t0 + it * h) }
        val b = (0 until 15).map { spot(granada, t0 + 10 * d + it * h) }   // 열흘 뒤 다시 → 다른 묶음
        assertEquals(2, Learn.plan(a + b, emptyList(), newFolders = true).size)
    }

    @Test fun 거리와_이름() {
        assertEquals(111.3, Learn.meters(37.0, 127.0, 37.001, 127.0), 1.0)
        assertEquals("WORK", Learn.leaf("DCIM/WORK/"))
        assertEquals("음식", Learn.clean("  음/식:* "))
        assertTrue(Learn.covered(setOf("DCIM/Camera/"), "DCIM/Camera/a/")); assertFalse(Learn.covered(setOf("DCIM/Camera/"), "DCIM/WORK/"))
    }
}
