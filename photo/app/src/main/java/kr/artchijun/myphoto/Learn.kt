package kr.artchijun.myphoto

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * 사진 정리의 기준 — "어디서 찍었나"가 첫째 (화면·휴대폰 저장소와 떨어진 순수한 계산 — 시험하기 쉽게).
 *   ① 위치가 없는 사진은 건드리지 않음 (억지로 다 나누지 않음)
 *   ② 자주 가는 곳(집·학교처럼 여러 날 사진을 찍은 곳): 그날(6시간 안) 같은 곳 사진을 이미 어느 폴더에 넣어 두었을 때만 그 폴더로
 *   ③ 그 밖의 곳: 날짜·곳이 이어지는 사진을 한 묶음(여행·답사·행사)으로 보고
 *        - 같은 때(7일 안) 같은 곳(1km 안) 사진이 든 폴더가 있으면 그 폴더 (확실)
 *        - 다른 때라도 이 곳 사진이 한 폴더에 몰려 있으면 그 폴더 (제안)
 *        - 둘 다 없고 사진이 넉넉하면 새 폴더 "날짜 장소"
 *        - 아니면 그대로 둠
 *   어느 쪽이든 두 폴더가 비슷하게 맞으면 고르지 않음 (가장 많은 폴더가 둘째의 두 배는 넘어야 함)
 */
object Learn {
    /** 감시하는 폴더: 카메라로 찍은 사진이 들어오는 곳 (이 폴더에 바로 있는 것만) */
    const val WATCH = "DCIM/Camera/"
    /** 같은 곳 */
    const val NEAR_M = 1000.0
    /** 같은 때: 여행·답사는 7일, 자주 가는 곳은 6시간 (집 사진이 몽땅 한 폴더로 가지 않게) */
    const val SAME_TRIP = 7 * 86400_000L
    const val SAME_DAY = 6 * 3600_000L
    /** 자주 가는 곳: 사진을 찍은 날이 이만큼 넘는 곳 */
    const val FREQ_DAYS = 20
    /** 한 묶음(여행·답사): 앞 사진과 36시간 안, 50km 안이면 이어짐 */
    const val GAP = 36 * 3600_000L
    const val TRIP_M = 50_000.0
    /** 새 폴더를 제안할 만한 묶음의 장수 */
    const val NEW_MIN = 12

    /** 카메라 폴더의 사진 (위치를 모르면 lat = NaN) */
    class Spot(val id: Long, val lat: Double, val lon: Double, val taken: Long) {
        val has: Boolean get() = !lat.isNaN() && !lon.isNaN() && !(lat == 0.0 && lon == 0.0)
    }
    /** 내 폴더에 이미 든 사진 */
    class Placed(val folder: String, val lat: Double, val lon: Double, val taken: Long) {
        val has: Boolean get() = !lat.isNaN() && !lon.isNaN() && !(lat == 0.0 && lon == 0.0)
    }
    /** 제안 하나: folder 가 null 이면 새 폴더. sure = 같은 때 같은 곳 사진이 그 폴더에 있음 */
    class Plan(val ids: List<Long>, val folder: String?, val from: Long, val to: Long, val lat: Double, val lon: Double, val why: String, val sure: Boolean)

