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

    @Test fun 처음_가는_곳이_이어지면_여행_새_폴더() {
        val trip = (0 until 40).map { spot(granada, t0 + it * 2 * h, (it % 5) * 0.003) }   // 3일 넘게 40장, 몇백 m 안팎
        val folders = listOf(placed("DCIM/건축학과/", school, t0 - 300 * d))
        val p = Learn.plan(daily(home) + trip, folders).single()
        assertEquals(Learn.TRIP, p.kind)
        assertNull(p.folder)                                  // 건축학과(서울)와 상관없음 → 새 폴더
        assertEquals(40, p.ids.size); assertEquals(trip.first().taken, p.from); assertEquals(trip.last().taken, p.to)
        assertEquals(granada.first, p.lat, 0.01)
        assertTrue(p.days.size >= 3); assertEquals(40, p.days.sumOf { it.ids.size })
    }

    @Test fun 같은_때_같은_곳_사진이_든_폴더로() {
        val trip = (0 until 5).map { spot(site, t0 + it * h) }
        val folders = listOf(placed("DCIM/답사/", site, t0 - 2 * d), placed("DCIM/답사/", site, t0 + 3 * d, 0.002), placed("DCIM/WORK/", school, t0))
        val p = Learn.plan(daily(home) + trip, folders).single()
        assertEquals("DCIM/답사/", p.folder); assertTrue(p.sure)
        assertTrue(p.why.startsWith("같은 때"))
    }

    @Test fun 다른_때_같은_곳_폴더로는_넣지_않고_가본_곳은_여행도_아님() {
        // 몇 해 전 같은 곳 사진이 든 폴더(예: 20221229 제주도여행)에 이번 사진을 넣지 않음
        val folders = (0 until 4).map { placed("DCIM/20221229 제주도여행/", site, t0 - 400 * d) }
        assertTrue(Learn.plan((0 until 5).map { spot(site, t0 + it * h) }, folders).isEmpty())
        // 사흘 동안 30장이어도 전에 가 본 곳이라 여행으로 보지 않음
        assertTrue(Learn.plan((0 until 30).map { spot(site, t0 + it * 3 * h) }, folders).isEmpty())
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

    @Test fun 여행이_끊기면_다른_묶음이고_두번째는_가_본_곳() {
        val a = (0 until 25).map { spot(granada, t0 + it * 2 * h) }
        val b = (0 until 25).map { spot(granada, t0 + 10 * d + it * 2 * h) }   // 열흘 뒤 다시 → 이미 가 본 곳
        val p = Learn.plan(a + b, emptyList()).single()
        assertEquals(a.map { it.id }, p.ids)
        // 하루라도 20장 넘으면 여행, 19장이면 아님
        assertEquals(Learn.TRIP, Learn.plan((0 until 25).map { spot(granada, t0 + it * 10 * 60_000L) }, emptyList()).single().kind)
        assertTrue(Learn.plan((0 until 19).map { spot(granada, t0 + it * 10 * 60_000L) }, emptyList()).isEmpty())
    }

    private val lab = 48.7450 to 9.1050        // 연구소 (집에서 7km)
    @Test fun 곳_규칙은_곳마다_카드_하나() {
        val rule = Learn.Rule(7, lab.first, lab.second, listOf("DCIM/연구소/"))
        val july = (0 until 3).map { spot(lab, t0 + it * d) }
        val aug = (0 until 2).map { spot(lab, t0 + 30 * d + it * d, 0.005) }   // 500m쯤 떨어져도 규칙 안
        val far = spot(home, t0)                                              // 규칙 밖
        val plans = Learn.plan(july + aug + far, emptyList(), listOf(rule))
        val p = plans.single()                                                  // 달이 달라도 한 장
        assertTrue(p.kind == Learn.RULE && p.folder == "DCIM/연구소/" && p.sure && p.ruleId == 7L)
        assertEquals((july + aug).map { it.id }, p.ids)
        assertEquals(5, p.days.size); assertTrue(p.days.all { it.pick == "DCIM/연구소/" })
    }

    @Test fun 곳_규칙_폴더_여럿이면_날짜마다_고름() {
        val rule = Learn.Rule(1, lab.first, lab.second, listOf("DCIM/답사/", "DCIM/강의/"))
        val d1 = (0 until 3).map { spot(lab, t0 + it * h) }
        val d2 = (0 until 2).map { spot(lab, t0 + 15 * d + it * h) }
        val folders = listOf(placed("DCIM/강의/", lab, t0 + 2 * d), placed("DCIM/답사/", lab, t0 - 60 * d), placed("DCIM/강의/", school, t0 + 15 * d),
            placed("DCIM/강의/", lab, t0 - 100 * d))
        val p = Learn.plan(d1 + d2, folders, listOf(rule)).single()
        assertNull(p.folder); assertEquals(listOf("DCIM/강의/", "DCIM/답사/"), p.cands)   // 이 곳 사진이 많은 폴더부터 (강의 2장, 답사 1장); assertFalse(p.sure)
        assertEquals(listOf("DCIM/강의/", null), p.days.map { it.pick })     // 첫날은 강의(이틀 뒤 같은 곳 사진), 둘째 날은 근거 없음
        assertEquals(d1.map { it.id }, p.days[0].ids)
    }

    @Test fun 같은_때_폴더가_규칙보다_먼저() {
        val rule = Learn.Rule(1, lab.first, lab.second, listOf("DCIM/연구소/"))
        val ss = (0 until 3).map { spot(lab, t0 + it * h) }
        val folders = listOf(placed("DCIM/워크숍/", lab, t0 + h), placed("DCIM/워크숍/", lab, t0 + 2 * h))
        val p = Learn.plan(ss, folders, listOf(rule)).single()
        assertEquals(Learn.SAME, p.kind); assertEquals("DCIM/워크숍/", p.folder)
    }

    @Test fun 짝_찾기() {
        val lab2 = 48.40 to 9.98
        // 연구소 폴더: 두 연구소에서 여러 날, 행사 폴더(사흘)는 셈에서 빠짐
        val f = (0 until 6).map { placed("DCIM/연구소/", lab, t0 + it * d, 0.001 * (it % 3), ) } +
                (0 until 2).map { placed("DCIM/답사/", lab, t0 + it * 40 * d) } +
                (0 until 5).map { placed("DCIM/연구소/", lab2, t0 + 60 * d + it * d) } +
                (0 until 9).map { placed("DCIM/20250712 행사/", lab, t0 + it * h) } +
                (0 until 8).map { placed("DCIM/집/", home, t0 + it * 3 * h) }        // 하루뿐 → 후보 아님
        val hs = Learn.pairs(f, emptyList())
        assertEquals(2, hs.size)
        assertEquals(listOf("DCIM/연구소/" to 6), hs[0].folders)               // 답사 2장은 3장 미만
        assertEquals(lab.first, hs[0].lat, 0.01)
        assertTrue(hs[0].sample.isNotEmpty())
        // 이미 규칙이 있는 곳은 건너뜀
        assertEquals(1, Learn.pairs(f, listOf(lab)).size)
    }

    @Test fun 거리와_이름() {
        assertEquals(111.3, Learn.meters(37.0, 127.0, 37.001, 127.0), 1.0)
        assertEquals("WORK", Learn.leaf("DCIM/WORK/"))
        assertEquals("음식", Learn.clean("  음/식:* "))
        assertTrue(Learn.covered(setOf("DCIM/Camera/"), "DCIM/Camera/a/")); assertFalse(Learn.covered(setOf("DCIM/Camera/"), "DCIM/WORK/"))
    }
}
