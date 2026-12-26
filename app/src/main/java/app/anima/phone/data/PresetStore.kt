package app.anima.phone.data

import android.content.Context
import androidx.core.content.edit
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** 프리셋에 담는 것. 시드와 참조 그림은 그림마다 다른 것이라 담지 않는다 */
enum class PresetPart(val label: String) { PROMPT("프롬프트"), NEGATIVE("부정 프롬프트"), SIZE("크기와 속도"), LORAS("LoRA") }

/** [draft] 가운데 [parts]만 쓴다 */
data class Preset(val id: String, val name: String, val parts: Set<PresetPart>, val draft: Draft) {
    /** [now]에서 담은 것만 바꾼다. */
    fun applyTo(now: Draft): Draft {
        var d = now
        if (PresetPart.PROMPT in parts) d = d.copy(prompt = draft.prompt)
        if (PresetPart.NEGATIVE in parts) d = d.copy(negativePrompt = draft.negativePrompt)
        if (PresetPart.SIZE in parts) {
            d = d.copy(
                size = draft.size ?: d.size, customSize = draft.customSize, widthText = draft.widthText, heightText = draft.heightText,
                planId = draft.planId ?: d.planId,
            )
        }
        if (PresetPart.LORAS in parts) {
            // 목록에 있는 LoRA는 그대로 두고, 담긴 것만 그 강도로 켠다. 목록에서 지웠던 것은 다시 넣는다
            val wanted = draft.loras.associateBy { it.file }
            val known = d.loras.map { it.file }.toSet()
            d = d.copy(
                loras = d.loras.map { l -> wanted[l.file]?.let { l.copy(strength = it.strength, enabled = l.supported) } ?: l.copy(enabled = false) } +
                    draft.loras.filter { it.file !in known },
            )
        }
        return d.copy(wildcards = d.wildcards + draft.wildcards)
    }

    /** 글만 지금 글의 앞에 붙인다. 이미 들어 있으면 그대로 둔다. */
    fun prependTo(now: Draft): Draft {
        fun join(add: String, text: String) = when {
            add.isBlank() || add.trim().trimEnd(',') in text -> text
            text.isBlank() -> add
            else -> add.trim().trimEnd(',') + ", " + text.trimStart()
        }
        return now.copy(
            prompt = if (PresetPart.PROMPT in parts) join(draft.prompt, now.prompt) else now.prompt,
            negativePrompt = if (PresetPart.NEGATIVE in parts) join(draft.negativePrompt, now.negativePrompt) else now.negativePrompt,
            wildcards = now.wildcards + draft.wildcards,
        )
    }

    val hasText get() = PresetPart.PROMPT in parts || PresetPart.NEGATIVE in parts

    companion object {
        /** [parts]에 드는 것만 남겨 담는다. */
        fun of(name: String, parts: Set<PresetPart>, d: Draft, id: String = UUID.randomUUID().toString()): Preset {
            val size = PresetPart.SIZE in parts
            val text = PresetPart.PROMPT in parts || PresetPart.NEGATIVE in parts
            return Preset(
                id, name, parts,
                Draft(
                    prompt = if (PresetPart.PROMPT in parts) d.prompt else "",
                    negativePrompt = if (PresetPart.NEGATIVE in parts) d.negativePrompt else "",
                    size = d.size.takeIf { size }, planId = d.planId.takeIf { size },
                    customSize = size && d.customSize, widthText = if (size) d.widthText else "", heightText = if (size) d.heightText else "",
                    loras = if (PresetPart.LORAS in parts) d.loras.filter { it.enabled } else emptyList(),
                    wildcards = if (text) d.wildcards else emptyMap(),
                ),
            )
        }
    }
}

/** 메인 스레드에서만 부른다. */
class PresetStore(context: Context) {
    private val prefs = context.getSharedPreferences("presets", Context.MODE_PRIVATE)
    private val _items = MutableStateFlow(load())

    /** 만든 순서대로 */
    val items: StateFlow<List<Preset>> = _items.asStateFlow()

    /** 같은 id가 있으면 그 자리에서 바꾸고, 없으면 맨 뒤에 넣는다. */
    fun put(preset: Preset) = set(
        if (_items.value.any { it.id == preset.id }) _items.value.map { if (it.id == preset.id) preset else it } else _items.value + preset,
    )

    fun remove(id: String) = set(_items.value.filterNot { it.id == id })

    private fun set(items: List<Preset>) {
        _items.value = items
        val a = JSONArray(items.map { p ->
            JSONObject().put("id", p.id).put("name", p.name).put("parts", JSONArray(p.parts.map { it.name })).put("draft", DraftStore.encode(p.draft))
        })
        prefs.edit { putString(KEY, a.toString()) }
    }

    private fun load(): List<Preset> {
        val a = try {
            JSONArray(prefs.getString(KEY, null) ?: return listOf(RECOMMENDED))
        } catch (_: JSONException) {
            return emptyList()
        }
        return (0 until a.length()).mapNotNull { i ->
            try {
                val o = a.getJSONObject(i)
                val parts = o.getJSONArray("parts").run { List(length()) { getString(it) } }
                Preset(o.getString("id"), o.getString("name"), PresetPart.entries.filter { it.name in parts }.toSet(), DraftStore.decode(o.getJSONObject("draft")))
            } catch (_: JSONException) {
                null
            }
        }
    }

    companion object {
        private const val KEY = "json"

        /** Anima 모델 카드가 권하는 글. 지우면 다시 생기지 않는다 */
        private val RECOMMENDED = Preset(
            "anima", "Anima 권장 품질 태그", setOf(PresetPart.PROMPT, PresetPart.NEGATIVE),
            Draft(
                prompt = "masterpiece, best quality, score_7, safe",
                negativePrompt = "worst quality, low quality, score_1, score_2, score_3, artist name, blurry, jpeg artifacts, chromatic aberration",
            ),
        )
    }
}
