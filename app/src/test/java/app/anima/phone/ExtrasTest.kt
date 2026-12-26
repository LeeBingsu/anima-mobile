package app.anima.phone

import android.net.Uri
import android.util.Size
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import app.anima.phone.data.Draft
import app.anima.phone.data.HistoryStore
import app.anima.phone.data.LoraItem
import app.anima.phone.data.PngText
import app.anima.phone.data.Preset
import app.anima.phone.data.PresetPart
import app.anima.phone.data.PresetStore
import app.anima.phone.data.emphasize
import app.anima.phone.data.parametersOf
import app.anima.phone.data.readParameters
import app.anima.phone.gen.GenState
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 프리셋, 크게 쓰기, 내 와일드카드, 찾기와 즐겨찾기, 그림에 담은 설정 */
class ExtrasTest : AppTest() {
    private fun tap(tag: String) {
        compose.onNodeWithTag(tag).performClick()
        settle()
    }
    private fun write(tag: String, text: String) {
        compose.onNodeWithTag(tag).performTextReplacement(text)
        settle()
    }
    private fun text(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.EditableText].text
    private fun back() {
        compose.onNodeWithContentDescription("뒤로").performClick()
        settle()
    }
    private fun drawn() = (app.controller.state.value as GenState.Done).entry
    private fun finish() {
        waitFor("완성") { app.controller.state.value is GenState.Done }
        waitFor("결과 그림") { showsTag("result") }
    }

    @Test fun `프리셋을 저장하고 불러온다`() {
        write("prompt", "1girl, smile")
        write("negative", "bad")
        screenshot(activity, "85_main")
        tap("openPresets")
        assertTrue(shows("Anima 권장 품질 태그"))
        screenshot(activity, "80_presets")
        tap("savePreset")
        screenshot(activity, "81_preset_save")
        write("presetName", "내 것")
        tap("confirmPreset")
        waitFor("저장") { app.presets.items.value.any { it.name == "내 것" } }
        assertEquals("앱을 다시 켜도 남는다", app.presets.items.value, PresetStore(app).items.value)
        back()
        write("prompt", "다른 글")
        tap("openPresets")
        compose.onAllNodesWithTag("prependPreset").onFirst().performClick()
        settle()
        assertEquals("masterpiece, best quality, score_7, safe, 다른 글", text("prompt"))
        assertTrue(text("negative").endsWith("chromatic aberration, bad"))
        tap("openPresets")
        compose.onAllNodesWithTag("applyPreset")[1].performClick()
        settle()
        assertEquals("1girl, smile", text("prompt"))
        assertEquals("bad", text("negative"))
    }

    @Test fun `프리셋은 담은 것만 바꾼다`() {
        fun lora(name: String, on: Boolean, strength: Float = 1f) = LoraItem(Uri.parse("content://$name"), name, 8, true, null, strength, on)
        val made = Draft("p", "n", Size(512, 512), planId = "a", seedText = "7", loras = listOf(lora("x", true, 0.5f), lora("y", false)))
        val now = Draft("P", "N", Size(1024, 1024), planId = "b", seedText = "9", loras = listOf(lora("z", true), lora("x", false)))
        assertEquals(now.copy(prompt = "p"), Preset.of("", setOf(PresetPart.PROMPT), made).applyTo(now))
        assertEquals(now.copy(size = Size(512, 512), planId = "a"), Preset.of("", setOf(PresetPart.SIZE), made).applyTo(now))
        assertEquals(now.copy(loras = listOf(lora("z", false), lora("x", true, 0.5f))), Preset.of("", setOf(PresetPart.LORAS), made).applyTo(now))
        val twice = Preset.of("", setOf(PresetPart.PROMPT), Draft("a, b,"))
        assertEquals("a, b, P", twice.prependTo(twice.prependTo(now)).prompt)
    }

    @Test fun `크게 쓰는 화면에서 긴 글을 쓰고 펼쳐 본다`() {
        tap("editPrompt")
        val long = (1..1500).joinToString(", ") { "{2$\$a$it|b$it|c$it}" }
        write("editor", long)
        assertEquals(long, app.drafts.load().prompt)
        write("editor", "smile")
        tap("stronger")
        tap("stronger")
        screenshot(activity, "82_editor")
        assertEquals("(smile:1.2)", text("editor"))
        tap("weaker")
        tap("weaker")
        assertEquals("smile", text("editor"))
        write("editor", "{1$\$펼친 글}")
        tap("preview")
        waitFor("펼친 글") { shows("펼친 글") && !shows("펼치는 중") }
        tapText("닫기")
        write("editor", "{2$\$a|b")
        assertTrue(shows("닫히지 않은 {"))
        write("editor", "끝")
        tap("editorDone")
        assertEquals("끝", text("prompt"))
    }

    @Test fun `태그 추천을 끄고 켠다`() {
        fun type(text: String) { write("editor", ""); write("editor", text); settle(1000) }
        tap("editPrompt")
        type("smi")
        waitFor("태그") { showsTag("tag") }
        compose.onNodeWithTag("toggleTags").performScrollTo()
        tap("toggleTags")
        assertFalse(showsTag("tag"))
        assertFalse(app.settings.suggestTags)
        type("smil")
        assertFalse(showsTag("tag"))
        runBlocking { app.wildcardFiles.write("smile_list", "a") }
        type("__sm")
        waitFor("와일드카드 이름은 그대로") { shows("__smile_list__") }
        tap("toggleTags")
        type("smi")
        waitFor("다시 태그") { showsTag("tag") }
    }


