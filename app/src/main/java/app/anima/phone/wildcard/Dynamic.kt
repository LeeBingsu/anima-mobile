package app.anima.phone.wildcard

// 다이나믹 프롬프트(https://github.com/adieyal/dynamicprompts)의 문법. 와카아카 문법(Syntax.kt)과 겹치는 {a|b}, {3*a|b}, ${이름}, \도 함께 읽는다.
// 이 문법을 하나라도 쓴 글만 여기서 펼친다. 안 쓴 글은 와카아카와 글자까지 같은 결과가 나와야 해서 [Expander]가 펼친다.

/** 내 와일드카드 파일. `__이름__`의 이름(별표를 쓸 수 있다)에 맞는 줄들을 돌려준다. 없으면 빈 목록 */
fun interface WildcardFiles {
    fun values(pattern: String): List<String>

    companion object {
        val NONE = WildcardFiles { emptyList() }
    }
}

/** ~ = 무작위, @ = 차례대로, ! = 모든 조합을 차례대로 */
enum class Sampler(val mark: Char) { RANDOM('~'), CYCLE('@'), COMBINE('!') }

sealed interface Part
class Text(val text: String) : Part
class Option(val weight: Double, val parts: List<Part>)
class Pick(val sampler: Sampler, val min: Int, val max: Int, val separator: String, val options: List<Option>) : Part
class FilePick(val sampler: Sampler, val name: List<Part>, val variables: List<Pair<String, List<Part>>>) : Part
class Assign(val name: String, val now: Boolean, val ifUnset: Boolean, val value: List<Part>) : Part
class Use(val name: String, val default: List<Part>?) : Part

/** [wrapper]의 …나 ... 자리에 [inner]를 넣는다 */
class Wrap(val wrapper: List<Part>, val inner: List<Part>) : Part

/** 와카아카 와일드카드 */
class Wakaaka(val ref: Ref) : Part

class Dynamic private constructor(val parts: List<Part>, val refs: List<Ref>, val used: Boolean, val ordered: Boolean) {
    /**
     * [turn] = 지금까지 만든 장수. @와 !가 몇 번째 것을 고를지 정한다. [wakaaka]는 `${이름}`을 펼친다.
     * 다듬기 전의 글을 돌려준다.
     */
    fun expand(seed: Long, turn: Long, files: WildcardFiles, check: () -> Unit = {}, wakaaka: (Ref, Long) -> String): String =
        Run(SplitMix64(derive(seed.toULong(), "dynamic")), turn, files, check, wakaaka).run { sequence(parts, Scope(emptyMap(), emptySet(), 0)) }

    private class Scope(val variables: Map<String, List<Part>>, val using: Set<String>, val depth: Int)

