package app.anima.phone.data

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ImageExporter(private val context: Context, private val history: HistoryStore, private val embed: () -> Boolean = { false }) {

    /** 갤러리의 Pictures/Anima_Mobile에 png 원본을 그대로 복사한다. */
    suspend fun saveToGallery(entry: HistoryEntry): Uri = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName(entry))
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$ALBUM")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("갤러리에 항목을 만들지 못함")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("갤러리 파일을 열지 못함")
            out.use { o -> write(entry, o) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: IOException) {
            resolver.delete(uri, null, null)
            throw e
        }
        uri
    }

    private fun write(entry: HistoryEntry, out: OutputStream) = history.imageFile(entry.id).inputStream().buffered().use {
        if (embed()) PngText.copy(it, out, parametersOf(entry)) else it.copyTo(out)
    }

    fun shareIntent(entry: HistoryEntry): Intent {
        // 설정을 담지 않으면 원본을 그대로 보여 준다. 담으면 담은 사본을 만든다. 앞에 만든 사본은 지운다
        val shared = File(context.cacheDir, "share")
        shared.deleteRecursively()
        val file = if (!embed()) history.imageFile(entry.id) else File(shared, "${entry.id}.png").also { f ->
            shared.mkdirs()
            f.outputStream().use { write(entry, it) }
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file, fileName(entry))
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = android.content.ClipData.newRawUri(null, uri) // 공유 창의 미리보기에도 읽기 권한이 간다
        }
        return Intent.createChooser(send, null)
    }

    private fun fileName(entry: HistoryEntry): String {
        val time = Instant.ofEpochMilli(entry.createdAt).atZone(ZoneId.systemDefault()).format(FORMAT)
        return "anima_${time}_${entry.info.seed}.png"
    }

    companion object {
        const val ALBUM = "Anima_Mobile"
        private val FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
    }
}