    @Test fun `강도를 바꾼다`() {
        fun go(marked: String, tenths: Int): String? {
            val a = marked.indexOf('^')
            val b = marked.lastIndexOf('^')
            return emphasize(marked.replace("^", ""), a, if (b > a) b - 1 else a, tenths)?.text
        }
        assertEquals("a, (long hair:1.1), b", go("a, long^ hair, b", 1))
        assertEquals("a, (long hair:1.3), b", go("a, (long^ hair:1.2), b", 1))
        assertEquals("a, long hair, b", go("a, (long^ hair:1.1), b", -1))
        assertEquals("(a, b:0.9), c", go("^a, b^, c", -1))
        assertEquals("(a:1.4)", go("^(a:1.3)^", 1))
        assertNull(go("a, ^", 1))
    }

    @Test fun `와일드카드를 적어서 쓴다`() {
        tap("openSettings")
        screenshot(activity, "87_settings")
        compose.onNodeWithTag("openWildcards").performScrollTo()
        tap("openWildcards")
        tap("newWildcard")
        write("wildcardName", "색/눈")
        write("wildcardText", "red eyes\n# 메모\n")
        tap("saveWildcard")
        waitFor("목록") { shows("__색/눈__") }
        assertTrue(shows("1줄"))
        screenshot(activity, "84_wildcards")
        back()
        back()
        startGenerating("__색/눈__, {@one|two}")
        finish()
        assertEquals("red eyes, one", drawn().info.prompt)
        assertEquals("__색/눈__, {@one|two}", drawn().info.source!!.prompt)
        compose.onNodeWithTag("generate").performClick()
        settle()
        waitFor("둘째 장") { app.history.entries.value.size == 2 }
        finish()
        assertEquals("차례대로", "red eyes, two", drawn().info.prompt)
        startGenerating("__없는 것__")
        waitFor("까닭") { shows("그런 이름의 와일드카드 파일이 없습니다") }
        write("prompt", "")
        write("prompt", "a, __")
        waitFor("이름 후보") { showsTag("tag") || app.wildcardFiles.names().isNotEmpty() }
    }

    @Test fun `즐겨찾기하고 찾는다`() {
        startGenerating("1girl, silver_hair")
        finish()
        startGenerating("1boy, hat")
        waitFor("둘째 장") { app.history.entries.value.size == 2 }
        finish()
        compose.onNodeWithTag("result").performScrollTo().performClick()
        settle()
        waitFor("한 장 보기") { showsTag("detail") }
        compose.onNodeWithTag("favorite").performScrollTo()
        tap("favorite")
        screenshot(activity, "86_detail")
        waitFor("즐겨찾기") { app.history.entries.value.first().favorite }
        back()
        val again = HistoryStore(File(app.filesDir, "history")).also { runBlocking { it.load() } }
        assertEquals(listOf(true, false), again.entries.value.map { it.favorite })
        assertEquals(app.history.entries.value, again.entries.value)
        tapText("이전 결과")
        fun count() = compose.onAllNodes(hasTestTag("thumb")).fetchSemanticsNodes().size
        assertEquals(2, count())
        tap("onlyFavorites")
        screenshot(activity, "83_history")
        assertEquals(1, count())
        tap("onlyFavorites")
        write("search", "silver hair")
        assertEquals(1, count())
        write("search", "없는 말")
        assertTrue(shows("찾는 그림이 없습니다"))
    }

    @Test fun `가로와 세로를 바꾼다`() {
        compose.onNode(androidx.compose.ui.test.hasText("직접 입력")).performScrollTo().performClick()
        settle()
        write("width", "1200")
        write("height", "1800")
        compose.onNodeWithTag("swap").performScrollTo()
        tap("swap")
        assertEquals("1800" to "1200", text("width") to text("height"))
    }

    @Test fun `그림에 설정을 담고 다시 읽는다`() {
        startGenerating("한글, {1$\$smile}")
        finish()
        val entry = drawn()
        val file = app.history.imageFile(entry.id)
        val out = ByteArrayOutputStream()
        file.inputStream().use { PngText.copy(it, out, parametersOf(entry)) }
        assertNull(file.inputStream().use(PngText::read))
        val text = out.toByteArray().inputStream().use(PngText::read)!!
        val read = readParameters(text)
        assertEquals("한글, smile", read.prompt)
        assertEquals(entry.info.seed, read.seed)
        assertEquals(entry.width to entry.height, read.width to read.height)
        val before = android.graphics.BitmapFactory.decodeFile(file.path)
        val after = out.toByteArray().let { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size) }
        assertTrue("화소는 그대로", before.sameAs(after))
        // 기본은 꺼짐: 내보낸 파일은 원본 그대로다
        val sent = File(app.cacheDir, "sent.png")
        runBlocking { app.exporter.shareIntent(entry) }
        assertFalse(File(app.cacheDir, "share").exists())
        app.settings.embed = true
        assertNotNull(app.exporter.shareIntent(entry))
        File(app.cacheDir, "share/${entry.id}.png").copyTo(sent, true)
        assertArrayEquals(out.toByteArray(), sent.readBytes())
    }

    @Test fun `다른 프로그램이 적은 설정도 읽는다`() {
        val a = readParameters("1girl, (smile:1.2)\nhat\nNegative prompt: bad, worst\nSteps: 20, Sampler: Euler a, CFG scale: 7, Seed: 123, Size: 832x1216, Model: \"a, b\"")
        assertEquals("1girl, (smile:1.2)\nhat", a.prompt)
        assertEquals("bad, worst", a.negativePrompt)
        assertEquals(123L, a.seed)
        assertEquals(832 to 1216, a.width to a.height)
        val b = readParameters("그냥 글")
        assertEquals("그냥 글", b.prompt)
        assertNull(b.seed)
        assertEquals("", readParameters("a\nSteps: 1, Seed: 2").negativePrompt)
    }
}
