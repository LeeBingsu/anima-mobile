package app.anima.phone

import android.util.Size
import org.robolectric.RobolectricTestRunner
import app.anima.phone.backend.AnySize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(RobolectricTestRunner::class)
class AnySizeTest {
    @Test fun `바로 그릴 수 있는 크기는 그대로 그린다`() {
        for (s in listOf(Size(1024, 1024), Size(832, 1216), Size(768, 1344), Size(384, 672), Size(512, 512), Size(640, 640))) assertEquals(s, AnySize.toDraw(s))
    }

    @Test fun `큰 크기는 비율을 지켜 한도 안에서 그린다`() {
        assertEquals(Size(832, 1248), AnySize.toDraw(Size(1200, 1800)))
        assertEquals(Size(1024, 1024), AnySize.toDraw(Size(1000, 1000)))
        assertEquals(Size(1024, 1024), AnySize.toDraw(Size(3072, 3072)))
    }

    /** 엔진의 조건: 32의 배수, 256 이상, 1792 이하, 4,096토큰 이하 */
    @Test fun `어떤 크기든 엔진이 받아들이는 크기로 바뀌고 조금만 잘린다`() {
        for (w in 256..3072 step 176) for (h in 256..3072 step 176) {
            val size = Size(w, h)
            if (AnySize.problem(size) != null) continue
            val d = AnySize.toDraw(size)
            assertTrue("$size → $d", d.width % 32 == 0 && d.height % 32 == 0 && minOf(d.width, d.height) >= 256 && maxOf(d.width, d.height) <= 1792 && d.width * d.height <= 4096 * 256)
            val ratio = (w.toDouble() / h) / (d.width.toDouble() / d.height)
            assertTrue("$size → $d", ratio in 0.88..1.14)
        }
    }

    @Test fun `못 쓰는 크기는 까닭을 댄다`() {
        assertNull(AnySize.problem(Size(1200, 1800)))
        for (s in listOf(Size(0, 0), Size(255, 512), Size(1024, 3073), Size(256, 1024))) assertNotNull(AnySize.problem(s))
    }
}
