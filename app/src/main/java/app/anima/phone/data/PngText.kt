package app.anima.phone.data

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.InflaterInputStream

/** png에 다른 프로그램(AUTOMATIC1111, Forge, Civitai 등)도 읽는 "parameters" 글을 넣고 꺼낸다. 화소는 건드리지 않는다. */
object PngText {
    private const val KEY = "parameters"
    private const val MAX_TEXT = 4 shl 20
    private val SIGNATURE = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10)

    /** [input]을 [text]와 함께 [output]에 베낀다. IHDR 바로 뒤에 넣는다. */
    fun copy(input: InputStream, output: OutputStream, text: String) {
        val from = DataInputStream(input)
        val to = DataOutputStream(output)
        val head = ByteArray(SIGNATURE.size + 4 + 4 + 13 + 4) // 서명 + IHDR
        try {
            from.readFully(head)
        } catch (e: EOFException) {
            throw IOException("png가 아님", e)
        }
        if (!head.copyOf(SIGNATURE.size).contentEquals(SIGNATURE)) throw IOException("png가 아님")
        to.write(head)
        // iTXt: 이름, 0, 압축 여부, 압축 방식, 언어, 0, 옮긴 이름, 0, UTF-8 글. 영문뿐이면 더 널리 읽히는 tEXt로 쓴다
        val ascii = text.all { it.code in 9..126 }
        val body = KEY.toByteArray() + ByteArray(if (ascii) 1 else 5) + text.toByteArray()
        val type = (if (ascii) "tEXt" else "iTXt").toByteArray()
        to.writeInt(body.size)
        to.write(type)
        to.write(body)
        to.writeInt(CRC32().apply { update(type); update(body) }.value.toInt())
        to.flush()
        from.copyTo(output)
    }

    /** 들어 있는 "parameters" 글. 없거나 png가 아니면 null */
    fun read(input: InputStream): String? = try {
        val from = DataInputStream(input)
        val signature = ByteArray(SIGNATURE.size).also(from::readFully)
        if (signature.contentEquals(SIGNATURE)) find(from) else null
    } catch (_: IOException) {
        null
    }

    private fun find(from: DataInputStream): String? {
        while (true) {
            val size = from.readInt()
            val type = String(ByteArray(4).also(from::readFully), Charsets.ISO_8859_1)
            if (size < 0 || type == "IEND") return null
            if (type !in setOf("tEXt", "iTXt", "zTXt") || size > MAX_TEXT) {
                skip(from, size + 4L)
                continue
            }
            val body = ByteArray(size).also(from::readFully)
            from.readInt()
            val end = body.indexOf(0)
            if (end < 0 || String(body, 0, end, Charsets.ISO_8859_1) != KEY) continue
            return when (type) {
                "tEXt" -> latinOrUtf8(body.copyOfRange(end + 1, size))
                "zTXt" -> latinOrUtf8(inflate(body.copyOfRange(end + 2, size)))
                else -> {
                    if (size < end + 5) return null
                    val language = (end + 3 until size).firstOrNull { body[it] == 0.toByte() } ?: return null
                    val translated = (language + 1 until size).firstOrNull { body[it] == 0.toByte() } ?: return null
                    val text = body.copyOfRange(translated + 1, size)
                    String(if (body[end + 1] == 1.toByte()) inflate(text) else text)
                }
            }
        }
    }

    /** 규격은 Latin-1이지만 UTF-8로 쓰는 프로그램도 많다 */
    private fun latinOrUtf8(bytes: ByteArray) = String(bytes).takeIf { '\uFFFD' !in it } ?: String(bytes, Charsets.ISO_8859_1)

    private fun inflate(bytes: ByteArray): ByteArray = InflaterInputStream(bytes.inputStream()).use { from ->
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (out.size() < MAX_TEXT) {
            val n = from.read(buffer)
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        out.toByteArray()
    }

    private fun skip(from: DataInputStream, count: Long) {
        var left = count
        while (left > 0) {
            val n = from.skip(left)
            if (n > 0) left -= n else { from.readByte(); left-- }
        }
    }
}

/** 그림에서 읽은 설정. 없는 것은 null */
data class ReadSettings(val prompt: String, val negativePrompt: String, val seed: Long?, val width: Int?, val height: Int?)

/** AUTOMATIC1111의 형식: 프롬프트, "Negative prompt: …", 마지막 줄에 "Steps: …, Seed: …, Size: …" */
fun parametersOf(entry: HistoryEntry): String = buildString {
    val info = entry.info
    append(info.prompt)
    if (info.negativePrompt.isNotEmpty()) append("\nNegative prompt: ").append(info.negativePrompt)
    append("\nSeed: ${info.seed}, Size: ${entry.width}x${entry.height}, Model: Anima")
    if (info.modelId.isNotEmpty()) append(' ').append(info.modelId)
    info.loras.forEachIndexed { i, l -> append(", Lora ${i + 1}: ${l.name.replace(',', ' ')} (${l.strength})") }
    append(", Version: Anima Mobile")
}

fun readParameters(text: String): ReadSettings {
    val lines = text.replace("\r\n", "\n").trim().split("\n")
    val last = lines.last().takeIf { line -> FACT.findAll(line).count() >= 2 }
    val facts = last?.let { line -> FACT.findAll(line).associate { it.groupValues[1].trim().lowercase() to it.groupValues[2].trim().trim('"') } }.orEmpty()
    val body = (if (last != null) lines.dropLast(1) else lines).joinToString("\n")
    val at = if (body.startsWith(NEGATIVE)) 0 else body.indexOf("\n$NEGATIVE")
    val size = facts["size"]?.split('x')?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 2 }
    return ReadSettings(
        (if (at < 0) body else body.substring(0, at)).trim(),
        if (at < 0) "" else body.substring(body.indexOf(NEGATIVE, at) + NEGATIVE.length).trim(),
        facts["seed"]?.toLongOrNull(), size?.get(0), size?.get(1),
    )
}

private const val NEGATIVE = "Negative prompt:"
private val FACT = Regex("""\s*(\w[\w \-/]*):\s*("(?:\\.|[^\\"])+"|[^,]*)(?:,|$)""")
