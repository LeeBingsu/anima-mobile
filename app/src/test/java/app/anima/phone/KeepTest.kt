package app.anima.phone

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import app.anima.phone.data.Draft
import app.anima.phone.data.LoraItem
import app.anima.phone.data.LoraStore
import app.anima.phone.data.Preset
import app.anima.phone.data.PresetPart
import app.anima.phone.gen.GenState
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 앱 안에 둔 LoRA와 와일드카드를 넣고, 교체하고, 지운다. */
class KeepTest : AppTest() {
    private fun tap(tag: String) {
        compose.onNodeWithTag(tag).performClick()
        settle()
    }
    private fun act(lora: String, action: String) {
        compose.onNode(hasText(action) and hasAnyAncestor(hasTestTag("stored:$lora"))).performClick()
        settle()
    }
    private fun back() {
        compose.onNodeWithContentDescription("뒤로").performClick()
        settle()
    }
    private val folder get() = File(app.filesDir, "loras")
    private fun kept() = app.loras.items.value.orEmpty()
    private fun openLoras() {
        compose.onNodeWithTag("openLoras").performScrollTo()
        tap("openLoras")
    }

    @Test fun `LoRA를 앱 안에 두고 관리한다`() {
        val source = safetensors("face", 16)
        val bytes = source.readBytes()
        addLora(source)
        waitFor("넣기") { shows("랭크 합 16 / 상한 64") }
        source.delete()
        val file = app.drafts.load().loras.single().file
        assertEquals(folder, File(file.path!!).parentFile)
        assertTrue("원래 파일을 지워도 남는다", File(file.path!!).readBytes().contentEquals(bytes))

        app.presets.put(Preset.of("내 것", setOf(PresetPart.LORAS), app.drafts.load()))
        openLoras()
        assertTrue(shows("LoRA 관리") && shows("랭크 16"))
        screenshot(activity, "90_loras")
        act("face", "이름")
        compose.onNodeWithTag("presetName").performTextReplacement("얼굴")
        settle()
        tap("confirmPreset")
        waitFor("이름") { showsTag("stored:얼굴") }
        act("얼굴", "교체")
        answerPicker(Intent.ACTION_OPEN_DOCUMENT, fileUri(safetensors("new", 24)))
        waitFor("교체") { kept().single().rank == 24 }
        settle()
        assertEquals("주소와 이름은 그대로", file to "얼굴", kept().single().run { this.file to name })
        assertEquals("고른 목록도 새 랭크로", 24, app.drafts.load().loras.single().rank)
        assertTrue(app.drafts.load().loras.single().enabled)

        act("얼굴", "교체")
        answerPicker(Intent.ACTION_OPEN_DOCUMENT, fileUri(safetensors("big", 128)))
        waitFor("까닭") { shows("랭크가 상한 64보다 큽니다") }
        assertEquals("못 쓰는 파일이면 전의 것이 남는다", 24, kept().single().rank)

        act("얼굴", "목록에서 빼기")
        assertTrue(app.drafts.load().loras.isEmpty())
        assertEquals("빼도 파일은 남는다", 1, kept().size)
        act("얼굴", "목록에 넣기")
        assertEquals("얼굴", app.drafts.load().loras.single().name)

        val again = LoraStore(app, folder) { app.backend.inspectLora(it) }.also { runBlocking { it.load() } }
        assertEquals("앱을 다시 켜도 같다", kept(), again.items.value)

        act("얼굴", "삭제")
        tapText("지우기")
        waitFor("삭제") { kept().isEmpty() }
        settle()
        assertTrue(app.drafts.load().loras.isEmpty())
        assertEquals(emptyList<String>(), folder.list().orEmpty().toList())
        back()
        tap2("openPresets")
        compose.onAllNodes(hasTestTag("applyPreset"))[1].performClick()
        settle()
        assertTrue(shows("지운 LoRA는 뺐습니다"))
        assertTrue(app.drafts.load().loras.isEmpty())
    }
    private fun tap2(tag: String) {
        compose.onNodeWithTag(tag).performScrollTo()
        tap(tag)
    }

    @Test fun `같은 LoRA는 한 번만 두고 이름이 겹치면 번호를 붙인다`() = runBlocking {
        val first = app.loras.add(fileUri(safetensors("face", 16)))
        assertEquals(first, app.loras.add(fileUri(safetensors("face", 16))))
        val second = app.loras.add(fileUri(safetensors("face", 8)))
        assertEquals("face (2)", second.name)
        assertNotEquals(first.file, second.file)
        assertFalse(app.loras.rename(second, "FACE"))
        File(folder, "half.safetensors").writeText("복사하다 만 것")
        val again = LoraStore(app, folder) { app.backend.inspectLora(it) }.also { it.load() }
        assertEquals(listOf(first, second), again.items.value)
        assertFalse(File(folder, "half.safetensors").exists())
    }

