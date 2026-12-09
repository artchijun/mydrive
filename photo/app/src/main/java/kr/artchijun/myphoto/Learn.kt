package kr.artchijun.myphoto

import kotlin.math.cos
import kotlin.math.sqrt

/**
 * "내 폴더가 곧 기준" — 내가 이미 폴더에 나눠 담아 둔 사진에서 배워, 새 사진이 어느 폴더에 갈지 짐작하는 계산
 * (화면·휴대폰 저장소와 떨어진 순수한 계산 — 시험하기 쉽게).
 *   ① 모습: 새 사진과 그 폴더 사진들이 얼마나 닮았나 (그림을 숫자 줄로 바꾼 것끼리의 닮음, 가장 닮은 3장의 평균)
 *   ② 곳: 그 폴더에 가까운 곳(200m 안)에서 찍은 사진이 있나
 *   ③ 때: 그 폴더에 같은 무렵(3시간 안)에 찍은 사진이 있나 — 같은 자리에서 이어 찍은 사진
 * 가장 높은 폴더가 넉넉히 높고 둘째와 차이가 나면 '확실', 어느 정도면 '제안', 아니면 그대로 둠.
 */
object Learn {
    /** 감시하는 폴더: 카메라로 찍은 사진이 들어오는 곳 (이 폴더에 바로 있는 것만) */
    const val WATCH = "DCIM/Camera/"

    /** 폴더에 들어 있는 사진 한 장 (본보기). vec = 길이를 1로 맞춘 숫자 줄, 위치를 모르면 lat = NaN */
    class Example(val folder: String, val vec: FloatArray, val lat: Double, val lon: Double, val taken: Long)
    class Photo(val vec: FloatArray, val lat: Double, val lon: Double, val taken: Long)
    class Score(val folder: String, val look: Float, val place: Boolean, val time: Boolean) {
        val total: Float get() = look + (if (place) PLACE else 0f) + (if (time) TIME else 0f)
    }
    class Guess(val folder: String?, val sure: Boolean, val scores: List<Score>)

    const val PLACE = 0.08f; const val TIME = 0.08f
    private const val NEAR_M = 200.0; private const val SOON_MS = 3 * 3600_000L

    fun dot(a: FloatArray, b: FloatArray): Float { var s = 0f; val n = minOf(a.size, b.size); for (i in 0 until n) s += a[i] * b[i]; return s }
    fun unit(v: FloatArray): FloatArray { val n = sqrt(dot(v, v)); return if (n <= 0f) v else FloatArray(v.size) { v[it] / n } }

    /** 두 곳 사이 거리(m) — 가까운 거리라 평면으로 어림 */
    fun meters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dy = (lat2 - lat1) * 111_320.0
        val dx = (lon2 - lon1) * 111_320.0 * cos(Math.toRadians((lat1 + lat2) / 2))
        return sqrt(dx * dx + dy * dy)
    }

    /** 폴더마다 점수 (높은 것부터) */
    fun scores(p: Photo, examples: List<Example>): List<Score> =
        examples.groupBy { it.folder }.map { (folder, ex) ->
            val top = ex.map { dot(p.vec, it.vec) }.sortedDescending().take(3)
            val place = !p.lat.isNaN() && ex.any { !it.lat.isNaN() && meters(p.lat, p.lon, it.lat, it.lon) <= NEAR_M }
            val time = p.taken > 0 && ex.any { it.taken > 0 && kotlin.math.abs(it.taken - p.taken) <= SOON_MS }
            Score(folder, if (top.isEmpty()) 0f else top.sum() / top.size, place, time)
        }.sortedByDescending { it.total }

    /**
     * 어느 폴더인가. lo 이상이면 제안, hi 이상이고 둘째보다 gap 넘게 앞서면 확실.
     * 본보기가 3장 미만인 폴더는 짐작하지 않음 (한두 장으로는 우연히 닮은 것과 못 가림).
     */
    fun guess(p: Photo, examples: List<Example>, lo: Float = 0.50f, hi: Float = 0.68f, gap: Float = 0.07f): Guess {
        val enough = examples.groupBy { it.folder }.filter { it.value.size >= 3 }.values.flatten()
        val s = scores(p, enough)
        val best = s.firstOrNull() ?: return Guess(null, false, s)
        if (best.total < lo) return Guess(null, false, s)
        val second = s.getOrNull(1)?.total ?: 0f
        return Guess(best.folder, best.total >= hi && best.total - second >= gap, s)
    }

    /** 숫자 줄 ↔ 적어 두는 꼴 (작게: 한 숫자를 1바이트로) */
    fun pack(v: FloatArray) = ByteArray(v.size) { (v[it].coerceIn(-1f, 1f) * 127f).toInt().toByte() }
    fun unpack(b: ByteArray) = unit(FloatArray(b.size) { b[it] / 127f })

    /** 폴더 이름으로 못 쓰는 글자를 뺌 */
    fun clean(name: String): String = name.filter { it !in "\\/:*?\"<>|" && it >= ' ' }.trim().trim('.').trim().take(40)
    /** 경로의 마지막 폴더 이름 ("DCIM/WORK/" → "WORK") */
    fun leaf(rel: String) = rel.trimEnd('/').substringAfterLast('/')

    /** 백업할 폴더 목록(Backup.Settings.buckets 의 꼴)에 이 경로가 들어 있나 */
    fun covered(buckets: Set<String>, rel: String): Boolean = buckets.any { b ->
        when {
            b == "=" -> rel.isEmpty() || rel == "/"
            b.startsWith("=") -> rel == b.removePrefix("=")
            else -> rel.startsWith(b)
        }
    }
}