    private class Run(
        private val rng: SplitMix64, private val turn: Long, private val files: WildcardFiles, private val check: () -> Unit,
        private val wakaaka: (Ref, Long) -> String,
    ) {
        private var budget = MAX_STEPS
        private var combination = turn
        private val lines = HashMap<String, List<Option>>()

        fun sequence(parts: List<Part>, outer: Scope): String {
            check()
            if (--budget < 0) throw ExpandError("E_BUDGET")
            if (outer.depth > MAX_DEPTH) throw ExpandError("E_DEPTH")
            var scope = Scope(outer.variables, outer.using, outer.depth + 1)
            return buildString {
                for (part in parts) when (part) {
                    is Text -> append(part.text)
                    is Pick -> append(pick(part, scope))
                    is FilePick -> append(choose(part.sampler, options(part, scope), 1, 1, ",", with(part, scope)))
                    is Assign -> if (!part.ifUnset || part.name !in scope.variables) {
                        val value = if (part.now) listOf(Text(sequence(part.value, scope))) else part.value
                        scope = Scope(scope.variables + (part.name to value), scope.using, scope.depth)
                    }
                    is Use -> {
                        if (part.name in scope.using) throw ExpandError("E_VARIABLE_LOOP", part.name)
                        val value = scope.variables[part.name] ?: part.default ?: throw ExpandError("E_VARIABLE", part.name)
                        append(sequence(value, Scope(scope.variables, scope.using + part.name, scope.depth)))
                    }
                    is Wrap -> {
                        val wrapper = sequence(part.wrapper, scope)
                        val mark = WRAP_MARK.find(wrapper)
                        append(wrapper.substring(0, mark?.range?.first ?: wrapper.length)).append(sequence(part.inner, scope))
                        if (mark != null) append(wrapper.substring(mark.range.last + 1))
                    }
                    is Wakaaka -> append(wakaaka(part.ref, rng.next().toLong()))
                }
            }
        }

        private fun with(part: FilePick, scope: Scope) = Scope(scope.variables + part.variables, scope.using, scope.depth)

        private fun options(part: FilePick, scope: Scope): List<Option> {
            val name = sequence(part.name, scope).trim()
            return lines.getOrPut(name) { files.values(name).map(::line).filter { it.weight > 0 }.ifEmpty { throw ExpandError("E_NO_FILE", name) } }
        }

        private fun pick(part: Pick, scope: Scope): String {
            // {2$$__색__}은 파일에서 서로 다른 것을 두 개 고른다
            val only = part.options.singleOrNull()?.parts?.filterNot { it is Text && it.text.isBlank() }?.singleOrNull() as? FilePick
            if (only != null) return choose(if (part.sampler != Sampler.RANDOM) part.sampler else only.sampler, options(only, scope), part.min, part.max, part.separator, with(only, scope))
            return choose(part.sampler, part.options.filter { it.weight > 0 }, part.min, part.max, part.separator, scope)
        }

        private fun choose(sampler: Sampler, options: List<Option>, least: Int, most: Int, separator: String, scope: Scope): String {
            val max = minOf(most, options.size)
            val min = minOf(least, max)
            val picked = if (sampler == Sampler.RANDOM) random(options, min + rng.bounded((max - min + 1).toULong()).toInt()) else {
                val total = (min..max).fold(0L) { sum, k -> plus(sum, combinations(options.size, k)) }
                val at = if (sampler == Sampler.CYCLE) turn % total else (combination % total).also { combination /= total }
                nth(options, min, at)
            }
            return picked.map { sequence(it.parts, scope).trim(::blank) }.filter { picked.size == 1 || it.isNotBlank() }.joinToString(separator)
        }

        private fun random(options: List<Option>, count: Int): List<Option> {
            val rest = options.toMutableList()
            return List(count) {
                check()
                var r = (rng.next() shr 11).toDouble() / (1L shl 53).toDouble() * rest.sumOf { it.weight }
                val at = rest.indexOfFirst { o -> (r < o.weight).also { if (!it) r -= o.weight } }
                rest.removeAt(if (at < 0) rest.lastIndex else at) // 반올림 때문에 끝을 넘을 수 있다
            }
        }

        /** [min]개짜리 조합부터 세어 [index]번째 조합 */
        private fun nth(options: List<Option>, min: Int, index: Long): List<Option> {
            var left = index
            var count = min
            while (left >= combinations(options.size, count)) left -= combinations(options.size, count++)
            val out = mutableListOf<Option>()
            for (i in options.indices) {
                if (out.size == count) break
                val here = combinations(options.size - i - 1, count - out.size - 1)
                if (left < here) out += options[i] else left -= here
            }
            return out
        }
    }

    /** [used]는 다이나믹 프롬프트에만 있는 문법을 만났는지 */
    private class Reader(private val text: String, var used: Boolean = false) {
        var i = 0
        var ordered = false
        val refs = mutableListOf<Ref>()
        val uses = mutableListOf<Pair<Use, Ref>>()
        val assigned = mutableSetOf<String>()
        private var depth = 0

        /** 와일드카드의 이름을 읽는 중. 정하지 않은 변수는 그 이름이 값이다 */
        var named = false

