package app.anima.phone.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.anima.phone.data.emphasize
import app.anima.phone.wildcard.Template

/** 프롬프트 한 칸을 화면 가득 펼쳐 쓴다. 긴 글을 붙여 넣어도 처음부터 끝까지 볼 수 있다. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EditorScreen(vm: MainViewModel, negative: Boolean, onSettings: () -> Unit, onBack: () -> Unit) {
    val draft by vm.draft.collectAsStateWithLifecycle()
    val latest = { vm.draft.value.run { if (negative) negativePrompt else prompt } }
    val change: (String) -> Unit = if (negative) vm::setNegativePrompt else vm::setPrompt
    val text = if (negative) draft.negativePrompt else draft.prompt
    val name = if (negative) "부정 프롬프트" else "프롬프트"
    val state = remember { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }
    var previewing by remember { mutableStateOf(false) }
    val problem = remember(text) { Template.problem(text) }
    fun set(next: String, from: Int, to: Int = from) {
        vm.suggestions.close()
        state.value = TextFieldValue(next, TextRange(from, to))
        change(next)
    }
    fun weigh(tenths: Int) = state.value.run { emphasize(this.text, selection.min, selection.max, tenths) }?.let { set(it.text, it.start, it.end) }
    fun insert(before: String, after: String) = state.value.run {
        val picked = this.text.substring(selection.min, selection.max)
        val from = selection.min + before.length
        set(this.text.replaceRange(selection.min, selection.max, before + picked + after), from, from + picked.length)
    }
    Column(Modifier.fillMaxSize().imePadding()) {
        TopBar(name, onBack, action = { TextAction("완료", onBack, Modifier.padding(end = 12.dp).testTag("editorDone")) })
        PromptField(
            text, latest, change, vm.suggestions, "editor", name, typing = true, state = state,
            modifier = Modifier.weight(1f).padding(horizontal = 16.dp),
        )
        Text(
            problem?.let { "$it." } ?: "${text.length}자",
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).testTag("editorNote"), style = MaterialTheme.typography.bodySmall,
            color = if (problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (vm.suggestions.open) TagList(vm.suggestions, onSettings)
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp).then(
                if (WindowInsets.isImeVisible) Modifier else Modifier.navigationBarsPadding(), // 키보드가 있으면 그 위에 바로 붙는다
            ),
            Arrangement.spacedBy(22.dp), Alignment.CenterVertically,
        ) {
            TextAction("강하게", { weigh(1) }, Modifier.testTag("stronger").semantics { contentDescription = "고른 태그 강하게" })
            TextAction("약하게", { weigh(-1) }, Modifier.testTag("weaker").semantics { contentDescription = "고른 태그 약하게" })
            TextAction("펼쳐 보기", { previewing = true }, Modifier.testTag("preview"))
            TextAction(if (vm.suggestions.enabled) "태그 추천 끄기" else "태그 추천 켜기", { vm.suggestions.enabled = !vm.suggestions.enabled }, Modifier.testTag("toggleTags"))
            TextAction("{ | }", { insert("{", "|}") }, Modifier.semantics { contentDescription = "선택지 넣기" })
            TextAction("__파일__", { insert("__", "") }, Modifier.semantics { contentDescription = "와일드카드 파일 넣기" })
            if (text.isNotEmpty()) TextAction("모두 지우기", { set("", 0) }, Modifier.testTag("clearText"))
        }
    }
    if (previewing) PreviewDialog(vm, negative) { previewing = false }
}

/** 선택지와 와일드카드가 어떤 글이 되는지 몇 가지 보여 준다. */
@Composable
private fun PreviewDialog(vm: MainViewModel, negative: Boolean, onClose: () -> Unit) {
    var round by remember { mutableIntStateOf(0) }
    var found by remember { mutableStateOf<Preview?>(null) }
    LaunchedEffect(round) { found = vm.preview() }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("이렇게 펼쳐집니다") },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()).testTag("previews"), Arrangement.spacedBy(12.dp)) {
                val now = found
                when {
                    now == null -> Text("펼치는 중")
                    now.problem != null -> Text(now.problem, color = MaterialTheme.colorScheme.error)
                    else -> now.texts.map { if (negative) it.second else it.first }.distinct().forEachIndexed { i, text ->
                        if (i > 0) RowDivider()
                        SelectionContainer { Text(text.ifEmpty { "(빈 글)" }) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClose) { Text("닫기") } },
        dismissButton = { TextButton({ round++ }) { Text("다시 뽑기") } },
    )
}
