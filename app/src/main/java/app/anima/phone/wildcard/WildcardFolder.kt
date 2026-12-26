package app.anima.phone.wildcard

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/**
 * 사용자가 넣거나 적은 와일드카드 파일들. 이름마다 `이름.txt` 하나이고, 이름의 /는 폴더다.
 * yaml과 json은 넣을 때 이름마다의 txt로 푼다.
 */
class WildcardFolder(private val dir: File) : WildcardFiles {
    data class Item(val name: String, val lines: Int)

    /** 이름 → 파일. 이름 순 */
    private fun files(): Map<String, File> = dir.walkTopDown().filter { it.isFile && it.extension == "txt" }
        .associateBy { it.relativeTo(dir).invariantSeparatorsPath.removeSuffix(".txt") }.toSortedMap()

    fun names(): List<String> = files().keys.toList()
    fun list(): List<Item> = files().map { (name, file) -> Item(name, linesOf(file.readText()).size) }
    fun read(name: String): String = files()[name]?.readText().orEmpty()

    /** 이름이 맞는 파일이 없으면, 원본처럼 폴더를 빼고 적은 것으로 보고 한 번 더 찾는다. */
    override fun values(pattern: String): List<String> {
        val all = files()
        val p = pattern.trim('/')
        fun find(glob: String) = glob(glob).let { r -> all.filterKeys(r::matches).values.flatMap { linesOf(it.readText()) } }
        return find(p).ifEmpty { find("**/$p") } // 같은 줄이 여럿이면 그만큼 자주 뽑힌다
    }

    /** @throws IOException 쓸 수 없는 이름이거나 저장하지 못했을 때 */
    fun write(name: String, text: String) {
        val clean = cleanName(name) ?: throw IOException("쓸 수 없는 이름입니다.")
        val file = File(dir, "$clean.txt")
        file.parentFile!!.mkdirs()
        val part = File(dir, "part.tmp")
        part.writeText(text)
        if (!part.renameTo(file)) throw IOException("저장하지 못했습니다.")
    }

    fun delete(name: String) {
        val file = files()[name] ?: return
        file.delete()
        // 빈 폴더를 남기지 않는다. 비지 않은 폴더는 delete가 지우지 않는다
        generateSequence(file.parentFile) { it.parentFile }.takeWhile { it != dir }.forEach { it.delete() }
    }

    fun clear() {
        dir.deleteRecursively()
    }

    /**
     * txt, yaml, json이나 그것들이 든 zip을 넣는다. 같은 이름은 바꾼다. 넣은 이름의 수를 돌려준다.
     * @throws IOException 읽을 수 없거나 와일드카드가 없을 때
     */
    fun import(fileName: String, input: InputStream): Int = parse(fileName, input).onEach { (name, text) -> write(name, text) }.size

