package kr.artchijun.myphoto

import org.junit.Assert.assertEquals
import org.junit.Test

/** EXIF 방향 값대로 돌리면 왼쪽 위 점이 규격대로의 자리에 오는지 */
class TurnTest {
    /** 저장된 그림의 네 귀퉁이 중 (x,y) 가 바로 세운 뒤 어디로 가나 (단위 정사각형, 가운데가 0,0) */
    private fun go(o: Int, x: Int, y: Int): Pair<Int, Int> {
        val (deg, flip) = Thumbs.turnOf(o)
        var a = if (flip) -x else x; var b = y
        repeat(deg / 90) { val t = a; a = -b; b = t }   // 화면 좌표(y 아래)에서 시계 방향 90도
        return a to b
    }
    // 규격: 방향 값마다 저장된 0행·0열이 보일 때의 어느 쪽인가 (-1 = 위/왼쪽)
    @Test fun corners() {
        val tl = mapOf(1 to (-1 to -1), 2 to (1 to -1), 3 to (1 to 1), 4 to (-1 to 1), 5 to (-1 to -1), 6 to (1 to -1), 7 to (1 to 1), 8 to (-1 to 1))
        val tr = mapOf(1 to (1 to -1), 2 to (-1 to -1), 3 to (-1 to 1), 4 to (1 to 1), 5 to (-1 to 1), 6 to (1 to 1), 7 to (1 to -1), 8 to (-1 to -1))
        for (o in 1..8) { assertEquals("왼쪽 위 $o", tl[o], go(o, -1, -1)); assertEquals("오른쪽 위 $o", tr[o], go(o, 1, -1)) }
    }
}
