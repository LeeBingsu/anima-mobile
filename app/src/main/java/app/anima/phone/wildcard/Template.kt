package app.anima.phone.wildcard

import org.json.JSONArray
import org.json.JSONObject

/** 사용자가 적은 프롬프트. 줄 주석을 지우고 `${이름}`까지 읽어 둔 것 */
class Template(text: String) {
    /** 다이나믹 프롬프트에만 있는 문법을 쓴 글이면 null이 아니다 */
    private val dynamic: Dynamic?
    private val source: String

    init {
        val whole = stripSlashComments(stripCommentLines(text))
        val short = stripHashComments(whole)
        fun read(s: String) = try { Dynamic.read(s) } catch (_: ExpandError) { null }
        // 줄 중간의 #은 다이나믹 프롬프트에서만 메모다. 와카아카의 글에서는 그대로 두되, 두면 못 읽는 글이면 메모로 본다
        val found = read(short)?.takeIf { it.used || short != whole && read(whole) == null }
        source = if (found != null) short else whole
        dynamic = (found ?: Dynamic.read(whole)).takeIf { it.used }
    }

    private val nodes = if (dynamic != null) emptyList() else parse(source, names = true)

    /** 받아야 하는 와카아카 와일드카드들 */
    val refs = dynamic?.refs ?: refsIn(nodes)

    /** 다이나믹 프롬프트 문법을 썼는지. 펼치다 실패할 수 있다(없는 파일이나 변수) */
    val isDynamic get() = dynamic != null

    /** @나 !가 있어, 지금까지 만든 장수에 따라 결과가 달라지는지 */
    val ordered get() = dynamic?.ordered == true

    /** 펼칠 것이 없는 글은 다듬지도 않고 적은 그대로 쓴다. 와일드카드가 없던 때와 같은 그림이 나와야 한다. */
    private val plain = nodes.all { it is Literal }

    /** 이름을 [ids]로 바꿔 펼친다. [bundles]의 뒤에 있는 것이 이긴다. [turn]은 [Dynamic.expand]에 쓴다. */
    fun expand(
        seed: Long, ids: Map<String, String> = emptyMap(), bundles: List<Bundle> = emptyList(),
        files: WildcardFiles = WildcardFiles.NONE, turn: Long = 0, check: () -> Unit = {},
    ): String {
        fun idOf(ref: Ref) = "\${w:${ref.id ?: ids.getValue(ref.name!!)}}"
        if (dynamic != null) {
            val got = dynamic.expand(seed, turn, files, check) { ref, own -> expandStored(idOf(ref), own, bundles, check) }
            return (if (dynamic.parts.all { it is Text }) got else tidy(cleanup(got))).trim()
        }
        if (plain) return nodes.joinToString("") { (it as Literal).text }.trim()
        val stored = StringBuilder(source)
        refs.sortedByDescending { it.start }.forEach { stored.replace(it.start, it.end, idOf(it)) }
        return tidy(expandStored(stored.toString(), seed, bundles, check)).trim()
    }

    /** 와카아카 문법만 있고 이름은 모두 ID로 바꾼 글을 펼친다. */
    private fun expandStored(text: String, seed: Long, bundles: List<Bundle>, check: () -> Unit): String {
        val lock = JSONObject()
        val docs = JSONObject()
        for (b in bundles) {
            b.lock.forEach { (id, hash) -> lock.put(id, hash) }
            b.docs.forEach { (hash, doc) -> docs.put(hash, doc) }
        }
        // 항목 id "t"는 난수 경로에 들어간다. 바꾸면 ComfyUI 노드와 결과가 달라진다
        docs.put(ROOT, JSONObject().put("schema", 1).put("items", JSONArray().put(JSONObject().put("id", "t").put("text", text))))
        val bundle = JSONObject().put("format", 1).put("root", ROOT).put("lock", lock).put("docs", docs)
        return Expander(bundle, maxDepth = 17, check = check).expand(seed.toULong()) // 이 글이 깊이를 1 더한다
    }

    companion object {
        private const val ROOT = "root" // 해시는 늘 12자라 겹치지 않는다

        /** 잘못 적은 곳이 있으면 고칠 수 있게 알려 줄 글, 없으면 null */
        fun problem(text: String): String? = try {
            Template(text)
            null
        } catch (e: ExpandError) {
            explain(e)
        }

        fun explain(e: ExpandError) = when (e.code) {
            "E_UNCLOSED_CHOICE" -> "닫히지 않은 {가 있습니다. 글자로 쓰려면 \\{로 적으세요"
            "E_UNMATCHED_CLOSE" -> "짝이 없는 }가 있습니다. 글자로 쓰려면 \\}로 적으세요"
            "E_UNCLOSED_REF" -> "닫히지 않은 \${가 있습니다"
            "E_REF_EMPTY" -> "이름이 빈 \${}가 있습니다"
            "E_REF_INVALID", "E_REF_RESERVED" -> "\${} 안에 쓸 수 없는 글자가 있습니다"
            "E_NESTING" -> "{가 너무 깊게 겹쳤습니다"
            "E_CHOICE_WEIGHT" -> "{3*a|b}의 숫자는 0~1000000의 정수여야 하고 모두 0이면 안 됩니다"
            "E_BOUND" -> "{2$${"$"}a|b}의 숫자가 너무 큽니다"
            "E_WRAP" -> "%{…}에는 %{(…:1.2)$${"$"}내용}처럼 $${"$"}가 있어야 합니다"
            "E_NO_FILE" -> "__${e.wildcard}__: 그런 이름의 와일드카드 파일이 없습니다. 설정의 내 와일드카드에서 넣으세요"
            "E_VARIABLE" -> "\${${e.wildcard}}: 정하지 않은 변수입니다. 앞에 \${${e.wildcard}=값}을 적으세요"
            "E_VARIABLE_LOOP" -> "\${${e.wildcard}}: 변수가 자기 자신을 부릅니다"
            "E_DEPTH", "E_BUDGET" -> "와일드카드가 너무 커서 펼칠 수 없습니다"
            else -> "와일드카드에 문제가 있어 펼칠 수 없습니다 (${e.message})"
        }
    }
}