        /** [stops] 가운데 하나를 만날 때까지 읽는다. 그 글자는 읽지 않고 남긴다 */
        fun parts(stops: String): List<Part> {
            if (depth++ >= MAX_NESTING) throw ExpandError("E_NESTING", at = i)
            val out = mutableListOf<Part>()
            val letters = StringBuilder()
            fun add(part: Part) {
                if (letters.isNotEmpty()) out += Text(letters.toString())
                letters.clear()
                out += part
            }
            while (i < text.length && text[i] !in stops) {
                val c = text[i]
                val next = text.getOrNull(i + 1)
                val close = if (c == '_' && next == '_') fileEnd(i) else -1
                when {
                    c == '\\' && text.startsWith("__", i + 1) -> {
                        used = true
                        letters.append("__")
                        i += 3
                    }
                    c == '\\' && next != null && next in "~!@%#" -> {
                        used = used || '|' in stops && out.isEmpty() && letters.isBlank() || next == '%' && text.getOrNull(i + 2) == '{'
                        if (!used) letters.append(c)
                        letters.append(next)
                        i += 2
                    }
                    c == '\\' && next != null && (next in "{}$\\" || next == '|' && '|' in stops) -> {
                        letters.append(next)
                        i += 2
                    }
                    c == '$' && next == '{' -> add(variable())
                    c == '{' -> add(pick())
                    c == '%' && next == '{' -> add(wrap())
                    close > 0 -> add(file(close))
                    c == '}' -> throw ExpandError("E_UNMATCHED_CLOSE", at = i)
                    else -> {
                        letters.append(c)
                        i++
                    }
                }
            }
            if (letters.isNotEmpty()) out += Text(letters.toString())
            depth--
            return out
        }

        private fun sampler(mark: String?): Sampler {
            val found = Sampler.entries.find { it.mark == mark?.singleOrNull() } ?: return Sampler.RANDOM
            used = true
            if (found != Sampler.RANDOM) ordered = true
            return found
        }

        /** [from]의 `__`가 와일드카드를 열면 닫는 `__`의 자리, 아니면 -1. 이름 안에 ${변수}와 {a|b}를 쓸 수 있다 */
        private fun fileEnd(from: Int): Int {
            var k = from + 2
            if (text.getOrNull(k) in "~@!".toList()) k++
            val start = k
            while (k < text.length) {
                val c = text[k]
                when {
                    text.startsWith("__", k) -> return if (k > start && !text[k - 1].isWhitespace()) k else -1
                    c == '{' || c == '$' && text.getOrNull(k + 1) == '{' -> {
                        k = matching(if (c == '{') k else k + 1, '{', '}')
                        if (k < 0) return -1
                    }
                    c == '(' -> {
                        k = matching(k, '(', ')')
                        return if (k > 0 && text.startsWith("__", k + 1)) k + 1 else -1
                    }
                    k == start && !(c.isLetterOrDigit() || c in "_*./[?-") || !(c.isLetterOrDigit() || c in "_-./*[]?!&'+ ") -> return -1
                }
                k++
            }
            return -1
        }

        /** [from]의 [open]과 짝이 되는 [close]의 자리. 없으면 -1 */
        private fun matching(from: Int, open: Char, close: Char): Int {
            var level = 0
            var k = from
            while (k < text.length) {
                when (text[k]) {
                    '\\' -> k++
                    '\n' -> if (open == '(') return -1
                    open -> level++
                    close -> if (--level == 0) return k
                }
                k++
            }
            return -1
        }

        private fun file(end: Int): FilePick {
            used = true
            i += 2
            val sampler = sampler(text[i].toString().takeIf { it in "~@!" }?.also { i++ })
            val body = text.substring(i, end)
            i = end + 2
            val paren = topLevel(body, '(')
            val variables = if (paren < 0) emptyList() else split(body.substring(paren + 1, body.lastIndexOf(')'))).filter { '=' in it }.map { pair ->
                val name = pair.substringBefore('=').trim()
                assigned += name
                name to inner(pair.substringAfter('=').replace(ESCAPED_ARGUMENT, "$1").trim())
            }
            val path = inner(if (paren < 0) body else body.substring(0, paren), named = true)
            return FilePick(sampler, path, variables)
        }

