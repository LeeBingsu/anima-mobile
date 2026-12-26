package app.anima.phone.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import app.anima.phone.backend.LoraInfo
import java.io.File
import java.io.IOException
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

/** 앱 안에 둔 LoRA 하나. 이름을 바꾸거나 파일을 교체해도 [file]은 그대로라, 고른 목록과 프리셋이 이어진다. */
data class StoredLora(val file: Uri, val name: String, val rank: Int, val bytes: Long, val hash: String, val addedAt: Long)

/** 쓸 수 없는 파일이라 넣지 않았다. [message]는 화면에 그대로 보인다. */
class BadLora(message: String) : Exception(message)

/**
 * 고른 LoRA를 앱 안으로 복사해 둔다. 원래 파일을 지우거나 옮겨도 쓸 수 있다.
 * 하나마다 `id.safetensors`와 이름·랭크를 적은 `id.json`이 있다. json은 마지막에 쓰므로, 짝이 없는 파일은 복사하다 만 것이다.
 */
class LoraStore(private val context: Context, private val dir: File, private val inspect: suspend (Uri) -> LoraInfo) {
    private val lock = Mutex()
    private val _items = MutableStateFlow<List<StoredLora>?>(null)

    /** 넣은 순서대로. 아직 안 읽었으면 null */
    val items: StateFlow<List<StoredLora>?> = _items.asStateFlow()

    fun owns(file: Uri) = file.scheme == "file" && file.path?.let { File(it).parentFile } == dir

    suspend fun load() = locked { if (_items.value == null) _items.value = scan() }

    /**
     * [source]를 복사해 넣는다. 내용이 같은 것이 이미 있으면 그것을 돌려준다.
     * @throws BadLora 쓸 수 없는 파일
     * @throws IOException 읽거나 저장하지 못했을 때
     */
    suspend fun add(source: Uri): StoredLora = locked {
        val all = ready()
        copy(source) { part, hash, info ->
            all.find { it.hash == hash } ?: run {
                val id = UUID.randomUUID().toString()
                val item = put(part, id, freeName(info.name, all), hash, info.rank, System.currentTimeMillis())
                _items.value = all + item
                item
            }
        }
    }

    /** [old]의 파일만 바꾼다. 이름은 그대로 둔다. 실패하면 전의 파일이 남는다. */
    suspend fun replace(old: StoredLora, source: Uri): StoredLora = locked {
        val all = ready()
        val now = all.find { it.file == old.file } ?: throw IOException("없는 LoRA")
        copy(source) { part, hash, info ->
            all.find { it.hash == hash && it.file != now.file }?.let { throw BadLora("같은 파일이 ‘${it.name}’(으)로 이미 있습니다.") }
            val item = put(part, idOf(now), now.name, hash, info.rank, now.addedAt)
            _items.value = all.map { if (it.file == now.file) item else it }
            item
        }
    }

    /** 같은 이름이 있으면 false */
    suspend fun rename(item: StoredLora, name: String): Boolean = locked {
        val all = ready()
        if (all.any { it.file != item.file && it.name.equals(name, ignoreCase = true) }) return@locked false
        val next = (all.find { it.file == item.file } ?: throw IOException("없는 LoRA")).copy(name = name)
        note(next)
        _items.value = all.map { if (it.file == item.file) next else it }
        true
    }

    suspend fun delete(item: StoredLora) = locked {
        val all = ready()
        File(dir, "${idOf(item)}.json").delete() // 이것부터 지워야 중간에 꺼져도 반쪽이 목록에 남지 않는다
        File(item.file.path!!).delete()
        _items.value = all.filterNot { it.file == item.file }
    }

    /** [d]의 LoRA를 지금 가진 것에 맞춘다. 지운 것은 빼고, 이름과 랭크는 새것으로 한다. 앱 밖의 파일은 그대로 둔다. */
    fun sync(d: Draft): Draft {
        val all = _items.value ?: return d
        return d.copy(loras = d.loras.mapNotNull { l ->
            if (!owns(l.file)) l else all.find { it.file == l.file }?.let { l.copy(name = it.name, rank = it.rank, supported = true, reason = null) }
        })
    }

