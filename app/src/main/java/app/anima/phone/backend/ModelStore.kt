package app.anima.phone.backend

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/**
 * 앱 안의 모델 폴더. 있어야 할 파일의 크기와 SHA-256은 assets/models.tsv에 있다(모델을 올릴 때 만든다).
 *
 * 크기만 보면 뒤바뀐 파일을 못 거른다(묶음 0과 1은 크기가 같다). 그렇다고 그릴 때마다 3.9GB를 읽을 수는 없어서,
 * 넣을 때 한 번 확인한 값을 verified.tsv에 적어 두고 그것과 비교한다.
 */
internal class ModelStore(val dir: File, private val manifest: List<Entry>) {
    data class Entry(val sha256: String, val size: Long, val path: String) {
        /** 이 파일만의 인터넷 주소(models.tsv의 네 번째 칸). 없으면 model_source.txt의 주소 + [path]이고, "folder"이면 폴더에서만 넣는다 */
        var source: String? = null
            private set
        val folderOnly get() = source == FOLDER

        /** 이 파일이 든 zip(다섯째, 여섯째 칸이 그 SHA-256과 크기). 있으면 [source]는 zip의 주소이고, 받아서 [path]를 꺼낸다 */
        var archive: Entry? = null
            private set

        constructor(sha256: String, size: Long, path: String, source: String?, archive: Entry? = null) : this(sha256, size, path) {
            this.source = source
            this.archive = archive
        }

        /** 이 파일을 쓰는 판. null이면 모든 판이 같이 쓴다. 0.2판의 파일은 처음 나온 자리(맨 위 폴더)에 그대로 있고, 다른 판은 자기 폴더에 있다 */
        val model: String? get() = path.substringBefore('/', "").takeIf { it.startsWith("turbo-") } ?: FIRST.takeIf { OWN.matches(path) }
    }

    /** 고른 폴더 안의 파일 하나. 시험에서는 진짜 파일로 바꿔 끼운다. */
    class Source(val size: Long, val open: () -> InputStream)

    constructor(context: Context) : this(File(context.filesDir, "models"), context.assets.open("models.tsv").bufferedReader().use { parse(it.readText()) })

    private val verified = File(dir, "verified.tsv")

    /** 목록에 있는 판. 0.2가 있으면 그것이 처음이다 */
    val models = manifest.mapNotNull { it.model }.distinct().sortedBy { it != FIRST }.ifEmpty { listOf(FIRST) }

    /** 고르지 않았을 때 쓰는 판 */
    val first get() = models.first()

    private fun files(model: String) = manifest.filter { it.model == null || it.model == model }

    fun totalBytes(model: String = first) = files(model).sumOf { it.size }

    fun ownBytes(model: String) = manifest.filter { it.model == model }.sumOf { it.size }

    fun missing(model: String = first): List<Entry> {
        val known = readVerified()
        return files(model).filterNot { it in known && File(dir, it.path).length() == it.size }
    }

    /** 이 판만 쓰는 파일을 지운다. 받다 만 조각도 지운다 */
    fun delete(model: String) {
        val own = manifest.filter { it.model == model }
        writeVerified(readVerified().filter { it.path !in own.map(Entry::path) })
        own.forEach { File(dir, it.path).delete(); part(it).delete(); it.archive?.let(::part)?.delete() }
    }

    private fun part(entry: Entry) = File(dir, "${entry.path}.${entry.sha256.take(8)}$PART")