        /** 다른 괄호 안에 들지 않은 첫 [c]의 자리 */
        private fun topLevel(s: String, c: Char, from: Int = 0): Int {
            var level = 0
            var k = from
            while (k < s.length) {
                when {
                    s[k] == '\\' -> k++
                    level == 0 && s[k] == c -> return k
                    s[k] in "({" -> level++
                    s[k] in ")}" -> level--
                }
                k++
            }
            return -1
        }

        private fun split(s: String): List<String> = buildList {
            var from = 0
            while (true) {
                val comma = topLevel(s, ',', from)
                add(s.substring(from, if (comma < 0) s.length else comma))
                if (comma < 0) break
                from = comma + 1
            }
        }

        private fun wrap(): Wrap {
            val start = i
            used = true
            i += 2
            val close = matching(start + 1, '{', '}')
            var level = 0
            var middle = -1
            for (k in i until maxOf(i, close)) {
                if (text[k] == '{') level++ else if (text[k] == '}') level--
                if (level == 0 && text.startsWith("$$", k)) { middle = k; break }
            }
            if (middle < 0) throw ExpandError("E_WRAP", at = start)
            val wrapper = inner(text.substring(i, middle).trim())
            i = middle + 2
            val value = parts("}")
            i++
            return Wrap(wrapper, value)
        }

        /** 괄호 안의 값처럼 따로 떼어 낸 글 */
        private fun inner(value: String, named: Boolean = false): List<Part> = Reader(value, used = true).let { r ->
            r.named = named
            r.parts("").also {
                ordered = ordered || r.ordered
                assigned += r.assigned
                uses += r.uses
                refs += r.refs
            }
        }

        private fun pick(): Pick {
            val start = i++
            var sampler = Sampler.RANDOM
            MARK.matchAt(text, i)?.let { m ->
                // Anima는 작가 앞에 @를 붙인다. {@a|@b}와 {@a|}는 작가를 고르는 것이고, 차례대로 고르려면 {@@a|@b}로 적는다
                if (m.groupValues[1] != "@" || !artists(m.range.last + 1)) {
                    sampler = sampler(m.groupValues[1])
                    i = m.range.last + 1
                }
            }
            var least = 1
            var most: Int? = 1
            var separator = ","
            BOUND.matchAt(text, i)?.takeIf { it.groupValues[1].isNotEmpty() || it.groupValues[3].isNotEmpty() }?.let { m ->
                used = true
                val (from, dash, to) = m.destructured
                least = if (from.isEmpty()) 1 else number(from)
                most = if (dash.isEmpty()) least else if (to.isEmpty()) null else number(to)
                i = m.range.last + 1
                SEPARATOR.matchAt(text, i)?.let {
                    separator = it.groupValues[1]
                    i = it.range.last + 1
                }
            }
            val options = mutableListOf<Option>()
            while (true) {
                val weight = weight()
                options += Option(weight, parts("|}"))
                if (i >= text.length) throw ExpandError("E_UNCLOSED_CHOICE", at = start)
                if (text[i++] == '}') break
            }
            if (options.all { it.weight == 0.0 }) throw ExpandError("E_CHOICE_WEIGHT", at = start)
            val max = most ?: options.size
            return Pick(sampler, minOf(least, max), maxOf(least, max), separator, options)
        }

        private fun weight(): Double {
            WEIGHT.matchAt(text, i)?.let {
                used = true
                i = it.range.last + 1
                return it.groupValues[1].toDouble()
            }
            val star = STAR.matchAt(text, i) ?: return 1.0
            val value = star.groupValues[1].toLongOrNull()?.takeIf { it <= MAX_WEIGHT } ?: throw ExpandError("E_CHOICE_WEIGHT", at = i)
            i = star.range.last + 1
            return value.toDouble()
        }

        private fun number(digits: String) = digits.toIntOrNull() ?: throw ExpandError("E_BOUND", at = i)

