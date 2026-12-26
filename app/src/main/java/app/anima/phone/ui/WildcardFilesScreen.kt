package app.anima.phone.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.anima.phone.wildcard.WildcardFolder
import kotlinx.coroutines.launch

/** `__이름__`으로 부르는 파일들을 넣고 고친다. */
@Composable
fun WildcardFilesScreen(vm: MainViewModel, onBack: () -> Unit) {
    val files by vm.wildcardFiles.collectAsStateWithLifecycle()
    /** 고치는 파일의 이름. 새로 적으면 "", 목록이면 null */
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { vm.loadWildcardFiles() }
    BackHandler(onBack = onBack)
    editing?.let {
        WildcardEditor(vm, it) { editing = null }
        return
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { if (it.isNotEmpty()) vm.importWildcardFiles(it) }
    Column(Modifier.fillMaxSize()) {
        TopBar("내 와일드카드", onBack)
        LazyColumn(Modifier.weight(1f).padding(horizontal = 16.dp)) {
            item {
                Note("한 줄에 하나씩 적은 txt, 또는 yaml, json 파일을 넣습니다. 여러 개를 한꺼번에 고르거나 zip으로 묶어 넣어도 되고, 폴더 이름은 __폴더/이름__으로 남습니다. 넣은 것은 앱 안에 저장되고, 눌러서 고치거나 교체하거나 지울 수 있습니다. 같은 이름을 다시 넣으면 새것으로 바뀝니다.")
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(22.dp)) {
                    // 파일 앱마다 yaml과 json의 종류를 다르게 알려서, 종류로 거르면 안 보이는 파일이 생긴다
                    TextAction("파일 넣기", { if (vm.mayPick()) pick.launch(arrayOf("*/*")) }, Modifier.testTag("importWildcards"))
                    TextAction("직접 적기", { editing = "" }, Modifier.testTag("newWildcard"))
                }
                RowDivider()
            }
            val list = files
            if (list != null && list.isEmpty()) item { Note("아직 넣은 것이 없습니다.") }
            items(list.orEmpty(), key = { it.name }) { item ->
                Row(
                    Modifier.fillMaxWidth().clickable(onClickLabel = "고치기") { editing = item.name }.heightIn(min = 52.dp).testTag("wildcardFile"),
                    Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
                ) {
                    Text("__${item.name}__", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    Text("${item.lines}줄", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
                RowDivider()
            }
        }
    }
}

@Composable
private fun WildcardEditor(vm: MainViewModel, old: String, onClose: () -> Unit) {
    var name by rememberSaveable { mutableStateOf(old) }
    var saved by remember { mutableStateOf<String?>(if (old.isEmpty()) "" else null) } // 파일에 있는 글. 아직 안 읽었으면 null
    var text by remember { mutableStateOf(saved) }
    var removing by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }
    val leave = { if (name != old || text != saved) leaving = true else onClose() }
    BackHandler(onBack = leave)
    val scope = rememberCoroutineScope()
    LaunchedEffect(old) { if (old.isNotEmpty()) vm.readWildcardFile(old).let {
        saved = it
        text = it
    } }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { source ->
        if (source != null) scope.launch { vm.wildcardText(source)?.let { text = it } }
    }
    val lines = remember(text) { WildcardFolder.linesOf(text.orEmpty()).size }
    Column(Modifier.fillMaxSize().imePadding()) {
        TopBar(if (old.isEmpty()) "새 와일드카드" else "고치기", leave, action = {
            TextAction("파일로 교체", { if (vm.mayPick()) pick.launch(arrayOf("*/*")) }, Modifier.padding(end = 20.dp).testTag("replaceWildcard"))
            if (old.isNotEmpty()) TextAction("지우기", { removing = true }, Modifier.padding(end = 12.dp), MaterialTheme.colorScheme.error)
        })
        Column(Modifier.weight(1f).padding(horizontal = 16.dp), Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(
                name, { name = it }, Modifier.fillMaxWidth().testTag("wildcardName"), label = { Text("이름") }, singleLine = true,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false), shape = MaterialTheme.shapes.small, colors = fieldColors(),
            )
            OutlinedTextField(
                text.orEmpty(), { text = it }, Modifier.fillMaxWidth().weight(1f).testTag("wildcardText"), enabled = text != null,
                placeholder = { Text("한 줄에 하나씩\nred hair\n2::blonde hair\n{long|short} black hair") },
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false), shape = MaterialTheme.shapes.small, colors = fieldColors(),
            )
            Note("${lines}줄. 줄 앞에 2::를 붙이면 두 배 자주 나오고, #으로 시작하는 줄은 쓰지 않습니다.", Modifier.padding(bottom = 8.dp))
        }
        BottomBar {
            PrimaryButton(
                "저장", { scope.launch { if (vm.saveWildcardFile(old.ifEmpty { null }, name, text.orEmpty())) onClose() } },
                Modifier.testTag("saveWildcard"), enabled = name.isNotBlank() && lines > 0,
            )
        }
    }
    if (leaving) {
        AlertDialog(
            onDismissRequest = { leaving = false },
            title = { Text("저장하지 않고 나갈까요?") },
            text = { Text("고친 내용이 사라집니다.") },
            confirmButton = { TextButton({ leaving = false; onClose() }) { Text("나가기", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton({ leaving = false }) { Text("계속 고치기") } },
        )
    }
    if (removing) {
        AlertDialog(
            onDismissRequest = { removing = false },
            title = { Text("__${old}__을(를) 지울까요?") },
            text = { Text("앱 안의 사본만 지웁니다. 이 이름을 쓰는 프롬프트는 그림을 만들 수 없게 됩니다.") },
            confirmButton = {
                TextButton({ removing = false; vm.deleteWildcardFile(old); onClose() }) { Text("지우기", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton({ removing = false }) { Text("그대로 두기") } },
        )
    }
}