    /**
     * 없는 것만 복사한다. 하나가 끝날 때마다 적어 두므로, 끊겨도 다음에는 남은 것부터 한다.
     * 따로 받아 둘 수 있는 파일([Entry.source]가 있는 것)이 있으면 나머지는 없어도 된다. 그것은 인터넷에서 받는다.
     */
    fun import(model: String = first, list: () -> Map<String, Source>): Flow<ImportEvent> = flow {
        val all = missing(model)
        emit(ImportEvent.Progress(0, all.sumOf { it.size }))
        if (all.isEmpty()) return@flow emit(ImportEvent.Done)
        try {
            val found = locate(list(), all)
            val (need, rest) = all.partition { it.path in found }
            val absent = if (all.any { it.source != null }) rest.filter { it.source != null } else rest
            val total = need.sumOf { it.size }
            if (absent.isNotEmpty()) return@flow emit(ImportEvent.Failed("고른 폴더에 모델 파일이 없습니다: ${names(absent)}"))
            val wrong = need.filter { found.getValue(it.path).size != it.size }
            if (wrong.isNotEmpty()) return@flow emit(ImportEvent.Failed("파일 크기가 다릅니다. 복사가 덜 됐거나 다른 판입니다: ${names(wrong)}"))
            dir.mkdirs()
            dir.walk().filter { it.name.endsWith(PART) }.forEach { it.delete() }
            val room = dir.usableSpace + need.sumOf { File(dir, it.path).length() }
            if (room < total + SPARE) return@flow emit(ImportEvent.Failed("저장 공간이 모자랍니다. ${gb(total + SPARE - room)}GB를 더 비워 주세요."))
            var done = 0L
            val buffer = ByteArray(1 shl 20)
            for (entry in need) {
                val target = File(dir, entry.path)
                val part = File(dir, entry.path + PART)
                target.parentFile!!.mkdirs()
                writeVerified(readVerified().filter { it.path != entry.path })
                target.delete() // 옛 판을 먼저 지워야 공간이 난다
                try {
                    val digest = MessageDigest.getInstance("SHA-256")
                    found.getValue(entry.path).open().use { from ->
                        part.outputStream().use { to ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = from.read(buffer)
                                if (n < 0) break
                                to.write(buffer, 0, n)
                                digest.update(buffer, 0, n)
                                val before = done
                                done += n
                                if (done / STEP != before / STEP) emit(ImportEvent.Progress(done, total))
                            }
                            to.fd.sync()
                        }
                    }
                    if (digest.digest().joinToString("") { "%02x".format(it) } != entry.sha256) {
                        return@flow emit(ImportEvent.Failed("파일이 손상됐거나 다른 판입니다: ${entry.path}"))
                    }
                    replace(part, target)
                } finally {
                    part.delete()
                }
                writeVerified(readVerified() + entry)
            }
            emit(ImportEvent.Progress(total, total))
            if (rest.isEmpty()) emit(ImportEvent.Done)
            else emit(ImportEvent.Failed("NPU 파일은 다 넣었습니다. 이제 나머지 ${gb(rest.sumOf { it.size })}GB를 인터넷에서 받으세요.", half = true))
        } catch (e: IOException) {
            emit(ImportEvent.Failed("파일을 복사하지 못했습니다: ${e.message}"))
        } catch (e: SecurityException) {
            emit(ImportEvent.Failed("고른 폴더를 읽을 권한이 없습니다."))
        }
    }.flowOn(Dispatchers.IO)

    /**
     * 없는 것만 인터넷에서 받는다. 받던 파일(.part)은 취소하거나 실패해도 남겨 두고 다음에 그 뒤부터 받는다.
     * 이름에 해시를 넣어, 앱을 갱신해 모델 판이 바뀌면 옛 판의 조각에 이어 붙이지 않는다.
     */
    fun download(http: ModelDownload, model: String = first): Flow<ImportEvent> = flow {
        val (folder, need) = missing(model).partition { it.folderOnly }
        val end = if (folder.isEmpty()) ImportEvent.Done
        else ImportEvent.Failed("이제 이 폰의 NPU용 파일(${gb(folder.sumOf { it.size })}GB)이 든 폴더를 골라 넣으세요. 이 파일은 인터넷에서 받을 수 없습니다.", half = true)
        val units = need.map { it.archive ?: it }.distinct() // 받을 것. zip은 하나로 센다
        val total = units.sumOf { it.size }
        if (need.isEmpty()) {
            emit(ImportEvent.Progress(0, 0))
            return@flow emit(end)
        }
        try {
            val parts = units.associateWith(::part)
            val keep = (manifest + manifest.mapNotNull { it.archive }).map(::part).toSet() // 다른 판을 받다 만 조각은 남긴다
            dir.walk().filter { it.name.endsWith(PART) && it !in keep }.toList().forEach { it.delete() }
            parts.forEach { (entry, part) -> if (part.length() > entry.size) part.delete() }
            var done = parts.values.sumOf { it.length() }
            emit(ImportEvent.Progress(done, total))
            dir.mkdirs()
            val room = dir.usableSpace + need.sumOf { File(dir, it.path).length() }
            // zip은 하나씩 받아 풀고 지우므로, 가장 큰 것 하나만큼만 더 있으면 된다
            val want = need.sumOf { it.size } + (need.mapNotNull { it.archive }.maxOfOrNull { it.size } ?: 0) - done + SPARE
            if (room < want) return@flow emit(ImportEvent.Failed("저장 공간이 모자랍니다. ${gb(want - room)}GB를 더 비워 주세요."))
            var told = System.nanoTime()
            for ((entry, part) in parts) {
                val inside = need.filter { it.archive == entry }
                val target = File(dir, entry.path)
                target.parentFile!!.mkdirs()
                if (inside.isEmpty()) {
                    writeVerified(readVerified().filter { it.path != entry.path })
                    target.delete()
                }
                val others = done - part.length()
                http.fetch(entry, part) { size ->
                    done = others + size
                    val now = System.nanoTime()
                    if (now - told > TELL) {
                        told = now
                        emit(ImportEvent.Progress(done, total))
                    }
                }
                if (inside.isEmpty()) {
                    replace(part, target)
                    writeVerified(readVerified() + entry)
                } else {
                    unpack(part, inside)
                    part.delete()
                }
                done = others + entry.size
            }
            emit(ImportEvent.Progress(total, total))
            emit(end)
        } catch (e: ModelDownload.Stopped) {
            emit(ImportEvent.Failed(e.message!!))
        } catch (e: IOException) {
            emit(ImportEvent.Failed("받은 파일을 저장하지 못했습니다: ${e.message}"))
        }
    }.flowOn(Dispatchers.IO)

    /** [zip]에서 [wanted]만 꺼내 확인하고 제자리에 둔다. */
    private suspend fun unpack(zip: File, wanted: List<Entry>) {
        val left = wanted.associateBy { it.path }.toMutableMap()
        val buffer = ByteArray(1 shl 20)
        ZipInputStream(zip.inputStream().buffered(1 shl 18)).use { from ->
            while (left.isNotEmpty()) {
                val entry = left.remove((from.nextEntry ?: break).name) ?: continue
                val target = File(dir, entry.path)
                val part = part(entry)
                target.parentFile!!.mkdirs()
                writeVerified(readVerified().filter { it.path != entry.path })
                target.delete()
                try {
                    val digest = MessageDigest.getInstance("SHA-256")
                    part.outputStream().use { to ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = from.read(buffer)
                            if (n < 0) break
                            to.write(buffer, 0, n)
                            digest.update(buffer, 0, n)
                        }
                        to.fd.sync()
                    }
                    if (digest.digest().joinToString("") { "%02x".format(it) } != entry.sha256) throw IOException("압축 속 파일이 다릅니다: ${entry.path}")
                    replace(part, target)
                } finally {
                    part.delete()
                }
                writeVerified(readVerified() + entry)
            }
        }
        if (left.isNotEmpty()) throw IOException("압축 속에 없습니다: ${names(left.values.toList())}")
    }

    private fun readVerified(): Set<Entry> = if (verified.exists()) parse(verified.readText()).toSet() else emptySet()

    private fun writeVerified(entries: Collection<Entry>) {
        val part = File(dir, "verified.tsv$PART")
        part.writeText(entries.joinToString("") { "${it.sha256}\t${it.size}\t${it.path}\n" })
        replace(part, verified)
    }

    private fun replace(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    companion object {
        const val FIRST = "turbo-v0.2"
        const val FOLDER = "folder"

        /** 맨 위 폴더의 파일 가운데 0.2판만 쓰는 것: 컴파일된 블록, 마지막 층, 변조값 */
        private val OWN = Regex("""[pu]\d_\d+.*|final_w\.bin|\w+mods(_\w+)?\.bin""")
        private const val PART = ".part"
        private const val SPARE = 500_000_000L
        private const val STEP = 32L shl 20 // 이만큼 복사할 때마다 알린다
        private const val TELL = 250_000_000L // 받을 때는 이 시간(ns)마다 알린다

        fun parse(text: String) = text.lines().filter { it.isNotBlank() }.map { l ->
            val c = l.trim().split('\t')
            val source = c.getOrNull(3)
            Entry(c[0], c[1].toLong(), c[2], source, c.getOrNull(5)?.let { size -> Entry(c[4], size.toLong(), source!!.substringAfterLast('/'), source) })
        }

        /** 압축을 풀 때 생긴 폴더 안에 있어도 찾는다. 바로 보이는 것이 먼저이고, 여럿이면 크기가 맞는 것을 쓴다 */
        private fun locate(found: Map<String, Source>, wanted: List<Entry>) = buildMap {
            for (e in wanted) {
                val near = found.filterKeys { it == e.path || it.endsWith("/" + e.path) }.entries.sortedBy { it.key.length }.map { it.value }
                put(e.path, near.firstOrNull { it.size == e.size } ?: near.firstOrNull() ?: continue)
            }
        }

        private fun names(files: List<Entry>) = files.take(3).joinToString { it.path } + if (files.size > 3) " 외 ${files.size - 3}개" else ""

        private fun gb(bytes: Long) = "%.1f".format(bytes / 1e9 + 0.05)

        /** 사용자가 고른 폴더(ACTION_OPEN_DOCUMENT_TREE)의 파일들. 세 단계 아래까지 본다(고른 폴더/압축 이름/판 이름/파일). */
        fun list(context: Context, tree: Uri): Map<String, Source> {
            val out = mutableMapOf<String, Source>()
            fun walk(id: String, prefix: String, depth: Int) {
                val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE, Document.COLUMN_MIME_TYPE)
                val cursor = context.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), columns, null, null, null)
                    ?: throw IOException("폴더를 열지 못함")
                cursor.use { c ->
                    while (c.moveToNext()) {
                        val child = c.getString(0)
                        val name = prefix + c.getString(1)
                        if (c.getString(3) == Document.MIME_TYPE_DIR) {
                            if (depth > 0) walk(child, "$name/", depth - 1)
                        } else {
                            val uri = DocumentsContract.buildDocumentUriUsingTree(tree, child)
                            out[name] = Source(c.getLong(2)) { context.contentResolver.openInputStream(uri) ?: throw IOException("열 수 없음: $name") }
                        }
                    }
                }
            }
            walk(DocumentsContract.getTreeDocumentId(tree), "", 3)
            return out
        }
    }
}