        /** 이 선택지의 다른 보기도 @로 시작하거나 비었는지 */
        private fun artists(from: Int): Boolean {
            if (text.getOrNull(from) == '@' || BOUND.matchesAt(text, from)) return false
            var level = 0
            var others = 0
            var k = from
            while (k < text.length) {
                when (text[k]) {
                    '\\' -> k++
                    '{' -> level++
                    '}' -> if (level-- == 0) return others == 0
                    '|' -> if (level == 0) {
                        others++
                        val rest = text.substring(k + 1).trimStart()
                        if (rest.startsWith("@") || rest.startsWith("}")) return true
                    }
                }
                k++
            }
            return false
        }

        private fun variable(): Part {
            val start = i
            val m = VARIABLE.matchAt(text, i)
            val simple = REF.matchAt(text, i)
            if (m == null || simple != null && (simple.groupValues[1].startsWith("w:") && ID12.matches(simple.groupValues[1].drop(2)) || simple.groupValues[1].startsWith("h:"))) {
                val close = text.indexOf('}', i + 2)
                if (close < 0) throw ExpandError("E_UNCLOSED_REF", at = i)
                val ref = readRef(text.substring(i + 2, close), true, refs.size, start, close + 1)
                i = close + 1
                return when {
                    ref.name == null -> Wakaaka(ref).also { refs += ref }
                    named -> Use(ref.name, listOf(Text(ref.name)))
                    else -> use(ref)
                }
            }
            val (name, sign) = m.destructured
            i = m.range.last + 1
            used = true
            val value = parts("}")
            if (i >= text.length) throw ExpandError("E_UNCLOSED_REF", at = start)
            i++
            if (sign == ":") return Use(name, value)
            assigned += name
            return Assign(name, sign.endsWith("!"), sign.startsWith("?"), value)
        }

        /** 이 글에서 정한 변수인지, 와카아카의 이름인지는 다 읽은 뒤에 안다 */
        private fun use(ref: Ref) = Use(ref.name!!, null).also { uses += it to ref }
    }

    companion object {
        private const val MAX_NESTING = 64
        private const val MAX_DEPTH = 200
        private const val MAX_STEPS = 20_000

        private const val NUMBER = """\d+(?:\.\d*)?|\.\d+"""
        private val ESCAPED_ARGUMENT = Regex("""\\([,=()])""")
        private val WRAP_MARK = Regex("""[…᠁⋮⋯⋰⋱︙]+|\.{3,}""")
        private val MARK = Regex("""\s*([~@!])""")
        private val BOUND = Regex("""\s*(\d*)(-?)(\d*)\$\$""")
        private val SEPARATOR = Regex("""([^\n$\{}]+)\$\$""")
        private val WEIGHT = Regex("""\s*($NUMBER)::""")
        private val STAR = Regex("""([0-9.]+)\*""")
        private val VARIABLE = Regex("""\$\{\s*([\p{L}_-][\p{L}\p{N}_-]*)\s*(\?=!|\?=|=!|=|:)\s*""")
        private val REF = Regex("""\$\{([^{}]*)\}""")

        fun read(text: String): Dynamic {
            val source = if (text.startsWith("\\#")) " #" + text.drop(2) else text // 자리 번호가 밀리지 않게 한 칸을 둔다
            var r = Reader(source)
            var parts = r.parts("")
            if (r.used && '\\' in source) { // \@처럼 이 문법에서만 푸는 글자가 문법보다 앞에 있었을 수 있다
                r = Reader(source, used = true)
                parts = r.parts("")
            }
            // 정한 적 없는 이름은 와카아카의 것이다
            val names = r.uses.filter { (use, _) -> use.name !in r.assigned }.associate { (use, ref) -> use to ref }
            val out = if (names.isEmpty()) parts else replace(parts, names)
            return Dynamic(out, (r.refs + names.values).sortedBy { it.start }, r.used, r.ordered)
        }

        private fun replace(parts: List<Part>, names: Map<Use, Ref>): List<Part> = parts.map { part ->
            when (part) {
                is Use -> names[part]?.let(::Wakaaka) ?: Use(part.name, part.default?.let { replace(it, names) })
                is Assign -> Assign(part.name, part.now, part.ifUnset, replace(part.value, names))
                is Pick -> Pick(part.sampler, part.min, part.max, part.separator, part.options.map { Option(it.weight, replace(it.parts, names)) })
                is FilePick -> FilePick(part.sampler, replace(part.name, names), part.variables.map { it.first to replace(it.second, names) })
                is Wrap -> Wrap(replace(part.wrapper, names), replace(part.inner, names))
                is Text, is Wakaaka -> part
            }
        }

        /** 파일의 한 줄. 앞에 "0.5::"처럼 가중치를 적을 수 있다. 밖에서 정한 변수를 쓸 수 있다 */
        private fun line(text: String): Option {
            val weight = WEIGHT.matchAt(text, 0)
            return try {
                Option(weight?.groupValues?.get(1)?.toDouble() ?: 1.0, Reader(text.substring(weight?.range?.last?.plus(1) ?: 0)).parts(""))
            } catch (_: ExpandError) {
                Option(1.0, listOf(Text(text))) // 문법이 아닌 중괄호가 든 줄은 글자 그대로
            }
        }

        private fun plus(a: Long, b: Long) = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

        /** 넘치면 Long.MAX_VALUE */
        private fun combinations(n: Int, k: Int): Long {
            if (k < 0 || k > n) return 0
            var out = 1L
            for (j in 1..minOf(k, n - k)) {
                if (out > Long.MAX_VALUE / n) return Long.MAX_VALUE
                out = out * (n - j + 1) / j
            }
            return out
        }
    }
}

