package kr.artchijun.myphoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ClassifyTest {
    @Test fun 이름과_폴더로_아는_것() {
        assertEquals("screenshot", Classify.byPath("Screenshot_20261201_101010_Chrome.jpg", "/JUN PHONE/DCIM/Screenshots", false))
        assertEquals("screenshot", Classify.byPath("IMG_1.png", "/JUN PHONE/Pictures/Screenshots", false))
        assertEquals("screenshot", Classify.byPath("Screen_Recording_1.mp4", "/JUN PHONE/DCIM/Screen recordings", true))   // 화면 녹화도 스크린샷 쪽
        assertEquals("messenger", Classify.byPath("1700000000.jpg", "/JUN PHONE/Pictures/KakaoTalk", false))
        assertEquals("messenger", Classify.byPath("IMG-20261201-WA0001.jpg", "/JUN PHONE/Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images", false))
        assertEquals("video", Classify.byPath("20261201_101010.mp4", "/JUN PHONE/DCIM/Camera", true))
        assertEquals("download", Classify.byPath("a.jpg", "/JUN PHONE/Download", false))
        assertNull(Classify.byPath("20261201_101010.jpg", "/JUN PHONE/DCIM/Camera", false))   // 카메라 사진은 그림 인식으로
    }
    @Test fun 꼬리표로_종류() {
        assertEquals("food", Classify.byLabels(listOf("Food" to 0.93f, "Tableware" to 0.7f, "Room" to 0.6f)))
        assertEquals("building", Classify.byLabels(listOf("Building" to 0.8f, "Sky" to 0.7f, "Skyscraper" to 0.6f)))
        assertEquals("nature", Classify.byLabels(listOf("Sky" to 0.9f, "Mountain" to 0.8f, "Building" to 0.6f)))
        assertEquals("doc", Classify.byLabels(listOf("Paper" to 0.7f, "Hand" to 0.75f)))   // 글자가 주인공이면 문서 (조금 더 쳐 줌)
        assertEquals("board", Classify.byLabels(listOf("Whiteboard" to 0.8f, "Room" to 0.6f)))
        assertEquals("other", Classify.byLabels(emptyList()))
        assertEquals("other", Classify.byLabels(listOf("Car" to 0.5f)))            // 약한 짐작 하나는 버림
        assertEquals("other", Classify.byLabels(listOf("Zzz" to 0.99f)))           // 모르는 낱말
    }
    @Test fun 꼬리표_적고_읽기() {
        val l = listOf("Fast food" to 0.93f, "Sky" to 0.5f)
        assertEquals("Fast food:0.93;Sky:0.50", Classify.pack(l))
        assertEquals(l, Classify.unpack(Classify.pack(l)))
        assertEquals(emptyList<Pair<String, Float>>(), Classify.unpack(""))
    }
    @Test fun 종류_이름() { assertEquals("건물·도시", Classify.name("building")); assertEquals(15, Classify.kinds.size) }
}
