package app.anima.phone

import android.app.Application
import android.util.Log
import app.anima.phone.backend.AnimaBackend
import app.anima.phone.backend.BackendProvider
import app.anima.phone.data.DraftStore
import app.anima.phone.data.HistoryEntry
import app.anima.phone.data.HistoryStore
import app.anima.phone.data.ImageExporter
import app.anima.phone.data.LicenseStore
import app.anima.phone.data.LoraStore
import app.anima.phone.data.PresetStore
import app.anima.phone.data.ReferenceStore
import app.anima.phone.data.SettingsStore
import app.anima.phone.data.TagStore
import app.anima.phone.gen.Connection
import app.anima.phone.gen.GenState
import app.anima.phone.gen.GenerationController
import app.anima.phone.gen.GenerationService
import app.anima.phone.gen.ModelImporter
import app.anima.phone.wildcard.WildcardFolder
import app.anima.phone.wildcard.Wildcards
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch

/** 화면보다 오래 사는 것들을 여기 둔다. */
open class AnimaApplication : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val backend: AnimaBackend by lazy { createBackend() }
    val history by lazy { HistoryStore(File(filesDir, "history")) }
    val exporter by lazy { ImageExporter(this, history) { settings.embed } }
    val presets by lazy { PresetStore(this) }
    val wildcardFiles by lazy { WildcardFolder(File(filesDir, "wildcard_files")) }
    val loras by lazy { LoraStore(this, File(filesDir, "loras")) { backend.inspectLora(it) } }
    val drafts by lazy { DraftStore(this) }
    val references by lazy { ReferenceStore(this) }
    val licenses by lazy { LicenseStore(assets) }
    val tags by lazy { TagStore(assets) }
    val settings by lazy { SettingsStore(this) }
    val wildcards by lazy { Wildcards(scope, File(filesDir, "wildcards"), wildcardServer, wildcardFiles) { settings.wakaakaUser } }
    val controller by lazy { GenerationController(scope, backend, history, File(filesDir, "generating"), ::autoSave) { GenerationService.start(this) } }
    val importer by lazy {
        ModelImporter(scope, backend, contentResolver, File(filesDir, "downloading"), { Connection.now(this) }) {
            GenerationService.start(this, importing = true)
        }
    }

    /** 자동 저장에 실패할 때마다 하나씩 나온다 */
    val autoSaveFailures = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    private suspend fun autoSave(entry: HistoryEntry) {
        if (!settings.autoSave) return
        try {
            exporter.saveToGallery(entry)
        } catch (e: Exception) { // 갤러리가 내는 예외는 여러 가지다. 그림은 앱 안에 있으니 알리기만 한다
            Log.e("AnimaGallery", "자동 저장 실패", e)
            autoSaveFailures.tryEmit(Unit)
        }
    }

    /** 화면이 보이는 동안은 완료 알림을 띄우지 않는다. */
    var inForeground = false

    /** 화면을 떠날 때 보이던 실패. 앱을 나갔다가 새로 열면 다시 보이지 않는다 */
    private var seenFailure: GenState? = null

    /** 화면이 가려질 때. 여기까지 나온 결과는 본 것이다 */
    fun leaveScreen() {
        inForeground = false
        settings.seenAt = System.currentTimeMillis()
        seenFailure = controller.state.value as? GenState.Failed
    }

    /** 앱을 완전히 나갔다가 새로 열었을 때. 전에 본 결과는 만들기 화면에 다시 보이지 않는다. 나가 있는 동안 완성된 것은 보인다 */
    fun openFresh() {
        settings.hideBefore = settings.seenAt
        if (seenFailure != null && controller.state.value === seenFailure && controller.queue.value.waiting == 0) controller.acknowledge()
    }

    protected open val wildcardServer get() = Wildcards.SITE
    protected open fun createBackend(): AnimaBackend = BackendProvider.create(this)

    override fun onCreate() {
        super.onCreate()
        GenerationService.createChannels(this)
        scope.launch { history.load() }
    }
}
