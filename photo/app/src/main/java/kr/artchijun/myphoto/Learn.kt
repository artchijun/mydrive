package kr.artchijun.myphoto

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * 사진 정리의 기준 — "어디서 찍었나"가 첫째 (화면·휴대폰 저장소와 떨어진 순수한 계산 — 시험하기 쉽게).
 *   ① 위치가 없는 사진은 건드리지 않음 (억지로 다 나누지 않음)
 *   ② 같은 때 같은 곳: 그때(자주 가는 곳은 6시간, 그 밖은 7일 안) 같은 곳(1km) 사진이 든 폴더가 있으면 그 폴더
 *   ③ 곳 규칙: 사용자가 맞다고 한 "이 곳 ↔ 폴더(여럿일 수 있음)" — 곳마다 카드 한 장, 날짜마다 폴더를 고름
 *        (폴더가 하나면 그 폴더, 여럿이면 ±7일 안 같은 곳 사진이 든 폴더를 미리 고름, 없으면 비워 둠)
 *   ④ 여행: 처음 가 보는 곳(앞서 30km 안에서 찍은 사진이 없는 곳) 사진이 20장 넘게 이어지면(하루라도) 새 폴더 하나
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
    /** 한 묶음(답사): 앞 사진과 36시간 안, 50km 안이면 이어짐 */
    const val GAP = 36 * 3600_000L
    const val TRIP_M = 50_000.0
    /** 곳 규칙이 닿는 거리 */
    const val RULE_M = 1500.0
    /** 여행: 사진 사이 800km 안, 20장 넘게 (하루라도), 80% 넘게 처음 가는 곳(앞서 30km 안 사진 없음) */
    const val TOUR_M = 800_000.0
    const val TOUR_MIN = 20
    const val NEW_M = 30_000.0
    const val NEW_SHARE = 0.8

    const val SAME = 0; const val RULE = 1; const val TRIP = 2

    /** 카메라 폴더의 사진 (위치를 모르면 lat = NaN) */
    class Spot(val id: Long, val lat: Double, val lon: Double, val taken: Long) {
        val has: Boolean get() = !lat.isNaN() && !lon.isNaN() && !(lat == 0.0 && lon == 0.0)
    }
    /** 내 폴더에 이미 든 사진 (id 는 보기 그림용) */
    class Placed(val folder: String, val lat: Double, val lon: Double, val taken: Long, val id: Long = 0) {
        val has: Boolean get() = !lat.isNaN() && !lon.isNaN() && !(lat == 0.0 && lon == 0.0)
    }
    /** 곳 규칙: 이 곳(1.5km 안) 사진은 이 폴더들 가운데 하나로 */
    class Rule(val id: Long, val lat: Double, val lon: Double, val folders: List<String>)
    /** 하루치: key = 그 날(1970년부터 날 수), pick = 미리 고른 폴더(없으면 null), lat/lon = 그날 사진 가운데 */
    class Day(val key: Long, val ids: List<Long>, val pick: String?, val note: String, val lat: Double, val lon: Double)
    /** 제안 하나: folder 가 null 이면 새 폴더(TRIP) 또는 날짜마다 고름(RULE). sure = 근거가 넉넉함 */
    class Plan(val kind: Int, val ids: List<Long>, val folder: String?, val cands: List<String>, val from: Long, val to: Long,
               val lat: Double, val lon: Double, val why: String, val sure: Boolean, val days: List<Day> = emptyList(), val ruleId: Long = 0)
    /** 곳↔폴더 짝 후보: 이 곳 사진이 이 폴더들에 주로 들어 있음 */
    class Haunt(val lat: Double, val lon: Double, val folders: List<Pair<String, Int>>, val total: Int, val days: Int,
                val from: Long, val to: Long, val sample: List<Placed>)

    /** 두 곳 사이 거리(m) — 가까운 거리라 평면으로 어림 (먼 거리는 '멀다'만 알면 됨) */
    fun meters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dy = (lat2 - lat1) * 111_320.0
        val dx = (lon2 - lon1) * 111_320.0 * cos(Math.toRadians((lat1 + lat2) / 2))
        return sqrt(dx * dx + dy * dy)
    }
    fun dayOf(t: Long, tz: Long) = Math.floorDiv(t + tz, 86_400_000L)

    // 가까운 곳을 빨리 찾으려고 칸으로 나눠 둠 — 둘레 9칸만 보면 됨
    private fun key(a: Long, b: Long) = (a + 2_000_000) * 10_000_000 + (b + 2_000_000)
    private class Grid<T>(val sa: Double, val sb: Double, items: List<T>, val pos: (T) -> Pair<Double, Double>) {
        val m = HashMap<Long, ArrayList<T>>()
        fun a(lat: Double) = floor(lat / sa).toLong()
        fun b(lon: Double) = floor(lon / sb).toLong()
        init { for (p in items) { val (la, lo) = pos(p); m.getOrPut(key(a(la), b(lo))) { ArrayList() } += p } }
        fun near(lat: Double, lon: Double, r: Double): List<T> {
            val x = a(lat); val y = b(lon); val out = ArrayList<T>()
            for (i in -1..1) for (j in -1..1) m[key(x + i, y + j)]?.forEach { val (la, lo) = pos(it); if (meters(lat, lon, la, lo) <= r) out += it }
            return out
        }
    }
    // 1km: 위도 0.01° ≈ 1.1km, 경도 0.02° / 1.5km: 0.015°, 0.03° / 30km: 0.3°, 0.6°
    private fun idx1(pl: List<Placed>) = Grid(0.01, 0.02, pl) { it.lat to it.lon }

    /**
     * 카메라 폴더 사진들 → 제안들 (새것부터). tz = 이 휴대폰의 시간대 차이(ms, '같은 날'을 셀 때).
     * 제안에 안 든 사진은 그대로 둠.
     */
    fun plan(cam: List<Spot>, placed: List<Placed>, rules: List<Rule> = emptyList(), tz: Long = 0): List<Plan> {
        val gps = cam.filter { it.has }.sortedBy { it.taken }
        val pl = placed.filter { it.has }
        val idx = idx1(pl)

        // 자주 가는 곳: 칸마다 사진을 찍은 날 수
        val fg = Grid<Unit>(0.01, 0.02, emptyList()) { 0.0 to 0.0 }
        val days = HashMap<Long, HashSet<Long>>()
        fun day(lat: Double, lon: Double, t: Long) { if (t > 0) days.getOrPut(key(fg.a(lat), fg.b(lon))) { HashSet() } += dayOf(t, tz) }
        gps.forEach { day(it.lat, it.lon, it.taken) }; pl.forEach { day(it.lat, it.lon, it.taken) }
        val freq = days.filterValues { it.size >= FREQ_DAYS }.keys
        fun frequent(s: Spot): Boolean { val a = fg.a(s.lat); val b = fg.b(s.lon); for (i in -1..1) for (j in -1..1) if (key(a + i, b + j) in freq) return true; return false }

        fun best(m: Map<String, Int>, min: Int): Pair<String, Int>? {
            val r = m.entries.map { it.key to it.value }.sortedByDescending { it.second }
            val f = r.firstOrNull() ?: return null
            val second = r.getOrNull(1)?.second ?: 0
            return if (f.second >= min && f.second >= 2 * second) f else null   // 두 폴더가 비슷하면 고르지 않음
        }
        /** 이 사진들과 같은 때(window) 같은 곳(1km) 사진이 든 폴더 */
        fun same(set: List<Spot>, window: Long): Pair<String, String>? {
            val m = HashMap<String, HashSet<Placed>>()
            for (s in set) for (p in idx.near(s.lat, s.lon, NEAR_M))
                if (s.taken > 0 && p.taken > 0 && abs(s.taken - p.taken) <= window) m.getOrPut(p.folder) { HashSet() } += p
            val w = if (window >= 86_400_000L) "${window / 86_400_000L}일" else "${window / 3_600_000L}시간"
            val b = best(m.mapValues { it.value.size }, 2) ?: return null
            return b.first to "같은 때(${w} 안) 같은 곳(1km 안)에서 찍은 사진이 이 폴더에 ${b.second}장 있음"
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
        fun make(kind: Int, set: List<Spot>, folder: String?, cands: List<String>, why: String, sure: Boolean, d: List<Day> = emptyList(), rule: Long = 0) =
            Plan(kind, set.map { it.id }, folder, cands, set.first().taken, set.last().taken, set.map { it.lat }.average(), set.map { it.lon }.average(), why, sure, d, rule)

        val out = ArrayList<Plan>()
        val used = HashSet<Long>()
        // ② 같은 때 같은 곳
        val (home, away) = gps.partition { frequent(it) }
        for (run in runs(home, SAME_DAY, NEAR_M)) same(run, SAME_DAY)?.let { (f, why) -> out += make(SAME, run, f, listOf(f), why, true); run.forEach { used += it.id } }
        for (trip in runs(away, GAP, TRIP_M)) same(trip, SAME_TRIP)?.let { (f, why) -> out += make(SAME, trip, f, listOf(f), why, true); trip.forEach { used += it.id } }

        // ③ 곳 규칙: 가장 가까운 규칙 하나에, 곳마다 한 묶음
        if (rules.isNotEmpty()) {
            val rg = Grid(0.015, 0.03, rules) { it.lat to it.lon }
            val byRule = HashMap<Long, ArrayList<Spot>>()
            val ruleOf = rules.associateBy { it.id }
            val at = HashMap<Long, List<Placed>>()   // 규칙마다 그 곳 둘레의 규칙 폴더 사진
            for (s in gps) {
                if (s.id in used) continue
                val r = rg.near(s.lat, s.lon, RULE_M).minByOrNull { meters(s.lat, s.lon, it.lat, it.lon) } ?: continue
                byRule.getOrPut(r.id) { ArrayList() } += s
            }
            for ((k, set) in byRule) {
                val r = ruleOf.getValue(k)
                // 폴더 단추 순서: 이 곳(1.5km 안) 사진이 많이 든 폴더부터 (같으면 처음 순서)
                val here = at.getOrPut(r.id) { pl.filter { it.folder in r.folders && meters(r.lat, r.lon, it.lat, it.lon) <= RULE_M } }.groupingBy { it.folder }.eachCount()
                val cands = r.folders.sortedByDescending { here[it] ?: 0 }
                val dl = set.groupBy { dayOf(it.taken, tz) }.toSortedMap().map { (dk, ss) ->
                    var pick: String? = null; var note: String
                    if (r.folders.size == 1) { pick = r.folders[0]; note = "규칙" }
                    else {
                        val m = HashMap<String, Int>()
                        for (p in at.getOrPut(r.id) { pl.filter { it.folder in r.folders && meters(r.lat, r.lon, it.lat, it.lon) <= RULE_M } })
                            if (p.taken > 0 && ss.any { abs(it.taken - p.taken) <= SAME_TRIP }) m[p.folder] = (m[p.folder] ?: 0) + 1
                        val b = best(m, 1)
                        if (b != null) { pick = b.first; note = "±7일 안 같은 곳 사진 ${b.second}장" } else note = "고르세요"
                    }
                    Day(dk, ss.map { it.id }, pick, note, ss.map { it.lat }.average(), ss.map { it.lon }.average())
                }
                val all = dl.all { it.pick != null }
                val why = if (r.folders.size == 1) "곳 규칙: 이 곳(1.5km 안) 사진은 이 폴더로"
                          else "곳 규칙: 이 곳(1.5km 안) 사진은 ${r.folders.size}개 폴더 가운데 하나로 — 날짜마다 고름"
                out += make(RULE, set, if (r.folders.size == 1) r.folders[0] else null, cands, why, all, dl, r.id)
                set.forEach { used += it.id }
            }
        }

        // ④ 여행: 처음 가 보는 곳이 이어짐
        val known = Grid(0.3, 0.6, gps.map { it.lat to it.lon to it.taken } + pl.map { it.lat to it.lon to it.taken }) { it.first }
        fun isNew(s: Spot, before: Long) = known.near(s.lat, s.lon, NEW_M).none { it.second in 1 until before }
        for (chain in runs(away.filter { it.id !in used }, GAP, TOUR_M)) {
            if (chain.size < TOUR_MIN) continue
            val start = chain.first().taken
            val fresh = chain.map { isNew(it, start) }
            val a = fresh.indexOf(true); val b = fresh.lastIndexOf(true)
            if (a < 0) continue
            val trip = chain.subList(a, b + 1)                        // 앞뒤의 아는 곳(동네 등)은 뺌
            val n = fresh.subList(a, b + 1).count { it }
            val dl = trip.groupBy { dayOf(it.taken, tz) }.toSortedMap()
            if (trip.size < TOUR_MIN || n < NEW_SHARE * trip.size) continue
            val dd = dl.map { (dk, ss) ->
                // 그날의 곳 = 가운데에 가장 가까운 사진을 찍은 자리 (곳 이름을 찾을 때 실제로 간 곳이 되게)
                val cy = ss.map { it.lat }.average(); val cx = ss.map { it.lon }.average()
                val mid = ss.minBy { meters(cy, cx, it.lat, it.lon) }
                Day(dk, ss.map { it.id }, null, "", mid.lat, mid.lon)
            }
            out += make(TRIP, trip, null, emptyList(), "처음 가 보는 곳(앞서 30km 안에서 찍은 사진 없음) 사진 ${trip.size}장이 이어짐${if (dl.size > 1) " (${dl.size}일)" else ""} — 여행으로 보임", false, dd)
        }
        return out.sortedByDescending { it.to }
    }

    /**
     * 곳↔폴더 짝 후보 찾기: 내 폴더 사진을 1km 칸으로 모아, 한 곳의 사진이 몇 개 폴더에 주로 들어 있으면 후보.
     *   이 곳 사진 5장·2일 넘게, 행사 폴더(찍은 기간 30일 안)는 셈에서 뺌, 폴더마다 3장·15% 넘게, 고른 폴더들이 70% 넘게 차지
     *   이미 규칙(또는 '아니에요')이 있는 곳 둘레 1.5km 는 건너뜀
     */
    fun pairs(placed: List<Placed>, near: List<Pair<Double, Double>>, tz: Long = 0): List<Haunt> {
        val pl = placed.filter { it.has && it.taken > 0 }
        val span = pl.groupBy { it.folder }.mapValues { (_, v) -> v.maxOf { it.taken } - v.minOf { it.taken } }
        val pool = pl.filter { (span[it.folder] ?: 0) > 30 * 86_400_000L }
        val g = idx1(pool)
        val cells = g.m.entries.sortedByDescending { it.value.size }
        val taken = HashSet<Long>()
        val out = ArrayList<Haunt>()
        for ((k, _) in cells) {
            if (k in taken) continue
            val x = k / 10_000_000 - 2_000_000; val y = k % 10_000_000 - 2_000_000
            val group = ArrayList<Placed>()
            for (i in -1..1) for (j in -1..1) { val kk = key(x + i, y + j); if (kk !in taken) { g.m[kk]?.let { group += it; taken += kk } } }
            val days = group.map { dayOf(it.taken, tz) }.toSet().size
            if (group.size < 5 || days < 2) continue
            val lat = group.map { it.lat }.average(); val lon = group.map { it.lon }.average()
            if (near.any { meters(lat, lon, it.first, it.second) <= RULE_M }) continue
            val counts = group.groupingBy { it.folder }.eachCount().entries.sortedByDescending { it.value }
                .filter { it.value >= 3 && it.value >= 0.15 * group.size }.map { it.key to it.value }
            if (counts.isEmpty() || counts.sumOf { it.second } < 0.7 * group.size) continue
            val keep = counts.map { it.first }.toSet()
            val sample = group.filter { it.folder in keep }.sortedByDescending { it.taken }.let { s -> keep.flatMap { f -> s.filter { it.folder == f }.take(2) } }
            out += Haunt(lat, lon, counts, group.size, days, group.minOf { it.taken }, group.maxOf { it.taken }, sample)
        }
        return out.sortedByDescending { it.total }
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
