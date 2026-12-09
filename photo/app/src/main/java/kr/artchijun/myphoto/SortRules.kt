package kr.artchijun.myphoto

/**
 * 새 사진 자동 정리의 기준 (화면·휴대폰 저장소와 떨어진 순수한 계산 — 시험하기 쉽게).
 *   기준 = "종류 → 폴더 이름". 켜 둔 종류의 사진만 옮기고, 나머지는 카메라 폴더에 그대로 둠.
 */
object SortRules {
    /** 감시하는 폴더: 카메라로 찍은 사진이 들어오는 곳 (이 폴더에 바로 있는 것만 — 이미 나눠 담은 하위 폴더는 다시 보지 않음) */
    const val WATCH = "DCIM/Camera/"

    class Kind(val id: String, val folder: String, val desc: String)

    /** 옮길 수 있는 종류 (그림 인식으로 아는 것만) · 처음 폴더 이름 · 설명 */
    val kinds = listOf(
        Kind("doc", "문서", "종이 문서·영수증·책·메뉴판처럼 글자가 주인공인 사진"),
        Kind("board", "필기", "화이트보드·칠판·발표 화면"),
        Kind("food", "음식", "음식·음료·디저트"),
        Kind("people", "사람", "사람이 주인공인 사진 (셀카·모임·행사)"),
        Kind("animal", "동물", "반려동물·동물"),
        Kind("plant", "식물", "꽃·나무·화분"),
        Kind("nature", "풍경", "하늘·산·바다 같은 풍경"),
        Kind("building", "건물", "건물·거리·도시"),
        Kind("vehicle", "탈것", "자동차·자전거·기차·비행기"),
        Kind("indoor", "물건", "실내·가구·물건"),
    )
    fun kind(id: String) = kinds.firstOrNull { it.id == id }

    /** 폴더 이름으로 못 쓰는 글자를 뺌 (비면 빈 글) */
    fun clean(name: String): String =
        name.filter { it !in "\\/:*?\"<>|" && it >= ' ' }.trim().trim('.').trim().take(40)

    /** 담을 곳: 사진을 둘 수 있는 DCIM · Pictures 아래만. 그 밖이면 카메라 폴더 */
    fun base(s: String): String {
        val parts = s.replace('\\', '/').split('/').map { clean(it) }.filter { it.isNotEmpty() && it != ".." }
        if (parts.isEmpty() || (parts[0] != "DCIM" && parts[0] != "Pictures")) return "DCIM/Camera"
        return parts.joinToString("/")
    }

    /** 종류 폴더의 휴대폰 안 경로 (MediaStore 의 RELATIVE_PATH 꼴: 끝에 /) */
    fun target(base: String, folder: String): String = base(base) + "/" + clean(folder) + "/"

    /** 적어 둔 기준 "food=음식\ndoc=문서" → 종류 → 폴더 (모르는 종류·빈 폴더 이름은 버림) */
    fun parse(s: String): Map<String, String> = LinkedHashMap<String, String>().apply {
        for (line in s.split('\n')) {
            val i = line.indexOf('='); if (i <= 0) continue
            val k = line.substring(0, i); val f = clean(line.substring(i + 1))
            if (kind(k) != null && f.isNotEmpty()) this[k] = f
        }
    }
    fun format(rules: Map<String, String>) = rules.entries.joinToString("\n") { it.key + "=" + it.value }

    /**
     * 이 사진을 옮길 종류 (옮기지 않으면 null).
     * 그림 인식이 가장 그럴듯하다고 본 종류가 켜 둔 기준에 있을 때만 — 둘째로 그럴듯한 종류로는 옮기지 않음 (잘못 옮기는 것보다 그대로 두는 편이 나음).
     */
    fun decide(rules: Map<String, String>, labels: List<Pair<String, Float>>, min: Float): String? {
        val k = Classify.byLabels(labels, min)
        return if (k in rules) k else null
    }

    /** 백업할 폴더 목록(Backup.Settings.buckets 의 꼴)에 이 경로가 들어 있나 */
    fun covered(buckets: Set<String>, rel: String): Boolean = buckets.any { b ->
        when {
            b == "=" -> rel.isEmpty() || rel == "/"
            b.startsWith("=") -> rel == b.removePrefix("=")
            else -> rel.startsWith(b)
        }
    }
}
