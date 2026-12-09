package kr.artchijun.myphoto

/**
 * 사진을 종류로 나누는 규칙 (화면·분석기와 떨어진 순수한 계산 — 시험하기 쉽게).
 *   ① 파일 이름·폴더로 바로 아는 것: 스크린샷 · 동영상 · 메신저로 받은 것 · 내려받은 것
 *   ② 나머지 사진: 휴대폰 안의 그림 인식(ML Kit)이 붙인 꼬리표(영어 낱말 + 확신도)를 종류로 묶음
 */
object Classify {
    class Kind(val id: String, val name: String)

    /** 보여 주는 순서대로 */
    val kinds = listOf(
        Kind("doc", "문서·영수증"), Kind("board", "화이트보드·필기"), Kind("screenshot", "스크린샷"),
        Kind("building", "건물·도시"), Kind("nature", "풍경"), Kind("people", "사람"), Kind("food", "음식"),
        Kind("plant", "꽃·식물"), Kind("animal", "동물"), Kind("vehicle", "탈것"), Kind("indoor", "실내·물건"),
        Kind("messenger", "메신저로 받은 것"), Kind("download", "내려받은 것"), Kind("video", "동영상"), Kind("other", "기타"),
    )
    fun name(id: String) = kinds.firstOrNull { it.id == id }?.name ?: id

    private val shotWords = listOf("screenshot", "screen_shot", "screen shot", "스크린샷", "screencapture", "screen capture", "capture+")
    private val messengers = listOf("kakaotalk", "카카오톡", "whatsapp", "telegram", "/line", "messenger", "signal", "wechat", "weixin", "viber", "band")

    /** 이름·폴더만으로 아는 종류 (모르면 null → 그림 인식으로) */
    fun byPath(name: String, folder: String, video: Boolean): String? {
        val n = name.lowercase(); val f = folder.lowercase()
        if (shotWords.any { it in n } || "screenshot" in f || "스크린샷" in f || "screen captures" in f || "screenrecord" in f || "screen recordings" in f) return "screenshot"
        if (messengers.any { it in f }) return "messenger"
        if (video) return "video"
        if (f.endsWith("/download") || "/download/" in f || f.endsWith("/downloads") || "/downloads/" in f) return "download"
        return null
    }

    // 그림 인식 꼬리표(ML Kit 기본 모델의 영어 낱말, 소문자) → 종류. 여기 없는 낱말은 세지 않음
    private val words: Map<String, String> = HashMap<String, String>().apply {
        fun put(kind: String, list: String) = list.split(',').forEach { this[it.trim()] = kind }
        put("doc", "receipt, paper, document, text, menu, newspaper, poster, font, handwriting, letter, envelope, calligraphy, banknote, money, passport, ticket, map, book, paper product, comics, diagram, plan, drawing, sketch")
        put("board", "whiteboard, blackboard, presentation, classroom, lecture")
        put("food", "food, cuisine, dish, meal, drink, coffee, cake, fruit, vegetable, bread, pizza, sushi, fast food, hot dog, cheeseburger, hamburger, bento, supper, lunch, brunch, dessert, alcohol, wine, beer, cappuccino, juice, pie, cookie, gelato, couscous, pho, cocktail, tea, pasta, salad, sandwich, noodle, ice cream, cola, baked goods, recipe, eating, tableware, cookware and bakeware, picnic, bbq, barbecue")
        put("people", "person, selfie, smile, crowd, baby, child, team, bride, skin, hair, beard, hand, eyelash, mouth, nail, ear, fun, laugh, sitting, standing, dance, graduation, prom, interaction, face, moustache, toe, foot, leg, muscle, tattoo, family, wedding, event, party, concert, competition, class")
        put("animal", "dog, cat, pet, bird, horse, fish, bear, duck, cattle, sheep, goat, pig, rabbit, squirrel, insect, butterfly, deer, zebra, elephant, giraffe, lion, tiger, monkey, turtle, lizard, snake, frog, penguin, shetland sheepdog, boxer, gerbil, aquarium, zoo, safari, wildlife, pomacentridae, swan, goose, crocodile")
        put("plant", "flower, plant, petal, garden, tree, leaf, grass, twig, wreath, bouquet, cactus, moss, vegetation, branch, houseplant, flowerpot")
        put("nature", "sky, mountain, beach, sea, lake, river, forest, sunset, cliff, waterfall, snow, desert, field, cloud, canyon, reef, glacier, iceberg, nature, prairie, rainbow, jungle, ocean, coast, island, hill, valley, rock, sand, water, sunrise, horizon, landscape, wave, volcano, cave, ice, star, moon, aurora, himalayan, park, camping, wetland, pond, meadow, vineyard")
        put("building", "building, architecture, skyscraper, tower, bridge, cathedral, church, castle, skyline, city, street, road, temple, palace, stairs, roof, construction, infrastructure, factory, stadium, museum, monument, statue, arch, brick, house, facade, wall, window, door, column, dome, mosque, shrine, ruins, plaza, town, downtown, metropolis, cityscape, alley, tunnel, station, airport, pier, lighthouse, fence, ceiling, floor, hall, lobby, balcony, scaffolding, crane, concrete, steel, glass, wood, model, sculpture, exhibition")
        put("vehicle", "car, vehicle, bus, bicycle, motorcycle, boat, aircraft, airplane, train, van, truck, tractor, ship, helicopter, scooter, wheel, tire, windshield, sailboat, yacht, tram, subway, cart, sled, rickshaw")
        put("indoor", "room, furniture, chair, desk, couch, kitchen, bathroom, computer, product, toy, shelf, table, bed, lamp, television, laptop, mobile phone, keyboard, camera, clock, bag, shoe, clothing, dress, jeans, jacket, sunglasses, glasses, watch, jewellery, necklace, bracelet, cushion, curtain, sink, bottle, cup, box, tool, machine, robot, electronics, musical instrument, guitar, piano, ball, balloon, porcelain, vase, mirror, luggage, umbrella, hat, bedroom, living room, office, interior design, pattern, textile, plastic, metal, lego")
    }

    /**
     * 꼬리표들 → 종류. 종류마다 확신도를 더해 가장 큰 것 (한 낱말짜리 약한 짐작은 버림: 가장 큰 합이 min 아래면 "other").
     * 문서·화이트보드는 다른 것과 함께 잡혀도 글자가 주인공인 사진이라 조금 더 쳐 줌.
     */
    fun byLabels(labels: List<Pair<String, Float>>, min: Float = 0.6f): String {
        val score = HashMap<String, Float>()
        for ((t, c) in labels) { val k = words[t.lowercase()] ?: continue; score[k] = (score[k] ?: 0f) + c * (if (k == "doc" || k == "board") 1.25f else 1f) }
        val best = score.maxByOrNull { it.value } ?: return "other"
        return if (best.value >= min) best.key else "other"
    }

    /** 꼬리표를 적어 두는 꼴 "Food:0.93;Tableware:0.71" ↔ 목록 (모델을 다시 돌리지 않고 규칙만 바꿔 다시 나눌 수 있게 적어 둠) */
    fun pack(labels: List<Pair<String, Float>>) = labels.joinToString(";") { "${it.first}:${"%.2f".format(java.util.Locale.US, it.second)}" }
    fun unpack(s: String): List<Pair<String, Float>> = s.split(';').mapNotNull { p ->
        val i = p.lastIndexOf(':'); if (i <= 0) null else (p.substring(0, i) to (p.substring(i + 1).toFloatOrNull() ?: return@mapNotNull null))
    }
}