    @Test fun `그리는 LoRA는 바꾸거나 지울 수 없다`() {
        addLora(safetensors("face", 16))
        waitFor("넣기") { shows("랭크 합 16 / 상한 64") }
        val lora = app.loras.items.value!!.single()
        startGenerating()
        assertTrue(app.controller.active)
        assertTrue((app.controller.state.value as GenState.Running).job.request.loras.any { it.file == lora.file })
        compose.onNodeWithTag("openSettings").performClick()
        settle()
        tap2("openLorasFromSettings")
        act("face", "삭제")
        assertTrue(shows("그리는 중이거나 기다리는 그림이 쓰는 LoRA입니다"))
        assertEquals(1, kept().size)
    }

    @Test fun `와일드카드를 다른 파일로 교체한다`() {
        app.wildcardFiles.write("색", "red\nblue")
        compose.onNodeWithTag("openSettings").performClick()
        settle()
        tap2("openWildcards")
        waitFor("목록") { shows("__색__") }
        compose.onNodeWithTag("wildcardFile").performClick()
        settle()
        waitFor("읽기") { shows("2줄.") }
        tap("replaceWildcard")
        val file = File(app.cacheDir, "다른 이름.txt").apply { writeText("green\ngold\npink\n") }
        answerPicker(Intent.ACTION_OPEN_DOCUMENT, fileUri(file))
        waitFor("새 글") { shows("3줄.") }
        screenshot(activity, "91_wildcard_replace")
        assertEquals("저장하기 전에는 그대로", "red\nblue", app.wildcardFiles.read("색"))
        tap("saveWildcard")
        waitFor("저장") { app.wildcardFiles.read("색").startsWith("green") }
        assertEquals(listOf("색"), app.wildcardFiles.names())
    }
}

/** 앱을 나갔다가 다시 열기 */
@RunWith(RobolectricTestRunner::class)
@Config(application = TestApplication::class)
class ReopenTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<TestApplication>()
    private fun settle(millis: Long = 300) { advance(millis); compose.waitForIdle() }
    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 30_000_000_000
        while (!condition()) {
            assertTrue("기다렸지만 안 됨: $what (상태 ${app.controller.state.value})", System.nanoTime() < deadline)
            settle(100)
        }
    }
    private fun shows(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
    private fun draw() {
        compose.onNodeWithTag("prompt").performScrollTo().performTextReplacement("smile")
        settle()
        compose.onNodeWithTag("generate").performClick()
        settle()
    }
    private fun done() = waitFor("완성") { app.controller.state.value is GenState.Done }

    @Test fun `완전히 나갔다가 열면 기본 화면이 보인다`() {
        ActivityScenario.launch(MainActivity::class.java).use {
            settle()
            draw()
            done()
            waitFor("결과") { shows("result") }
            it.recreate()
            settle()
            waitFor("돌려도 그대로") { shows("result") }
            it.moveToState(Lifecycle.State.CREATED)
            it.moveToState(Lifecycle.State.RESUMED)
            settle()
            waitFor("홈에 다녀와도 그대로") { shows("result") }
            it.onActivity { a -> a.onBackPressedDispatcher.onBackPressed(); assertTrue("뒤로 가면 완전히 닫는다", a.isFinishing) }
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            settle(1000)
            assertFalse(shows("result"))
            assertTrue(compose.onAllNodes(hasText("여기에 그림이 나옵니다", substring = true)).fetchSemanticsNodes().isNotEmpty())
            assertEquals("이전 결과에는 있다", 1, app.history.entries.value.size)
            assertEquals("적던 글은 남는다", "smile", compose.onNodeWithTag("prompt").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            Thread.sleep(5)
            draw()
            done()
            waitFor("새 결과") { shows("result") }
        }
    }

    @Test fun `나가 있는 동안 완성된 것은 보인다`() {
        ActivityScenario.launch(MainActivity::class.java).use {
            settle()
            draw()
        }
        // 화면이 없으면 compose를 기다릴 수 없어 시계만 돌린다
        repeat(700) { if (app.controller.active) { advance(100); Thread.sleep(5) } }
        assertTrue("화면 없이 완성", app.controller.state.value is GenState.Done)
        ActivityScenario.launch(MainActivity::class.java).use {
            settle()
            waitFor("결과") { shows("result") }
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            settle(1000)
            assertFalse("한 번 봤으면 다시 안 보인다", shows("result"))
        }
    }

    @Test fun `전에 골라 둔 LoRA를 앱 안으로 옮긴다`() {
        val outside = fileUri(safetensors("face", 16))
        val gone = Uri.parse("content://nowhere/gone.safetensors")
        val draft = Draft("a", loras = listOf(LoraItem(outside, "face", 16, true, null, 0.7f, true), LoraItem(gone, "gone", 8, true, null)))
        app.drafts.save(draft)
        app.presets.put(Preset.of("내 것", setOf(PresetPart.LORAS), draft))
        ActivityScenario.launch(MainActivity::class.java).use {
            settle()
            waitFor("옮기기") { app.loras.items.value?.size == 1 && app.drafts.load().loras.any { l -> app.loras.owns(l.file) } }
            settle()
            val now = app.drafts.load().loras
            assertEquals(listOf("face" to 0.7f, "gone" to 1f), now.map { l -> l.name to l.strength })
            assertTrue(now[0].enabled)
            assertEquals("못 옮긴 것은 그대로", gone, now[1].file)
            assertEquals(now[0].file, app.presets.items.value.last().draft.loras.single().file)
        }
    }
}