    /** 두 곳 사이 거리(m) — 가까운 거리라 평면으로 어림 (먼 거리는 '멀다'만 알면 됨) */
    fun meters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dy = (lat2 - lat1) * 111_320.0
        val dx = (lon2 - lon1) * 111_320.0 * cos(Math.toRadians((lat1 + lat2) / 2))
        return sqrt(dx * dx + dy * dy)
    }

    // 1km 안을 빨리 찾으려고 칸(위도 0.01° ≈ 1.1km, 경도 0.02°)으로 나눠 둠 — 둘레 9칸만 보면 됨
    private fun ca(lat: Double) = floor(lat / 0.01).toLong()
    private fun cb(lon: Double) = floor(lon / 0.02).toLong()
    private fun key(a: Long, b: Long) = (a + 20_000) * 100_000 + (b + 20_000)
    private class Index(placed: List<Placed>) {
        val m = HashMap<Long, ArrayList<Placed>>()
        init { for (p in placed) m.getOrPut(key(ca(p.lat), cb(p.lon))) { ArrayList() } += p }
        fun near(lat: Double, lon: Double): List<Placed> {
            val a = ca(lat); val b = cb(lon); val out = ArrayList<Placed>()
            for (i in -1..1) for (j in -1..1) m[key(a + i, b + j)]?.forEach { if (meters(lat, lon, it.lat, it.lon) <= NEAR_M) out += it }
            return out
        }
    }

    /**
     * 카메라 폴더 사진들 → 제안들 (새것부터). tz = 이 휴대폰의 시간대 차이(ms, '같은 날'을 셀 때).
     * 제안에 안 든 사진은 그대로 둠.
     */
    fun plan(cam: List<Spot>, placed: List<Placed>, tz: Long = 0): List<Plan> {
        val gps = cam.filter { it.has }.sortedBy { it.taken }
        val pl = placed.filter { it.has }
        val idx = Index(pl)

        // 자주 가는 곳: 칸마다 사진을 찍은 날 수
        val days = HashMap<Long, HashSet<Long>>()
        fun day(lat: Double, lon: Double, t: Long) { if (t > 0) days.getOrPut(key(ca(lat), cb(lon))) { HashSet() } += Math.floorDiv(t + tz, 86_400_000L) }
        gps.forEach { day(it.lat, it.lon, it.taken) }; pl.forEach { day(it.lat, it.lon, it.taken) }
        val freq = days.filterValues { it.size >= FREQ_DAYS }.keys
        fun frequent(s: Spot): Boolean { val a = ca(s.lat); val b = cb(s.lon); for (i in -1..1) for (j in -1..1) if (key(a + i, b + j) in freq) return true; return false }

        class Pick(val folder: String, val why: String, val sure: Boolean)
        /** 이 사진들과 같은 곳(1km) 사진이 든 폴더: window 안에 찍은 것이 있으면 확실, anyTime 이면 다른 때 것도 봄 */
        fun pick(set: List<Spot>, window: Long, anyTime: Boolean): Pick? {
            val same = HashMap<String, HashSet<Placed>>(); val any = HashMap<String, HashSet<Placed>>()
            for (s in set) for (p in idx.near(s.lat, s.lon)) {
                any.getOrPut(p.folder) { HashSet() } += p
                if (s.taken > 0 && p.taken > 0 && abs(s.taken - p.taken) <= window) same.getOrPut(p.folder) { HashSet() } += p
            }
            fun best(m: Map<String, Set<Placed>>, min: Int): Pair<String, Int>? {
                val r = m.entries.map { it.key to it.value.size }.sortedByDescending { it.second }
                val f = r.firstOrNull() ?: return null
                val second = r.getOrNull(1)?.second ?: 0
                return if (f.second >= min && f.second >= 2 * second) f else null   // 두 폴더가 비슷하면 고르지 않음
            }
            val w = if (window >= 86_400_000L) "${window / 86_400_000L}일" else "${window / 3_600_000L}시간"
            best(same, 2)?.let { return Pick(it.first, "같은 때(${w} 안) 같은 곳(1km 안)에서 찍은 사진이 이 폴더에 ${it.second}장 있음", true) }
            if (anyTime) best(any, 3)?.let { return Pick(it.first, "이 곳(1km 안)에서 찍은 사진이 이 폴더에 ${it.second}장 있음 — 다른 때 찍은 것", false) }
            return null
        }
        fun runs(list: List<Spot>, gap: Long, dist: Double): List<List<Spot>> {
            val out = ArrayList<List<Spot>>(); var cur = ArrayList<Spot>()
            for (s in list) {
                val p = cur.lastOrNull()
                if (p != null && (s.taken - p.taken > gap || meters(p.lat, p.lon, s.lat, s.lon) > dist)) { out += cur; cur = ArrayList() }
                cur += s
            }
            if (cur.isNotEmpty()) out += cur
            return out
        }
        fun make(set: List<Spot>, folder: String?, why: String, sure: Boolean) =
            Plan(set.map { it.id }, folder, set.first().taken, set.last().taken, set.map { it.lat }.average(), set.map { it.lon }.average(), why, sure)

        val out = ArrayList<Plan>()
        val (home, away) = gps.partition { frequent(it) }
        // 자주 가는 곳: 그날 그곳(6시간 안, 1km 안)의 사진 한 무더기씩
        for (run in runs(home, SAME_DAY, NEAR_M)) pick(run, SAME_DAY, false)?.let { out += make(run, it.folder, it.why, it.sure) }
        // 그 밖의 곳: 여행·답사 한 묶음씩
        for (trip in runs(away, GAP, TRIP_M)) {
            val p = pick(trip, SAME_TRIP, true)
            when {
                p != null -> out += make(trip, p.folder, p.why, p.sure)
                trip.size >= NEW_MIN -> out += make(trip, null, "날짜와 곳이 이어지는 사진 ${trip.size}장 — 같은 여행·답사로 보임. 이 곳 사진이 든 폴더는 없음", false)
            }
        }
        return out.sortedByDescending { it.to }
    }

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