    /** 넣지 않고 이름마다의 글만 돌려준다. */
    fun parse(fileName: String, input: InputStream): Map<String, String> {
        val found = LinkedHashMap<String, String>()
        if (fileName.endsWith(".zip", ignoreCase = true)) {
            var total = 0L
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val path = entry.name.replace('\\', '/')
                    if (entry.isDirectory || "__MACOSX" in path || path.substringAfterLast('/').startsWith(".") || !readable(path)) continue
                    val bytes = readLimited(zip)
                    total += bytes.size
                    if (total > MAX_TOTAL || found.size > MAX_FILES) throw IOException("파일이 너무 많거나 큽니다.")
                    try {
                        found += read(path, decode(bytes))
                    } catch (_: JSONException) { // 깨진 파일 하나 때문에 나머지를 버리지 않는다
                    }
                }
            }
        } else {
            if (!readable(fileName)) throw IOException("txt, yaml, json, zip 파일만 넣을 수 있습니다.")
            try {
                found += read(fileName.substringAfterLast('/'), decode(readLimited(input)))
            } catch (_: JSONException) {
                throw IOException("json 형식이 잘못됐습니다.")
            }
        }
        val usable = found.filter { (name, text) -> cleanName(name) != null && linesOf(text).isNotEmpty() }
        if (usable.isEmpty()) throw IOException("와일드카드가 들어 있지 않습니다.")
        return usable
    }

    private fun readable(path: String) = path.substringAfterLast('.', "").lowercase() in setOf("txt", "yaml", "yml", "json")

    private fun read(path: String, text: String): Map<String, String> {
        val name = path.substringBeforeLast('.').removePrefix("wildcards/")
        val lists = when (path.substringAfterLast('.').lowercase()) {
            "txt" -> return mapOf(name to text)
            "json" -> fromJson(JSONTokener(text).nextValue(), "", name.substringAfterLast('/'))
            else -> fromYaml(text, name.substringAfterLast('/'))
        }
        return lists.mapValues { it.value.joinToString("\n") }
    }

    private fun fromJson(value: Any?, prefix: String, fileName: String): Map<String, List<String>> = when (value) {
        is JSONArray -> mapOf(prefix.ifEmpty { fileName } to (0 until value.length()).mapNotNull { jsonLine(value.opt(it)) })
        is String -> if (prefix.isEmpty()) emptyMap() else mapOf(prefix to listOf(oneLine(value)))
        is JSONObject -> value.keys().asSequence().map { fromJson(value.opt(it), if (prefix.isEmpty()) it else "$prefix/$it", fileName) }
            .fold(emptyMap()) { a, b -> a + b }
        else -> emptyMap()
    }

    /** 글이거나 {"text": 글, "weight": 가중치} */
    private fun jsonLine(item: Any?): String? = when (item) {
        is String -> oneLine(item)
        is JSONObject -> item.optString("text").ifEmpty { item.optString("content") }.takeIf { it.isNotEmpty() }
            ?.let { oneLine(if (item.has("weight")) "${item.optDouble("weight", 1.0)}::$it" else it) }
        else -> null
    }

    private fun readLimited(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return out.toByteArray()
            if (out.size() + n > MAX_FILE) throw IOException("파일 하나는 ${MAX_FILE shr 20}MB까지 넣을 수 있습니다.")
            out.write(buffer, 0, n)
        }
    }

    companion object {
        private const val MAX_FILE = 16 shl 20
        private const val MAX_TOTAL = 128L shl 20
        private const val MAX_FILES = 20_000

        private fun decode(bytes: ByteArray) = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF").replace("\r\n", "\n")
        private fun oneLine(s: String) = s.replace('\n', ' ').trim()

        /** 빈 줄과 #으로 시작하는 줄은 뺀다 */
        fun linesOf(text: String): List<String> = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toList()

        /** `__이름__`으로 부를 수 있게 고친 이름. 고칠 수 없으면 null */
        fun cleanName(name: String): String? {
            val parts = name.trim().trim('_').split('/', '\\').map { part ->
                part.replace(Regex("""[^\p{L}\p{N}_\-.!&'+ ]"""), "_").replace(Regex("__+"), "_").trim().trim('.')
            }.filter { it.isNotEmpty() }
            return parts.joinToString("/").trimEnd('_').trimStart('!', '&', '\'', '+').takeIf { it.isNotEmpty() && parts.all { p -> p.length <= 80 } && parts.size <= 8 }
        }

        private fun glob(pattern: String): Regex {
            val out = StringBuilder()
            var i = 0
            while (i < pattern.length) {
                when {
                    pattern.startsWith("**/", i) -> { out.append("(?:.*/)?"); i += 2 }
                    pattern.startsWith("**", i) -> { out.append(".*"); i++ }
                    pattern[i] == '*' -> out.append(".*") // 원본은 /도 함께 맞춘다
                    pattern[i] == '?' -> out.append('.')
                    else -> out.append(Regex.escape(pattern[i].toString()))
                }
                i++
            }
            return Regex(out.toString(), RegexOption.IGNORE_CASE)
        }

        /** 와일드카드 모음에 쓰이는 만큼의 yaml: 겹친 이름과 글 목록. 나머지는 건너뛴다 */
        fun fromYaml(text: String, fileName: String): Map<String, List<String>> {
            val out = LinkedHashMap<String, MutableList<String>>()
            val path = ArrayDeque<Pair<Int, String>>() // 들여쓴 칸 수와 이름
            var item: Pair<String?, String>? = null // 읽는 중인 항목의 가중치와 글
            for (raw in text.lineSequence()) {
                val line = raw.replace("\t", "  ").trimEnd()
                val body = line.trimStart()
                if (body.isEmpty() || body.startsWith("#") || body == "---") continue
                val indent = line.length - body.length
                val pair = ITEM.matchEntire(body)
                if (pair != null) { // "- text: 글"과 "weight: 2"
                    val (dash, key, value) = pair.destructured
                    if (dash.isEmpty() && item == null) Unit
                    else {
                        val old = item?.takeIf { dash.isEmpty() }
                        if (old == null) while (path.isNotEmpty() && path.last().first > indent) path.removeLast()
                        val list = out.getOrPut(path.joinToString("/") { it.second }.ifEmpty { fileName }) { mutableListOf() }
                        if (old != null) list.removeAt(list.lastIndex)
                        val now = Pair(if (key == "weight") scalar(value) else old?.first, if (key == "weight") old?.second.orEmpty() else scalar(value))
                        list += now.first?.toDoubleOrNull()?.let { "$it::${now.second}" } ?: now.second
                        item = now
                        continue
                    }
                }
                item = null
                if (body.startsWith("- ")) {
                    while (path.isNotEmpty() && path.last().first > indent) path.removeLast()
                    scalar(body.drop(2)).takeIf { it.isNotEmpty() }?.let { out.getOrPut(path.joinToString("/") { it.second }.ifEmpty { fileName }) { mutableListOf() } += it }
                    continue
                }
                val key = KEY.matchEntire(body) ?: continue
                while (path.isNotEmpty() && path.last().first >= indent) path.removeLast()
                path += indent to scalar(key.groupValues[1])
                val rest = key.groupValues[2].trim()
                if (rest.startsWith("[") && rest.endsWith("]")) {
                    val items = INLINE.findAll(rest.drop(1).dropLast(1)).map { scalar(it.value) }.filter { it.isNotEmpty() }
                    out.getOrPut(path.joinToString("/") { it.second }) { mutableListOf() } += items
                } else if (rest.isNotEmpty() && !rest.startsWith("#")) {
                    out.getOrPut(path.joinToString("/") { it.second }) { mutableListOf() } += scalar(rest)
                }
            }
            return out
        }

        private val KEY = Regex("""("[^"]*"|'[^']*'|[^:"'\[\-][^:]*?)\s*:(?:\s+(.*))?""")
        private val ITEM = Regex("""(- )?\s*(text|content|weight):\s+(.*)""")
        private val INLINE = Regex("""\s*"(?:[^"\\]|\\.)*"\s*|\s*'(?:[^']|'')*'\s*|[^,]+""")

        private fun scalar(value: String): String {
            val s = value.trim()
            return when {
                s.length > 1 && s.startsWith("\"") && s.lastIndexOf('"') > 0 -> s.substring(1, s.lastIndexOf('"')).replace("\\\"", "\"").replace("\\n", " ").replace("\\\\", "\\")
                s.length > 1 && s.startsWith("'") && s.lastIndexOf('\'') > 0 -> s.substring(1, s.lastIndexOf('\'')).replace("''", "'")
                else -> s.replace(Regex("""\s+#.*$"""), "")
            }
        }
    }
}

