package kr.artchijun.myphoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 사진 정리의 동영상: 위치 글 읽기, 위치 없는 동영상이 앞뒤 사진의 위치를 빌리기 */
class SortVideoTest {
    @Test fun iso6709() {
        assertEquals(37.5665 to 126.978, Sort.iso6709("+37.5665+126.9780/"))
        assertEquals(-33.8688 to 151.2093, Sort.iso6709("-33.8688+151.2093+012.300/"))
        assertEquals(48.7758 to 9.1829, Sort.iso6709("+48.7758+009.1829/"))
        assertNull(Sort.iso6709(""))
        assertNull(Sort.iso6709("+99.0+10.0/"))
    }

    @Test fun borrowNearPhoto() {
        val nan = doubleArrayOf(Double.NaN, Double.NaN)
        val m = 60_000L
        val out = Sort.borrowForTest(listOf(
            Triple(1000 * m, false, doubleArrayOf(37.5, 127.0)),   // 사진 (서울)
            Triple(1020 * m, true, nan),                            // 20분 뒤 동영상 → 서울
            Triple(1100 * m, false, doubleArrayOf(48.7, 9.1)),      // 사진 (슈투트가르트)
            Triple(1090 * m, true, nan),                            // 10분 앞 동영상 → 더 가까운 슈투트가르트
            Triple(2000 * m, true, nan),                            // 앞뒤 30분 안에 사진 없음 → 그대로
            Triple(1005 * m, false, nan),                           // 위치 없는 사진은 빌리지 않음
        ))
        assertEquals(37.5 to 127.0, out[1])
        assertEquals(48.7 to 9.1, out[3])
        assertTrue(out[4].first.isNaN())
        assertTrue(out[5].first.isNaN())
    }
}
