package kr.artchijun.myphoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SortRulesTest {
    @Test fun 기준_적고_읽기() {
        val m = SortRules.parse("food=음식\ndoc=내 문서\nzzz=모름\npeople=\n엉뚱한 줄")
        assertEquals(mapOf("food" to "음식", "doc" to "내 문서"), m)   // 모르는 종류·빈 폴더 이름은 버림
        assertEquals(m, SortRules.parse(SortRules.format(m)))
        assertTrue(SortRules.parse("").isEmpty())
    }
    @Test fun 폴더_이름과_담을_곳() {
        assertEquals("음식", SortRules.clean("  음/식:* "))
        assertEquals("", SortRules.clean(" .. "))
        assertEquals("DCIM/Camera/음식/", SortRules.target("DCIM/Camera", "음식"))
        assertEquals("Pictures/Myphoto/문서/", SortRules.target("/Pictures/Myphoto/", "문서"))
        assertEquals("DCIM/Camera", SortRules.base("Download/x"))        // 사진을 둘 수 없는 곳 → 카메라 폴더
        assertEquals("DCIM/Camera", SortRules.base("../../etc"))
        assertEquals("DCIM/a", SortRules.base("DCIM/../a"))
    }
    @Test fun 켜_둔_종류만_옮김() {
        val rules = mapOf("food" to "음식", "doc" to "문서")
        val food = listOf("Food" to 0.93f, "Tableware" to 0.7f)
        assertEquals("food", SortRules.decide(rules, food, 1.0f))
        assertNull(SortRules.decide(rules, listOf("Sky" to 0.9f, "Mountain" to 0.8f), 1.0f))     // 풍경은 켜지 않음 → 그대로
        assertNull(SortRules.decide(rules, listOf("Food" to 0.7f), 1.0f))                         // 확실하지 않음 → 그대로
        assertEquals("food", SortRules.decide(rules, listOf("Food" to 0.7f), 0.7f))               // '보통'이면 옮김
        assertNull(SortRules.decide(rules, listOf("Sky" to 0.9f, "Cloud" to 0.8f, "Food" to 0.9f), 1.0f))   // 가장 그럴듯한 것이 풍경이면 음식으로 옮기지 않음
        assertNull(SortRules.decide(emptyMap(), food, 1.0f))
    }
    @Test fun 백업_폴더에_들어_있나() {
        assertTrue(SortRules.covered(setOf("DCIM/Camera/"), "DCIM/Camera/"))
        assertTrue(SortRules.covered(setOf("DCIM/Camera/"), "DCIM/Camera/음식/"))               // 하위 폴더까지
        assertFalse(SortRules.covered(setOf("=DCIM/Camera/"), "DCIM/Camera/음식/"))             // 바로 있는 파일만 고른 경우
        assertFalse(SortRules.covered(setOf("DCIM/Camera/"), "Pictures/Myphoto/음식/"))
        assertFalse(SortRules.covered(emptySet(), "DCIM/Camera/"))
    }
}