    private suspend fun <T> locked(run: suspend () -> T): T = withContext(Dispatchers.IO) { lock.withLock { run() } }

    private fun ready() = _items.value ?: scan().also { _items.value = it }

    private suspend fun <T> copy(source: Uri, use: (part: File, hash: String, info: LoraInfo) -> T): T {
        dir.mkdirs()
        val part = File(dir, "part.tmp")
        try {
            val name = displayName(source)
            val digest = MessageDigest.getInstance("SHA-256")
            try {
                val input = context.contentResolver.openInputStream(source) ?: throw IOException("열 수 없음: $source")
                DigestInputStream(input, digest).use { from ->
                    part.outputStream().use { to ->
                        val buffer = ByteArray(1 shl 18)
                        withContext(Dispatchers.IO) {
                            while (true) {
                                ensureActive()
                                val n = from.read(buffer)
                                if (n < 0) break
                                to.write(buffer, 0, n)
                            }
                        }
                    }
                }
            } catch (e: RuntimeException) { // 제공 앱이 SecurityException 등을 내기도 한다. 취소는 그대로 넘긴다
                throw if (e is kotlin.coroutines.cancellation.CancellationException) e else IOException(e)
            }
            val info = inspect(Uri.fromFile(part))
            if (!info.supported) throw BadLora(info.reason ?: "이 모델에서 쓸 수 없는 LoRA입니다.")
            return use(part, digest.digest().joinToString("") { "%02x".format(it) }, info.copy(name = name))
        } finally {
            part.delete()
        }
    }

    private fun put(part: File, id: String, name: String, hash: String, rank: Int, addedAt: Long): StoredLora {
        val file = File(dir, "$id.safetensors")
        val item = StoredLora(Uri.fromFile(file), name, rank, part.length(), hash, addedAt)
        if (!part.renameTo(file)) throw IOException("저장하지 못함")
        note(item)
        return item
    }

    private fun note(item: StoredLora) {
        val part = File(dir, "note.tmp")
        part.writeText(
            JSONObject().put("name", item.name).put("rank", item.rank).put("hash", item.hash).put("addedAt", item.addedAt).toString(),
        )
        if (!part.renameTo(File(dir, "${idOf(item)}.json"))) throw IOException("저장하지 못함")
    }

    private fun scan(): List<StoredLora> {
        val files = dir.listFiles().orEmpty()
        val items = files.filter { it.extension == "safetensors" }.mapNotNull { file ->
            val note = File(dir, "${file.nameWithoutExtension}.json")
            if (!note.exists()) {
                file.delete()
                return@mapNotNull null
            }
            try {
                val o = JSONObject(note.readText())
                StoredLora(Uri.fromFile(file), o.getString("name"), o.getInt("rank"), file.length(), o.getString("hash"), o.getLong("addedAt"))
            } catch (e: JSONException) {
                Log.w("AnimaLora", "읽지 못한 LoRA 정보: $note", e)
                null
            }
        }
        files.filter { it.extension == "tmp" }.forEach { it.delete() }
        return items.sortedBy { it.addedAt }
    }

    private fun idOf(item: StoredLora) = File(item.file.path!!).nameWithoutExtension

    private fun freeName(name: String, all: List<StoredLora>): String =
        (sequenceOf(name) + generateSequence(2) { it + 1 }.map { "$name ($it)" }).first { n -> all.none { it.name.equals(n, ignoreCase = true) } }

    private fun displayName(file: Uri): String {
        val fromProvider = if (file.scheme != "content") null else try {
            context.contentResolver.query(file, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (_: RuntimeException) {
            null
        }
        return (fromProvider ?: file.lastPathSegment ?: "LoRA").substringAfterLast('/').removeSuffix(".safetensors").ifBlank { "LoRA" }
    }
}
