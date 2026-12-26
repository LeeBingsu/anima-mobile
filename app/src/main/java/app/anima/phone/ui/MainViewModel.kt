package app.anima.phone.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import android.util.Size
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.anima.phone.AnimaApplication
import app.anima.phone.backend.AnySize
import app.anima.phone.backend.Capabilities
import app.anima.phone.backend.ErrorCode
import app.anima.phone.backend.FakeBackend
import app.anima.phone.backend.FakeScenario
import app.anima.phone.backend.GenRequest
import app.anima.phone.backend.LoraUse
import app.anima.phone.backend.MAX_SEED
import app.anima.phone.backend.ModelChoice
import app.anima.phone.backend.RefMode
import app.anima.phone.backend.Reference
import app.anima.phone.data.Draft
import app.anima.phone.data.HistoryEntry
import app.anima.phone.data.ImageExporter
import app.anima.phone.data.BadLora
import app.anima.phone.data.LoraItem
import app.anima.phone.data.StoredLora
import app.anima.phone.data.PngText
import app.anima.phone.data.Preset
import app.anima.phone.data.PresetPart
import app.anima.phone.data.PromptSource
import app.anima.phone.data.UsedLora
import app.anima.phone.data.readParameters
import app.anima.phone.gen.Connection
import app.anima.phone.gen.GenJob
import app.anima.phone.gen.GenQueue
import app.anima.phone.gen.GenState
import app.anima.phone.gen.ImportState
import app.anima.phone.wildcard.ExpandError
import app.anima.phone.wildcard.Filled
import app.anima.phone.wildcard.Template
import app.anima.phone.wildcard.WildcardException
import app.anima.phone.wildcard.WildcardFolder
import app.anima.phone.wildcard.WildcardName
import app.anima.phone.wildcard.escape
import app.anima.phone.wildcard.escapeDynamic
import app.anima.phone.wildcard.stripCommentLines
import java.io.IOException
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface CapsState {
    data object Loading : CapsState
    data class Ready(val caps: Capabilities) : CapsState
    data class Error(val message: String) : CapsState
}

/** 생성하기 전에 와일드카드를 받아 펼치는 중. [error]가 있으면 그러다 실패한 것 */
data class Filling(val error: String? = null)

