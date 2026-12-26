package app.anima.phone.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewmodel.compose.viewModel
import app.anima.phone.gen.GenState
import kotlinx.coroutines.flow.collectLatest

/** 만들기 → 이전 결과 → 한 장 보기, 만들기 → 라이선스 → 전문, 만들기 → 설정 → 내 와일드카드, 만들기 → 프리셋, 만들기 → 크게 쓰기, 만들기나 설정 → LoRA 관리 */
@Composable
fun AnimaApp(vm: MainViewModel = viewModel { MainViewModel(checkNotNull(this[APPLICATION_KEY])) }) {
    var showHistory by rememberSaveable { mutableStateOf(false) }
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var showWildcards by rememberSaveable { mutableStateOf(false) }
    var showLoras by rememberSaveable { mutableStateOf(false) }
    var showPresets by rememberSaveable { mutableStateOf(false) }
    /** 크게 쓰는 칸. 부정 프롬프트면 true, 안 쓰면 null */
    var editing by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var favorites by rememberSaveable { mutableStateOf(false) }
    var showLicenses by rememberSaveable { mutableStateOf(false) }
    var licenseFile by rememberSaveable { mutableStateOf<String?>(null) }
    val history by vm.history.collectAsStateWithLifecycle()
    val filter = HistoryFilter(query, favorites)
    // 보던 그림은 즐겨찾기를 풀어 조건에서 벗어나도 닫지 않는다. 만들기 화면에서 연 것은 거르지 않는다
    val entries = remember(history, filter, openId, showHistory) { if (showHistory) history.filter { filter.shows(it) || it.id == openId } else history }
    val open = openId?.let { id -> entries.find { it.id == id } }
    val closeHistory = {
        showHistory = false
        query = ""
        favorites = false
    }
    // 한 장을 보고 돌아와도 목록이 그 자리에 있게 여기서 들고 있는다. 이전 결과를 나가면 버려서, 새로 열면 최근 것부터 보인다.
    val grid = if (showHistory) rememberLazyGridState() else null
    val closeDetail = {
        // 옆으로 넘겨 목록에 안 보이던 그림까지 갔으면 그 그림이 보이게 한다.
        val index = entries.indexOfFirst { it.id == openId }
        if (grid != null && index >= 0 && grid.layoutInfo.visibleItemsInfo.none { it.key == openId }) grid.requestScrollToItem(index)
        openId = null
    }
    val snackbar = remember { SnackbarHostState() }

    // 그리는 중에 화면이 꺼지면 시스템이 앱을 종료한다. 이전 결과를 보고 있을 때도 켜 둔다.
    val view = LocalView.current
    val generating = vm.generation.collectAsStateWithLifecycle().value is GenState.Running
    DisposableEffect(view, generating) {
        view.keepScreenOn = generating
        onDispose { view.keepScreenOn = false }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { vm.suggestions.release() }
    LaunchedEffect(vm) {
        vm.messages.collectLatest { snackbar.showSnackbar(it) } // 새 알림이 오면 앞의 것은 바로 내린다
    }
    // 앱을 벗어나면 그리다 종료될 수 있으니, 첫 번째 뒤로 가기는 알리기만 하고 그 글이 떠 있는 동안 또 누르면 내보낸다.
    // 안드로이드의 기본 뒤로 가기는 앱을 뒤로 보내기만 해서, 다시 열면 나갈 때의 화면이 그대로 나온다. 여기서는 완전히 닫는다.
    val activity = LocalActivity.current
    val copying by vm.copyingLora.collectAsStateWithLifecycle() // 닫으면 복사가 끊긴다
    BackHandler(!generating && !copying) { activity?.finish() }
    val warned = snackbar.currentSnackbarData?.visuals?.message == MainViewModel.LEAVE_WARNING
    BackHandler(generating && !warned, vm::warnLeaving)
    val adding by vm.adding.collectAsStateWithLifecycle()
    BackHandler(adding) { vm.setAdding(false) }
    // 나중에 적은 것이 먼저 받는다. 이전 결과나 라이선스에서 돌아오는 뒤로 가기는 그리는 중에도 막지 않는다.
    BackHandler(open != null || showHistory) { if (open != null) closeDetail() else closeHistory() }
    val leaveLicense = { if (licenseFile != null) licenseFile = null else showLicenses = false }
    BackHandler(showLicenses, leaveLicense)
    BackHandler(showSettings) { showSettings = false }
    BackHandler(showPresets) { showPresets = false }
    BackHandler(showLoras) { showLoras = false }
    BackHandler(editing != null && !showSettings) { editing = null }
    // 와일드카드 화면의 뒤로 가기는 그 화면이 받는다(고치던 것을 먼저 닫는다)

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box {
            when {
                open != null -> DetailScreen(
                    vm, entries, open, onShow = { openId = it.id },
                    onBack = closeDetail, onReuse = { openId = null; closeHistory() },
                )
                showLicenses -> LicenseScreens(vm, licenseFile, onOpen = { licenseFile = it }, onBack = leaveLicense)
                showLoras -> LoraScreen(vm) { showLoras = false }
                showWildcards -> WildcardFilesScreen(vm) { showWildcards = false }
                showSettings -> SettingsScreen(vm, onWildcards = { showWildcards = true }, onLoras = { showLoras = true }) { showSettings = false }
                showPresets -> PresetScreen(vm) { showPresets = false }
                editing != null -> EditorScreen(vm, editing == true, onSettings = { showSettings = true }) { editing = null }
                grid != null -> HistoryScreen(
                    vm, grid, filter, { query = it.query; favorites = it.favorites }, onBack = closeHistory, onOpen = { openId = it.id },
                )
                else -> MainScreen(
                    vm, onHistory = { showHistory = true }, onSettings = { showSettings = true }, onLicenses = { showLicenses = true },
                    onPresets = { showPresets = true }, onEdit = { editing = it },
                    onLoras = { showLoras = true }, onOpen = { openId = it.id },
                )
            }
            // 아래 생성 단추를 가리지 않는 높이
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 84.dp))
        }
    }
}
