package app.anima.phone.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.anima.phone.data.StoredLora

/** 앱 안에 둔 LoRA를 넣고, 고르고, 교체하고, 지운다. */
@Composable
fun LoraScreen(vm: MainViewModel, onBack: () -> Unit) {
    val stored by vm.storedLoras.collectAsStateWithLifecycle()
    val draft by vm.draft.collectAsStateWithLifecycle()
    val copying by vm.copyingLora.collectAsStateWithLifecycle()
    var renaming by remember { mutableStateOf<StoredLora?>(null) }
    var removing by remember { mutableStateOf<StoredLora?>(null) }
    /** 파일을 고르는 동안 앱이 밀려나도 무엇을 교체하는지 남게 한다 */
    var replacing by rememberSaveable { mutableStateOf<Uri?>(null) }
    val add = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { if (it.isNotEmpty()) vm.addLoras(it) }
    val replace = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { source ->
        val target = replacing
        replacing = null
        if (source != null && target != null) vm.replaceLora(target, source)
    }
    renaming?.let { item ->
        return PresetForm("LoRA 이름 바꾸기", item.name, null, { name, _ -> renaming = null; vm.renameLora(item, name) }) { renaming = null }
    }
    val list = stored.orEmpty()
    Column(Modifier.fillMaxSize()) {
        TopBar("LoRA 관리", onBack)
        LazyColumn(Modifier.weight(1f).padding(horizontal = 16.dp)) {
            item {
                Note("넣은 파일은 앱 안에 복사해 둡니다. 원래 파일은 지워도 되고, 앱을 지우면 여기 있는 것도 함께 지워집니다.")
                if (list.isNotEmpty()) Note("${list.size}개, ${fileSize(list.sumOf { it.bytes })}", Modifier.padding(top = 6.dp, bottom = 10.dp))
                RowDivider()
            }
            if (stored != null && list.isEmpty()) item { Note("아직 넣은 것이 없습니다.", Modifier.padding(top = 14.dp)) }
            items(list, key = { it.file.toString() }) { item ->
                val used = draft.loras.any { it.file == item.file }
                Column(Modifier.fillMaxWidth().padding(top = 12.dp).testTag("stored:${item.name}")) {
                    Text(item.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        "랭크 ${item.rank}, ${fileSize(item.bytes)}", Modifier.padding(top = 2.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                    )
                    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(20.dp), Alignment.CenterVertically) {
                        TextAction(if (used) "목록에서 빼기" else "목록에 넣기", { if (used) vm.removeLora(item.file) else vm.useLora(item) })
                        Spacer(Modifier.weight(1f))
                        TextAction("이름", { renaming = item })
                        TextAction("교체", {
                            if (vm.mayPick() && vm.mayChange(item.file)) {
                                replacing = item.file
                                replace.launch(arrayOf("*/*"))
                            }
                        })
                        TextAction("삭제", { if (vm.mayChange(item.file)) removing = item }, color = MaterialTheme.colorScheme.error)
                    }
                    RowDivider()
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
        BottomBar {
            PrimaryButton(
                if (copying) "앱 안으로 복사하는 중" else "LoRA 파일 추가", { if (vm.mayPick()) add.launch(arrayOf("*/*")) },
                Modifier.testTag("addLora"), enabled = !copying,
            )
        }
    }
    removing?.let { item ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("‘${item.name}’을(를) 지울까요?") },
            text = { Text("앱 안의 파일 ${fileSize(item.bytes)}를 지웁니다. 이 LoRA를 담은 프리셋은 이것만 빼고 불러옵니다.") },
            confirmButton = { TextButton({ removing = null; vm.deleteLora(item) }) { Text("지우기", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton({ removing = null }) { Text("그대로 두기") } },
        )
    }
}
