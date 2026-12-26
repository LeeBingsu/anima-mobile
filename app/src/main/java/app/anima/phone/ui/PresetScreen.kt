package app.anima.phone.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.anima.phone.data.Preset
import app.anima.phone.data.PresetPart
import kotlinx.coroutines.launch

/** 자주 쓰는 글과 설정에 이름을 붙여 두고 불러온다. */
@Composable
fun PresetScreen(vm: MainViewModel, onBack: () -> Unit) {
    val presets by vm.presets.collectAsStateWithLifecycle()
    var saving by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<Preset?>(null) }
    var removing by remember { mutableStateOf<Preset?>(null) }
    var overwriting by remember { mutableStateOf<Preset?>(null) }
    val scope = rememberCoroutineScope()
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch { if (vm.loadFrom(uri)) onBack() }
    }
    if (saving) return PresetForm("프리셋 저장", "", PresetPart.entries.toSet(), { name, parts -> saving = false; vm.savePreset(name, parts) }) { saving = false }
    renaming?.let { p ->
        return PresetForm("프리셋 이름 바꾸기", p.name, null, { name, _ -> renaming = null; vm.renamePreset(p, name) }) { renaming = null }
    }
    Column(Modifier.fillMaxSize()) {
        TopBar("프리셋", onBack)
        LazyColumn(Modifier.weight(1f).padding(horizontal = 16.dp)) {
            item {
                Note("지금 칸에 있는 글과 설정에 이름을 붙여 저장합니다. 시드와 참조 그림은 담지 않습니다.")
                TextAction("그림에서 설정 불러오기", { if (vm.mayPick()) pickImage.launch(arrayOf("image/png")) }, Modifier.testTag("loadFromImage"))
                RowDivider()
            }
            items(presets, key = { it.id }) { preset ->
                PresetRow(
                    preset, onApply = { vm.applyPreset(preset); onBack() }, onPrepend = { vm.prependPreset(preset); onBack() },
                    onRename = { renaming = preset }, onOverwrite = { overwriting = preset }, onRemove = { removing = preset },
                )
            }
            if (presets.isEmpty()) item { Note("저장한 프리셋이 없습니다.") }
            item { Spacer(Modifier.heightIn(min = 24.dp)) }
        }
        BottomBar { PrimaryButton("지금 설정을 프리셋으로 저장", { saving = true }, Modifier.testTag("savePreset")) }
    }
    overwriting?.let { p ->
        AlertDialog(
            onDismissRequest = { overwriting = null },
            title = { Text("‘${p.name}’을(를) 지금 값으로 바꿀까요?") },
            text = { Text("담겨 있던 ${p.parts.joinToString(", ") { it.label }}은(는) 되돌릴 수 없습니다.") },
            confirmButton = { TextButton({ overwriting = null; vm.savePreset(p.name, p.parts, p.id) }) { Text("바꾸기") } },
            dismissButton = { TextButton({ overwriting = null }) { Text("그대로 두기") } },
        )
    }
    removing?.let { p ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("‘${p.name}’을(를) 지울까요?") },
            text = { Text("지금 칸에 있는 글과 설정은 그대로 남습니다.") },
            confirmButton = { TextButton({ removing = null; vm.removePreset(p) }) { Text("지우기", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton({ removing = null }) { Text("그대로 두기") } },
        )
    }
}

@Composable
private fun PresetRow(
    preset: Preset, onApply: () -> Unit, onPrepend: () -> Unit, onRename: () -> Unit, onOverwrite: () -> Unit, onRemove: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().padding(top = 14.dp).testTag("preset")) {
        SettingTitle(preset.name)
        Text(preset.parts.joinToString(", ") { it.label }, Modifier.padding(top = 2.dp), color = muted, style = MaterialTheme.typography.bodySmall)
        val text = preset.draft.run { prompt.ifBlank { negativePrompt } }.replace('\n', ' ')
        if (text.isNotBlank()) {
            Text(text, Modifier.padding(top = 4.dp), color = muted, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
        }
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(22.dp), Alignment.CenterVertically) {
            TextAction("불러오기", onApply, Modifier.testTag("applyPreset"))
            if (preset.hasText) TextAction("글 앞에 붙이기", onPrepend, Modifier.testTag("prependPreset"))
            Spacer(Modifier.weight(1f))
            Column {
                TextAction("더보기", { menu = true }, Modifier.testTag("presetMenu"))
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem({ Text("이름 바꾸기") }, { menu = false; onRename() })
                    DropdownMenuItem({ Text("지금 값으로 바꾸기") }, { menu = false; onOverwrite() })
                    DropdownMenuItem({ Text("지우기", color = MaterialTheme.colorScheme.error) }, { menu = false; onRemove() })
                }
            }
        }
        RowDivider()
    }
}

/** [first]가 null이면 이름만 고친다. */
@Composable
private fun PresetForm(title: String, oldName: String, first: Set<PresetPart>?, onSave: (String, Set<PresetPart>) -> Unit, onClose: () -> Unit) {
    var name by remember { mutableStateOf(oldName) }
    var parts by remember { mutableStateOf(first.orEmpty()) }
    val ready = name.isNotBlank() && (first == null || parts.isNotEmpty())
    BackHandler(onBack = onClose)
    Column(Modifier.fillMaxSize().imePadding()) {
        TopBar(title, onClose)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            OutlinedTextField(
                name, { name = it.take(60) }, Modifier.fillMaxWidth().testTag("presetName"), label = { Text("이름") }, singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { if (ready) onSave(name, parts) }),
                shape = MaterialTheme.shapes.small, colors = fieldColors(),
            )
            if (first != null) {
                SettingTitle("담을 것", Modifier.padding(top = 18.dp, bottom = 4.dp))
                PresetPart.entries.forEach { part ->
                    val on = part in parts
                    Row(
                        Modifier.fillMaxWidth().toggleable(on, role = Role.Checkbox) { parts = if (on) parts - part else parts + part }.heightIn(min = 48.dp),
                        Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
                    ) {
                        Checkbox(on, null)
                        Text(part.label)
                    }
                }
            }
        }
        BottomBar { PrimaryButton("저장", { onSave(name, parts) }, Modifier.testTag("confirmPreset"), ready) }
    }
}