/** 펼친 (프롬프트, 부정 프롬프트)들. 펼칠 수 없으면 [problem] */
class Preview(val texts: List<Pair<String, String>>, val problem: String? = null)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as AnimaApplication
    private val controller = app.controller
    private val importer = app.importer
    private val fake = app.backend as? FakeBackend

    val isFake get() = fake != null
    val history = app.history.entries

    /** 만들기 화면에 보일 결과인가. 앱을 완전히 나갔다가 새로 열면 전에 본 것은 이전 결과에만 있다 */
    private val hideBefore = app.settings.hideBefore
    fun isRecent(entry: HistoryEntry) = entry.createdAt > hideBefore
    val generation: StateFlow<GenState> = controller.state
    val queue: StateFlow<GenQueue> = controller.queue

    /** 지난번에 앱이 종료되며 사라진, 기다리던 그림 수 */
    val lost get() = controller.lost

    /** 그리는 동안 다음에 그릴 것을 적는 중 */
    private val _adding = MutableStateFlow(false)
    val adding = _adding.asStateFlow()
    val models: StateFlow<ImportState> = importer.state

    /** 받다가 만 판마다 더 받을 바이트 */
    val unfinished: StateFlow<Map<String, Long>> = importer.unfinished

    /** 쓴 만큼 요금이 나올 수 있는 연결이라 받을지 물어보는 중 */
    private val _askMetered = MutableStateFlow<Connection?>(null)
    val askMetered = _askMetered.asStateFlow()

    private val _caps = MutableStateFlow<CapsState>(CapsState.Loading)
    val caps = _caps.asStateFlow()

    private val _draft = MutableStateFlow(app.drafts.load())
    val draft = _draft.asStateFlow()

    /** 태그와 와일드카드 이름 자동완성 */
    val suggestions = TagSuggestions(app.tags, app.wildcards, app.wildcardFiles, viewModelScope, app.settings, ::rememberWildcard)

    private val _filling = MutableStateFlow<Filling?>(null)
    val filling = _filling.asStateFlow()
    private var fillJob: Job? = null

    var autoSave by app.settings::autoSave
    var embed by app.settings::embed
    var wakaakaUser by app.settings::wakaakaUser
    suspend fun wildcardList(fresh: Boolean) = onMain { app.wildcards.list(fresh) }

    // init이 곧바로 쓰므로 그보다 위에 있어야 한다
    val presets = app.presets.items
    private val _copyingLora = MutableStateFlow(false)
    val copyingLora = _copyingLora.asStateFlow()

    private val _scenario = MutableStateFlow(fake?.scenario ?: FakeScenario.NORMAL)
    val scenario = _scenario.asStateFlow()

    private val _messages = Channel<String>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    init {
        refreshCapabilities()
        viewModelScope.launch { dropOldReferences() }
        viewModelScope.launch { moveOldLoras() }
        viewModelScope.launch { app.autoSaveFailures.collect { say("갤러리에 저장하지 못했습니다. 그림은 이전 결과에 있습니다.") } }
        viewModelScope.launch {
            controller.state.collect {
                if (it !is GenState.Running) _adding.value = false // 적던 것은 그대로 생성 화면에 남는다
                when (it) {
                    is GenState.Cancelled -> {
                        say("생성을 취소했습니다")
                        controller.acknowledge()
                    }
                    is GenState.Failed -> {
                        if (it.code == ErrorCode.MODEL_MISSING || it.code == ErrorCode.UNSUPPORTED_DEVICE) refreshCapabilities()
                    }
                    is GenState.Done -> queue.value.failed.let { n -> if (n > 0) say("${n}장은 만들지 못했습니다") }
                    else -> Unit
                }
            }
        }
        viewModelScope.launch {
            importer.state.collect {
                when (it) {
                    is ImportState.Cancelled -> {
                        say(
                            if (!it.downloading) "모델 넣기를 멈췄습니다. 다음에 남은 것부터 이어집니다."
                            else "모델 받기를 멈췄습니다. 받은 만큼은 남아 있습니다.",
                        )
                        importer.acknowledge()
                        refreshCapabilities()
                    }
                    is ImportState.Done -> refreshCapabilities()
                    is ImportState.Failed -> {
                        // 받는 동안 다른 판을 골랐으면 그림 자리에는 이 실패가 나오지 않는다.
                        if (readyCaps()?.chosen(_draft.value)?.id != it.modelId) say("${it.title}. ${it.message}")
                        refreshCapabilities()
                    }
                    else -> Unit
                }
            }
        }
    }

    /** 고른 판을 넣는다. */
    fun importModels(folder: Uri) {
        val model = readyCaps()?.chosen(_draft.value) ?: return
        controller.acknowledge()
        importer.start(folder, model.id)
    }

    /** 고른 판 받기를 시작했으면 true. 연결이 없으면 알리고, 쓴 만큼 요금이 나올 수 있으면 [askMetered]로 먼저 묻는다. */
    fun download(allowMetered: Boolean = false): Boolean {
        _askMetered.value = null
        val model = readyCaps()?.chosen(_draft.value) ?: return false
        val connection = Connection.now(app)
        when {
            connection == Connection.NONE -> say("인터넷에 연결돼 있지 않습니다. 연결한 뒤 다시 누르세요.")
            connection.metered && !allowMetered -> _askMetered.value = connection
            else -> {
                controller.acknowledge()
                importer.download(model.id, allowMetered)
                return true
            }
        }
        return false
    }
    fun declineMetered() { _askMetered.value = null }
    fun cancelImport() = importer.cancel()
    fun dismissImport() = importer.acknowledge()

    fun deleteModel(model: ModelChoice) {
        viewModelScope.launch {
            if (!app.backend.deleteModel(model.id)) return@launch say("그림을 그리거나 모델을 받는 중에는 지울 수 없습니다")
            importer.forget(model.id)
            importer.acknowledge()
            edit { if (it.modelId == model.id) it.copy(modelId = null) else it } // 남은 판이 있으면 그것을 쓴다
            say("${model.label} 모델을 지웠습니다")
            refreshCapabilities()
        }
    }

    fun refreshCapabilities() {
        viewModelScope.launch {
            _caps.value = try {
                val caps = app.backend.capabilities()
                edit { it.fitTo(caps) }
                CapsState.Ready(caps)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("AnimaUi", "capabilities 실패", e)
                CapsState.Error(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /** 저장해 둔 입력이 지금 백엔드가 되는 범위를 벗어나면 맞춘다. */
    private fun Draft.fitTo(caps: Capabilities) = copy(
        size = size.takeIf { it in caps.sizes } ?: caps.sizes.firstOrNull(),
        planId = planId.takeIf { id -> caps.plans.any { it.id == id } } ?: caps.plans.firstOrNull()?.id,
        modelId = modelId.takeIf { id -> caps.choices.any { it.id == id } },
        references = references.map { r ->
            if (caps.refModes.isEmpty() || caps.refModes.any { it.id == r.mode }) r else r.copy(mode = caps.refModes.first().id)
        },
    )

    private fun edit(change: (Draft) -> Draft) {
        val next = change(_draft.value)
        if (next == _draft.value) return
        cancelFilling() // 받는 동안 고치면 고친 것과 다른 그림이 나온다
        _draft.value = next
        app.drafts.save(next)
    }

    fun setPrompt(text: String) = edit { it.copy(prompt = text) }
    fun setNegativePrompt(text: String) = edit { it.copy(negativePrompt = text) }
    fun setPlan(id: String) = edit { it.copy(planId = id) }
    fun setSize(size: Size) = edit { it.copy(size = size, customSize = false) }

    /** 크기를 직접 적는다. 처음에는 고른 크기가 적혀 있다. */
    fun useCustomSize() = edit {
        if (it.widthText.isNotEmpty() || it.heightText.isNotEmpty()) it.copy(customSize = true)
        else it.copy(customSize = true, widthText = "${it.size?.width ?: ""}", heightText = "${it.size?.height ?: ""}")
    }
    fun setWidthText(text: String) = edit { it.copy(widthText = text.filter { c -> c in '0'..'9' }.take(SIDE_DIGITS)) }
    fun setHeightText(text: String) = edit { it.copy(heightText = text.filter { c -> c in '0'..'9' }.take(SIDE_DIGITS)) }
    fun setModel(id: String) = edit { it.copy(modelId = id) }
    fun setRefMode(slot: Int, id: String) = edit { d ->
        d.copy(references = d.references.mapIndexed { i, r -> if (i == slot) r.copy(mode = id) else r })
    }
    fun setTwoCharacters(on: Boolean) = edit { it.copy(twoCharacters = on) }
    fun setSeedFixed(fixed: Boolean) = edit {
        it.copy(seedFixed = fixed, seedText = if (fixed && it.seedText.isEmpty()) randomSeed().toString() else it.seedText)
    }
    fun setCount(count: Int) = edit { it.copy(count = count) }
    fun setSeedText(text: String) = edit { it.copy(seedText = text.filter(Char::isDigit).take(SEED_DIGITS)) }
    fun swapSides() = edit { it.copy(widthText = it.heightText, heightText = it.widthText) }

    /** 결과를 참조 그림으로 넣는다. 칸이 다 찼으면 마지막 칸을 바꾼다. */
    fun useAsReference(entry: HistoryEntry) {
        val max = readyCaps()?.maxReferences ?: return
        val used = _draft.value.references.size
        setReference(minOf(used, max - 1), Uri.fromFile(imageFile(entry)))
        say(if (used < max) "참조 그림에 넣었습니다" else "참조 그림의 마지막 칸을 바꿨습니다")
    }
    fun setFavorite(entry: HistoryEntry, on: Boolean) {
        viewModelScope.launch {
            try {
                app.history.setFavorite(entry.id, on)
            } catch (e: IOException) {
                Log.e("AnimaUi", "즐겨찾기 실패", e)
                say("저장하지 못했습니다. 저장 공간을 확인하세요.")
            }
        }
    }
    fun fixSeed(seed: Long) {
        edit { it.copy(seedFixed = true, seedText = seed.toString()) }
        say("시드를 $seed(으)로 고정했습니다")
    }

    /** [slot]번째(0부터) 그림을 바꾼다(따라 할 것은 그대로). 빈칸이면 맨 뒤에 넣는다. */
    fun setReference(slot: Int, source: Uri) {
        viewModelScope.launch {
            try {
                val copy = app.references.import(source)
                val caps = readyCaps()
                edit { d ->
                    val mode = d.references.getOrNull(slot)?.mode ?: newMode(d, caps ?: return@edit d)
                    d.copy(references = d.references.take(slot) + Reference(copy, mode) + d.references.drop(slot + 1))
                }
                dropOldReferences()
            } catch (e: IOException) {
                Log.w("AnimaUi", "참조 그림 읽기 실패", e)
                say("이 파일은 그림으로 읽을 수 없습니다. 다른 그림을 고르세요.")
            }
        }
    }

    fun clearReference(slot: Int) {
        edit { d -> d.copy(references = d.references.filterIndexed { i, _ -> i != slot }) }
        viewModelScope.launch { dropOldReferences() }
    }

    private suspend fun dropOldReferences() {
        if (controller.active) return
        val waiting = queue.value.batches.flatMap { it.jobs }.flatMap { it.request.references }
        app.references.deleteExcept((_draft.value.references + waiting).map { it.image })
    }

    // LoRA. 파일은 앱 안(LoraStore)에 있고, 입력에는 그 가운데 고른 것이 있다

    /** 앱 안에 둔 것들. 아직 안 읽었으면 null */
    val storedLoras = app.loras.items

    /** 앱 안으로 복사하고 목록에 넣는다. 랭크 상한 안이면 켜기까지 한다. */
    fun addLoras(sources: List<Uri>) = copyLora {
        val problems = mutableListOf<String>()
        var count = 0
        for (source in sources) tryLora({ problems += it }) {
            useLora(app.loras.add(source))
            count++
        }
        if (problems.isNotEmpty()) say((listOfNotNull("LoRA ${count}개를 넣었습니다".takeIf { count > 0 }) + problems.take(2)).joinToString(". "))
        else if (count > 1) say("LoRA ${count}개를 넣었습니다")
    }

    /** 목록에 넣고, 랭크 상한 안이면 켠다. */
    fun useLora(item: StoredLora) {
        if (_draft.value.loras.any { it.file == item.file }) return say("‘${item.name}’은(는) 이미 목록에 있습니다")
        edit { it.copy(loras = it.loras + LoraItem(item.file, item.name, item.rank, true, null)) }
        setLoraEnabled(item.file, true)
    }

    /** 그리는 중이거나 기다리는 그림이 쓰는 파일은 건드리지 않는다. */
    fun mayChange(file: Uri): Boolean {
        val running = (generation.value as? GenState.Running)?.job
        val used = (queue.value.batches.flatMap { it.jobs } + listOfNotNull(running)).any { job -> job.request.loras.any { it.file == file } }
        if (used) say("그리는 중이거나 기다리는 그림이 쓰는 LoRA입니다. 다 그린 뒤에 하세요.")
        return !used
    }

    fun replaceLora(file: Uri, source: Uri) = copyLora {
        val old = app.loras.items.value?.find { it.file == file } ?: return@copyLora
        if (!mayChange(file)) return@copyLora
        tryLora(::say) {
            app.loras.replace(old, source)
            edit(app.loras::sync)
            say("‘${old.name}’의 파일을 바꿨습니다")
        }
    }

    fun renameLora(item: StoredLora, name: String) {
        viewModelScope.launch {
            tryLora(::say) {
                if (app.loras.rename(item, name.trim())) edit(app.loras::sync) else say("같은 이름이 이미 있습니다. 다른 이름을 쓰세요.")
            }
        }
    }

    fun deleteLora(item: StoredLora) {
        if (!mayChange(item.file)) return
        viewModelScope.launch {
            app.loras.delete(item)
            edit(app.loras::sync)
            say("‘${item.name}’을(를) 지웠습니다")
        }
    }

    private fun copyLora(run: suspend () -> Unit) {
        if (_copyingLora.value) return say("LoRA를 복사하는 중입니다. 끝난 뒤에 다시 하세요.")
        _copyingLora.value = true
        viewModelScope.launch {
            try {
                run()
            } finally {
                _copyingLora.value = false
            }
        }
    }

    private suspend fun tryLora(onProblem: (String) -> Unit, run: suspend () -> Unit) {
        try {
            run()
        } catch (e: BadLora) {
            onProblem(e.message!!)
        } catch (e: IOException) {
            Log.w("AnimaUi", "LoRA 저장 실패", e)
            onProblem("LoRA 파일을 복사하지 못했습니다. 파일과 저장 공간을 확인하세요.")
        }
    }

    /** 0.6판까지는 고른 파일의 주소만 적어 두었다. 앱 안으로 복사하고 입력과 프리셋의 주소를 바꾼다. 못 옮긴 것은 그대로 둔다. */
    private suspend fun moveOldLoras() {
        app.loras.load()
        val old = (_draft.value.loras + presets.value.flatMap { it.draft.loras }).filter { it.supported && !app.loras.owns(it.file) }.map { it.file }.distinct()
        if (old.isNotEmpty()) _copyingLora.value = true
        val moved = mutableMapOf<Uri, StoredLora>()
        try {
            for (file in old) tryLora({ Log.w("AnimaUi", "옮기지 못한 LoRA: $it") }) { moved[file] = app.loras.add(file) }
        } finally {
            _copyingLora.value = false
        }
        fun Draft.move() = app.loras.sync(copy(loras = loras.map { l -> moved[l.file]?.let { l.copy(file = it.file) } ?: l }.distinctBy { it.file }))
        edit { it.move() }
        if (moved.isNotEmpty()) presets.value.filter { p -> p.draft.loras.any { it.file in moved } }.forEach { app.presets.put(it.copy(draft = it.draft.move())) }
        moved.keys.forEach { file ->
            try {
                app.contentResolver.releasePersistableUriPermission(file, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) { // 붙잡아 둔 것이 없었다
            }
        }
    }

    /** 랭크 상한을 넘기면 켜지 않는다. 이유는 화면이 그 LoRA 아래에 적는다. */
    fun setLoraEnabled(file: Uri, enabled: Boolean) {
        val item = _draft.value.loras.find { it.file == file } ?: return
        val limit = rankLimit(_draft.value, readyCaps() ?: return)
        if (enabled && _draft.value.enabledRank + item.rank > limit) return
        editLora(file) { it.copy(enabled = enabled) }
    }

    fun setLoraStrength(file: Uri, strength: Float) = editLora(file) { it.copy(strength = strength) }
    fun removeLora(file: Uri) = edit { d -> d.copy(loras = d.loras.filterNot { it.file == file }) }

    private fun editLora(file: Uri, change: (LoraItem) -> LoraItem) =
        edit { d -> d.copy(loras = d.loras.map { if (it.file == file) change(it) else it }) }

    /** 지금 입력으로 [Draft.count]장을 만든다. 그리는 중이면 대기열에 넣는다. */
    fun generate() {
        val caps = readyCaps() ?: return
        val d = _draft.value
        if (blockedReason(d, caps) != null) return
        if (fillJob?.isActive == true) return
        // 고정한 시드를 그대로 쓰면 똑같은 그림만 나오므로 장마다 1씩 늘린다
        val seeds = List(d.count) { i -> if (d.seedFixed) (d.seedText.toLong() + i) % (MAX_SEED + 1) else randomSeed() }
        val templates = listOf(Template(d.prompt), Template(d.negativePrompt))
        val names = templates.flatMap { it.refs }.mapNotNull { it.name?.lowercase() }
        edit { it.copy(wildcards = it.wildcards.filterKeys { name -> name.lowercase() in names }) }
        _filling.value = null
        val turn = nextTurn(d, templates, d.count)
        if (templates.all { it.refs.isEmpty() && !it.isDynamic }) {
            return start(d, caps, seeds, seeds.map { Filled(templates[0].expand(it), templates[1].expand(it)) })
        }
        _filling.value = Filling()
        fillJob = viewModelScope.launch {
            try {
                val filled = app.wildcards.fill(d.prompt, d.negativePrompt, seeds, d.wildcards, turn)
                // 앱이 뒤에 있으면 시스템이 그리기를 막거나 앱을 종료한다
                if (!app.inForeground && !controller.active) throw WildcardException("앱을 벗어나 있어서 시작하지 않았습니다. 다시 누르세요.")
                _filling.value = null
                start(d, caps, seeds, filled)
            } catch (e: WildcardException) {
                _filling.value = Filling(e.message)
            }
        }
    }

    /** {@…}와 {!…}가 쓸 차례. [take]장을 만들 것이면 그만큼 넘긴다. */
    private fun nextTurn(d: Draft, templates: List<Template>, take: Int): Long {
        if (templates.none { it.ordered }) return 0
        val text = d.prompt + "\n" + d.negativePrompt
        return app.settings.turnOf(text).also { if (take > 0) app.settings.advance(text, take) }
    }

    /** 지금 글이 어떻게 펼쳐지는지 몇 가지 뽑아 본다. 시드를 고정했으면 앞의 것부터 실제로 그릴 글이다. */
    suspend fun preview(): Preview = onMain(::expandSome)
    private suspend fun expandSome(): Preview {
        val d = _draft.value
        val caps = readyCaps()
        val seeds = List(PREVIEWS) { i -> d.seedText.toLongOrNull()?.takeIf { d.seedFixed }?.let { (it + i) and MAX_SEED } ?: randomSeed() }
        return try {
            val templates = listOf(Template(d.prompt), Template(d.negativePrompt))
            val filled = app.wildcards.fill(d.prompt, d.negativePrompt, seeds, d.wildcards, nextTurn(d, templates, 0))
            Preview(filled.map { it.prompt to it.negativePrompt }.distinct())
        } catch (e: ExpandError) {
            Preview(emptyList(), Template.explain(e) + ".")
        } catch (e: WildcardException) {
            Preview(emptyList(), e.message)
        }
    }

    // 프리셋

    /** [id]가 있으면 그 프리셋을 지금 값으로 바꾼다. */
    fun savePreset(name: String, parts: Set<PresetPart>, id: String? = null) {
        val clean = name.trim().ifEmpty { return }
        app.presets.put(if (id == null) Preset.of(clean, parts, _draft.value) else Preset.of(clean, parts, _draft.value, id))
        say(if (id == null) "프리셋 ‘$clean’을(를) 저장했습니다" else "프리셋 ‘$clean’을(를) 지금 값으로 바꿨습니다")
    }
    fun renamePreset(preset: Preset, name: String) = name.trim().ifEmpty { null }?.let { app.presets.put(preset.copy(name = it)) }
    fun removePreset(preset: Preset) = app.presets.remove(preset.id)
    fun applyPreset(preset: Preset) {
        edit { d -> app.loras.sync(preset.applyTo(d)).let { next -> readyCaps()?.let { next.fitTo(it) } ?: next } }
        val lost = preset.draft.loras.filter { l -> _draft.value.loras.none { it.file == l.file } }
        say("프리셋 ‘${preset.name}’을(를) 불러왔습니다" + if (lost.isEmpty()) "" else ". 지운 LoRA는 뺐습니다: ${lost.joinToString(", ") { it.name }}")
    }
    fun prependPreset(preset: Preset) {
        val before = _draft.value
        edit(preset::prependTo)
        say(if (_draft.value == before) "이미 들어 있습니다" else "프리셋 ‘${preset.name}’의 글을 앞에 붙였습니다")
    }

    /** 다른 앱이나 이 앱이 png에 적어 둔 프롬프트와 설정을 불러온다. 불러왔으면 true */
    suspend fun loadFrom(image: Uri): Boolean {
        val text = onMain { withContext(Dispatchers.IO) {
            try {
                app.contentResolver.openInputStream(image)?.buffered()?.use(PngText::read)
            } catch (e: Exception) { // 제공 앱이 SecurityException을 내기도 한다
                Log.w("AnimaUi", "그림 읽기 실패", e)
                null
            }
        } }
        if (text == null) {
            say("이 그림에는 프롬프트가 적혀 있지 않습니다. 메신저나 SNS를 거친 그림은 적힌 글이 지워집니다.")
            return false
        }
        val read = readParameters(text)
        val size = read.width?.let { w -> read.height?.let { h -> Size(w, h) } }
        val listed = size != null && size in readyCaps()?.sizes.orEmpty()
        val custom = size != null && !listed && AnySize.problem(size) == null
        edit { d ->
            d.copy(
                prompt = literal(read.prompt), negativePrompt = literal(read.negativePrompt), wildcards = emptyMap(),
                seedFixed = read.seed != null && read.seed in 0..MAX_SEED || d.seedFixed && read.seed == null,
                seedText = read.seed?.takeIf { it in 0..MAX_SEED }?.toString() ?: d.seedText,
                size = if (listed) size else d.size, customSize = custom || !listed && d.customSize,
                widthText = if (custom) "${size!!.width}" else d.widthText, heightText = if (custom) "${size!!.height}" else d.heightText,
            )
        }
        say("그림에 적힌 설정을 불러왔습니다." + if (size != null && !listed && !custom) " 크기 ${size.width}×${size.height}는 쓸 수 없어 그대로 둡니다." else "")
        return true
    }

    /** 이미 펼친 글을 칸에 넣을 때, 다시 펼쳐지지 않게 한다 */
    private fun literal(text: String) = escapeDynamic(escape(text))

    // 내 와일드카드 파일

    private val _files = MutableStateFlow<List<WildcardFolder.Item>?>(null)

    /** 아직 안 읽었으면 null */
    val wildcardFiles = _files.asStateFlow()
    fun loadWildcardFiles() { viewModelScope.launch { _files.value = onFiles { list() } } }
    suspend fun readWildcardFile(name: String): String = onFiles { read(name) }

    /** [old]를 [name]으로 저장한다. 저장했으면 true */
    suspend fun saveWildcardFile(old: String?, name: String, text: String): Boolean {
        val clean = WildcardFolder.cleanName(name)
        if (clean == null) say("쓸 수 없는 이름입니다. 글자, 숫자, _, -, /를 쓰세요.")
        else try {
            val taken = onFiles { clean != old && clean in names() }
            if (taken) say("같은 이름이 이미 있습니다. 다른 이름을 쓰세요.")
            else {
                onFiles {
                    write(clean, text)
                    if (old != null && old != clean) delete(old)
                }
                _files.value = onFiles { list() }
                return true
            }
        } catch (e: IOException) {
            Log.e("AnimaUi", "와일드카드 저장 실패", e)
            say("저장하지 못했습니다. 저장 공간을 확인하세요.")
        }
        return false
    }
    /** 고른 파일의 글. 여러 이름이 든 파일이면 모두 이어 붙인다. 읽을 수 없으면 알리고 null */
    suspend fun wildcardText(source: Uri): String? = try {
        onFiles { open(source) { name, input -> parse(name, input) } }.values.joinToString("\n") { it.trimEnd() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) { // 제공 앱마다 다른 예외를 낸다
        Log.w("AnimaUi", "와일드카드 읽기 실패", e)
        say((e as? IOException)?.message ?: "파일을 읽을 수 없습니다.")
        null
    }
    private fun <T> open(source: Uri, read: (String, java.io.InputStream) -> T): T {
        val name = app.contentResolver.query(source, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: source.lastPathSegment.orEmpty().substringAfterLast('/')
        return (app.contentResolver.openInputStream(source) ?: throw IOException("파일을 열 수 없습니다.")).use { read(name, it) }
    }
    fun deleteWildcardFile(name: String) {
        viewModelScope.launch {
            onFiles { delete(name) }
            _files.value = onFiles { list() }
            say("__${name}__을(를) 지웠습니다")
        }
    }
    fun importWildcardFiles(sources: List<Uri>) {
        viewModelScope.launch {
            var count = 0
            val problems = mutableListOf<String>()
            for (source in sources) {
                var name = source.lastPathSegment.orEmpty().substringAfterLast('/')
                try {
                    count += onFiles { open(source) { shown, input -> name = shown; import(shown, input) } }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) { // 제공 앱마다 다른 예외를 낸다
                    Log.w("AnimaUi", "와일드카드 넣기 실패: $name", e)
                    problems += "$name: ${(e as? IOException)?.message ?: "읽을 수 없습니다."}"
                }
            }
            _files.value = onFiles { list() }
            say((listOfNotNull("와일드카드 ${count}개를 넣었습니다".takeIf { count > 0 }) + problems.take(2)).joinToString(". "))
        }
    }
    private suspend fun <T> onFiles(run: WildcardFolder.() -> T): T = onMain { withContext(Dispatchers.IO) { app.wildcardFiles.run() } }

    /** 화면이 기다리는 일은 메인 스레드에서 끝낸다. 다른 스레드에서 끝나 그대로 화면의 값을 바꾸면 갱신이 빠질 수 있다 */
    private suspend fun <T> onMain(run: suspend () -> T): T = withContext(Dispatchers.Main.immediate) { run() }

    fun cancelFilling() {
        fillJob?.cancel()
        _filling.value = null
    }

    private fun rememberWildcard(picked: WildcardName) =
        edit { d -> d.copy(wildcards = d.wildcards.filterKeys { !it.equals(picked.name, ignoreCase = true) } + (picked.name to picked.id)) }

    private fun start(d: Draft, caps: Capabilities, seeds: List<Long>, filled: List<Filled>) {
        val jobs = seeds.zip(filled).filter { (_, text) -> text.prompt.isNotBlank() }.map { (seed, text) -> jobOf(d, caps, seed, text) }
        if (jobs.isEmpty()) {
            _filling.value = Filling("고른 보기가 모두 비어 프롬프트가 없습니다. 프롬프트나 시드를 바꾸세요.")
            return
        }
        importer.acknowledge()
        suggestions.release() // 그리는 동안에는 메모리가 빠듯하다
        val dropped = seeds.size - jobs.size
        val notes = listOfNotNull("대기열에 ${jobs.size}장을 넣었습니다".takeIf { controller.active }, "빈 글이 나온 ${dropped}장은 뺐습니다".takeIf { dropped > 0 })
        if (notes.isNotEmpty()) say(notes.joinToString(". "))
        setAdding(false)
        controller.start(jobs)
    }

    private fun jobOf(d: Draft, caps: Capabilities, seed: Long, text: Filled): GenJob {
        val source = PromptSource(d.prompt.trim(), d.negativePrompt.trim(), text.ids)
        val changed = source.prompt != text.prompt || source.negativePrompt != text.negativePrompt
        val job = jobOf(d.copy(prompt = text.prompt, negativePrompt = text.negativePrompt), caps, seed)
        return job.copy(source = source.takeIf { changed })
    }

    fun setAdding(on: Boolean) {
        if (_adding.value == on) return
        _adding.value = on
        if (!on) suggestions.release()
    }

    private fun jobOf(d: Draft, caps: Capabilities, seed: Long): GenJob {
        val plan = caps.plans.first { it.id == d.planId }
        val model = caps.chosen(d)
        val loras = if (caps.loraRankLimit > 0) d.loras.filter { it.enabled } else emptyList()
        val request = GenRequest(
            prompt = d.prompt.trim(),
            seed = seed,
            size = d.finalSize!!,
            planId = plan.id,
            references = if (caps.refModes.isEmpty()) emptyList() else d.references.take(caps.maxReferences),
            loras = loras.map { LoraUse(it.file, it.strength) },
            negativePrompt = d.negativePrompt.trim(),
            twoCharacters = usesTwo(d, caps),
            modelId = model.id,
        )
        return GenJob(request, plan, modesOf(d, caps), loras.map { UsedLora(it.name, it.strength) }, model.label)
    }

    fun cancel() = controller.cancel()
    fun skip() = controller.skip()
    fun removeBatch(id: Int) = controller.remove(id)
    fun resumeQueue() {
        importer.acknowledge()
        suggestions.release()
        controller.resume()
    }
    fun clearQueue() {
        controller.clearWaiting()
        viewModelScope.launch { dropOldReferences() }
    }

    /** 다른 창을 열어도 되면 true. 그리는 중에 다른 창이 앱을 가리면 시스템이 앱을 종료할 수 있다. */
    fun mayPick(): Boolean {
        if (controller.active) say("그리는 중에는 파일을 고를 수 없습니다. 다 그린 뒤에 고르세요.")
        return !controller.active
    }
    fun warnLeaving() = say(LEAVE_WARNING)
    fun dismissError() = controller.acknowledge()

    fun saveToGallery(entry: HistoryEntry) = saveToGallery(listOf(entry))

    /** 하나가 안 돼도 나머지는 저장한다. 갤러리에서도 최근 것이 앞에 오게 오래된 것부터 넣는다. */
    fun saveToGallery(entries: List<HistoryEntry>) {
        viewModelScope.launch {
            var saved = 0
            for (entry in entries.sortedBy { it.createdAt }) {
                try {
                    app.exporter.saveToGallery(entry)
                    saved++
                } catch (e: IOException) {
                    Log.e("AnimaUi", "갤러리 저장 실패", e)
                }
            }
            say(
                when {
                    saved == 0 -> "저장하지 못했습니다. 저장 공간을 확인하세요."
                    saved < entries.size -> "${entries.size}장 중 ${saved}장만 저장했습니다. 저장 공간을 확인하세요."
                    saved == 1 -> "갤러리의 ${ImageExporter.ALBUM} 앨범에 저장했습니다"
                    else -> "${saved}장을 갤러리의 ${ImageExporter.ALBUM} 앨범에 저장했습니다"
                },
            )
        }
    }

    /** 그리는 중에는 null. 공유 창이 앱을 가리면 시스템이 앱을 종료할 수 있다. */
    fun shareIntent(entry: HistoryEntry): Intent? {
        if (!controller.active) return app.exporter.shareIntent(entry)
        say("그리는 중에는 공유할 수 없습니다. 다 그린 뒤에 공유하세요.")
        return null
    }

    /** 출처를 브라우저로 연다. 공유와 같은 이유로 그리는 중에는 null */
    fun linkIntent(url: String): Intent? {
        if (!controller.active) return Intent(Intent.ACTION_VIEW, Uri.parse(url))
        say("그리는 중에는 링크를 열 수 없습니다. 다 그린 뒤에 여세요.")
        return null
    }
    fun linkFailed(url: String) = say("링크를 열 앱이 없습니다. 주소: $url")
    val licenses get() = app.licenses

    fun imageFile(entry: HistoryEntry) = app.history.imageFile(entry.id)
    fun thumbFile(entry: HistoryEntry) = app.history.thumbFile(entry.id)

    fun delete(entries: List<HistoryEntry>) {
        viewModelScope.launch {
            entries.forEach { app.history.delete(it.id) }
            say(if (entries.size == 1) "삭제했습니다" else "${entries.size}장을 삭제했습니다")
        }
    }

    /** 같은 그림이 나오게 그림에 쓴 글을 불러온다. [original]이면 펼치기 전의 글을 불러와 새 조합을 뽑는다. */
    fun reuse(entry: HistoryEntry, original: Boolean = false) {
        val source = entry.info.source.takeIf { original }
        val caps = readyCaps()
        val size = Size(entry.width, entry.height)
        val listed = size in caps?.sizes.orEmpty()
        val custom = !listed && AnySize.problem(size) == null
        val model = caps?.choices?.find { it.id == entry.info.modelId }
        edit { d ->
            val plans = caps?.plans.orEmpty()
            d.copy(
                prompt = source?.prompt ?: literal(entry.info.prompt), // 그림에 쓴 글은 다시 펼쳐지지 않게 한다
                negativePrompt = source?.negativePrompt ?: literal(entry.info.negativePrompt), // 안 쓴 결과면 지금 칸을 비운다
                wildcards = source?.wildcards.orEmpty(),
                seedFixed = source == null,
                count = if (source == null) 1 else d.count,
                seedText = entry.info.seed.toString(),
                planId = entry.info.planId.takeIf { id -> plans.any { it.id == id } } ?: d.planId,
                size = if (listed) size else d.size,
                customSize = if (listed) false else custom || d.customSize,
                widthText = if (custom) "${size.width}" else d.widthText,
                heightText = if (custom) "${size.height}" else d.heightText,
                modelId = model?.id ?: d.modelId, // 아직 없는 판이어도 고른다. 다른 판으로 그리면 다른 그림이 나온다
            )
        }
        val again = listOfNotNull("참조 그림".takeIf { entry.info.refModes.isNotEmpty() }, "LoRA".takeIf { entry.info.loras.isNotEmpty() })
        val lost = listOfNotNull("크기".takeIf { !listed && !custom }, "모델".takeIf { model == null })
        say(
            (if (source == null) "프롬프트와 설정을 불러왔습니다." else "적은 글과 설정을 불러왔습니다. 시드가 무작위라 새 조합이 나옵니다.") +
                (if (lost.isEmpty()) "" else " 이제 쓸 수 없는 ${lost.joinToString(", ")}: 지금 값을 그대로 씁니다.") +
                (if (model?.ready == false) " ${model.label} 모델은 받아야 그릴 수 있습니다." else "") +
                if (again.isEmpty()) "" else " 따로 고를 것: ${again.joinToString(", ")}",
        )
    }

    fun setScenario(scenario: FakeScenario) {
        fake?.scenario = scenario
        _scenario.value = scenario
        controller.acknowledge()
        importer.acknowledge()
        refreshCapabilities()
    }

    private fun readyCaps() = (_caps.value as? CapsState.Ready)?.caps
    private fun say(text: String) {
        _messages.trySend(text)
    }

    companion object {
        const val LEAVE_WARNING = "지금 나가면 그림이 중단될 수 있습니다. 나가려면 한 번 더 누르세요."
        private const val PREVIEWS = 5
        private const val SEED_DIGITS = 18 // Long 범위 안
        private const val SIDE_DIGITS = 4
        private fun randomSeed() = Random.nextLong(MAX_SEED + 1)

        /** 넣은 그림마다의 모드(칸 순서) */
        fun modesOf(d: Draft, caps: Capabilities): List<RefMode> =
            d.references.take(caps.maxReferences).mapNotNull { r -> caps.refModes.find { it.id == r.mode } }

        /** '두 캐릭터'가 실제로 쓰이는가. 캐릭터를 따라 하는 그림이 없으면 켜 두어도 뜻이 없다. */
        fun usesTwo(d: Draft, caps: Capabilities) =
            d.twoCharacters && caps.twoCharacters != null && modesOf(d, caps).any { it.character }

        /** '두 캐릭터'를 켰는데 캐릭터 그림이 너무 많을 때의 안내. 괜찮으면 null */
        fun tooManyCharacters(d: Draft, caps: Capabilities): String? {
            val max = caps.twoCharacters?.maxImages ?: return null
            if (!usesTwo(d, caps) || modesOf(d, caps).count { it.character } <= max) return null
            val other = caps.refModes.find { !it.character }
            return "두 캐릭터를 켜면 캐릭터 그림은 ${max}장까지입니다. " +
                if (other != null) "남는 그림은 ${other.label}만 따라 하게 바꾸세요." else "남는 그림을 지우세요."
        }

        /** 새로 넣는 그림의 모드. 두 캐릭터의 자리가 다 찼으면 바로 막히지 않게 캐릭터가 아닌 것으로 한다. */
        private fun newMode(d: Draft, caps: Capabilities): String {
            val full = usesTwo(d, caps) && modesOf(d, caps).count { it.character } >= caps.twoCharacters!!.maxImages
            return (caps.refModes.find { !it.character }.takeIf { full } ?: caps.refModes.first()).id
        }

        /** 지금 넣은 참조 그림들과 함께 쓸 때, 켠 LoRA들의 랭크 합 상한 */
        fun rankLimit(d: Draft, caps: Capabilities): Int {
            val modes = modesOf(d, caps)
            if (modes.isEmpty()) return caps.loraRankLimit
            val limit = modes.minOf { it.loraRankLimit }
            return if (usesTwo(d, caps)) minOf(limit, caps.twoCharacters!!.loraRankLimit) else limit
        }

        /** 생성할 수 없는 이유. 없으면 null */
        /** 직접 적은 크기로 만들 수 없는 까닭 */
        fun sizeProblem(d: Draft): String? =
            if (!d.customSize) null else d.finalSize?.let(AnySize::problem) ?: "가로와 세로를 입력하세요.".takeIf { d.finalSize == null }

        fun blockedReason(d: Draft, caps: Capabilities): String? = when {
            !caps.deviceSupported -> "이 기기에서는 생성할 수 없습니다."
            !caps.modelReady -> "모델 파일이 있어야 생성할 수 있습니다."
            !caps.chosen(d).ready -> "${caps.chosen(d).label} 모델을 받거나 다른 모델을 고르세요."
            !d.customSize && d.size == null || caps.plans.none { it.id == d.planId } -> "크기나 속도를 고를 수 없습니다."
            sizeProblem(d) != null -> sizeProblem(d)
            stripCommentLines(d.prompt).isBlank() -> "프롬프트를 입력하세요."
            Template.problem(d.prompt) != null -> "프롬프트: ${Template.problem(d.prompt)}."
            Template.problem(d.negativePrompt) != null -> "부정 프롬프트: ${Template.problem(d.negativePrompt)}."
            d.seedFixed && d.seedText.isEmpty() -> "고정할 시드를 입력하세요."
            d.seedFixed && d.seedText.toLong() > MAX_SEED -> "시드는 0부터 ${MAX_SEED}까지 쓸 수 있습니다."
            tooManyCharacters(d, caps) != null -> tooManyCharacters(d, caps)
            caps.loraRankLimit > 0 && d.enabledRank > rankLimit(d, caps) ->
                "켠 LoRA의 랭크 합이 상한을 넘습니다. " + when {
                    d.enabledRank <= rankLimit(d.copy(twoCharacters = false), caps) -> "LoRA나 두 캐릭터를 끄세요."
                    d.enabledRank <= caps.loraRankLimit -> "LoRA를 끄거나 참조 그림을 바꾸세요."
                    else -> "LoRA를 끄세요."
                }
            else -> null
        }
    }
}