private val BLOCK_COMMENT = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
private val LINE_COMMENT = Regex("""(?<=^|[\s,])//(?!/)[^\n]*""", RegexOption.MULTILINE)
private val ESCAPED_COMMENT = Regex("""\\(//|/\*)""")
private val HASH_COMMENT = Regex("""#(?=\s|$)[^\n]*|^[ \t]*#[^\n]*""", RegexOption.MULTILINE)
private val ESCAPED_HASH = Regex("""\\#""")

/** `// 메모`와 여러 줄에 걸친 메모를 지운다. 앞에 \를 붙이면 글자다. 이모티콘 >///<는 건드리지 않는다 */
fun stripSlashComments(text: String): String =
    if ("//" !in text && "/*" !in text) text else strip(text, ESCAPED_COMMENT, { it.drop(1) }, BLOCK_COMMENT, LINE_COMMENT)

/** 줄 중간의 ` # 메모`를 지운다. 다이나믹 프롬프트에만 있는 규칙이라 그 문법을 쓴 글에만 쓴다 */
fun stripHashComments(text: String): String = if ('#' !in text) text else strip(text, ESCAPED_HASH, { "#" }, HASH_COMMENT)

private fun strip(text: String, escaped: Regex, plain: (String) -> String, vararg comments: Regex): String {
    val kept = mutableListOf<String>()
    var out = escaped.replace(text) { kept += plain(it.value); "\u0000${kept.lastIndex}\u0000" }
    for (c in comments) out = c.replace(out, "")
    return HIDDEN.replace(out) { kept[it.groupValues[1].toInt()] }
}

private val HIDDEN = Regex("\u0000(\\d+)\u0000")
private val FILE_NAME = Regex("""__[~@!]?[\p{L}\p{N}_*./\[?-][^,\n]*?__""")

/** [escape]한 글에서 다이나믹 프롬프트의 문법과 주석도 글자 그대로 나오게 한다 */
fun escapeDynamic(text: String): String {
    val out = text.replace("/*", "\\/*").replace(Regex("""(?<=^|[\s,])//(?!/)|(?<=\\)//""", RegexOption.MULTILINE)) { "\\//" }
    if (!FILE_NAME.containsMatchIn(text) && "\\__" !in out) return out
    return out.split("\n").joinToString("\n") { line ->
        val start = if (line.startsWith("\\#")) 2 else if (line.startsWith("\\\\#")) 3 else 0 // [escape]가 줄 맨 앞에 붙인 것
        (if (start > 0) "\\" else "") + line.take(start) + line.drop(start).replace(Regex("""\\?[#~!@%]""")) { m -> if (m.value.length > 1) "\\\\\\" + m.value.last() else "\\" + m.value }
    }
        .replace("\\__", "\\\\__").replace("__", "\\__")
}