/** 프롬프트에서 쓰고 있는 `__이름` */
data class FileSlot(val start: Int, val end: Int, val query: String) {
    companion object {
        private val HEAD = Regex("""__([~@!]?)([\p{L}\p{N}_\-./*& ]*)$""")
        private val REST = Regex("""^[\p{L}\p{N}\-./*&]*(?:_[\p{L}\p{N}\-./*&]+)*__""")

        /** [caret]이 아직 닫지 않은 `__` 뒤에 있지 않으면 null */
        fun at(text: String, caret: Int): FileSlot? {
            val line = lineStart(text, caret)
            val head = text.substring(line, caret)
            if (head.startsWith("#")) return null
            // 앞에서부터 짝을 지어, 마지막 __가 여는 것인지 본다
            var open = -1
            var i = 0
            while (i < head.length - 1) {
                if (head.startsWith("__", i)) {
                    open = if (open < 0 && !escaped(head, i)) i else -1
                    i += 2
                } else {
                    if (head[i] == ',' || head[i] in "{}|") open = -1
                    i++
                }
            }
            if (open < 0) return null
            val m = HEAD.find(head.substring(open))?.takeIf { it.range.first == 0 } ?: return null
            val rest = REST.find(text.substring(caret))?.value?.length ?: 0
            return FileSlot(line + open + 2 + m.groupValues[1].length, caret + rest, m.groupValues[2])
        }

        fun put(text: String, slot: FileSlot, name: String): Pair<String, Int> {
            val head = text.substring(0, slot.start) + name + "__"
            return head + text.substring(slot.end) to head.length
        }
    }
}
