package com.astrostacker.storage

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.astrostacker.data.model.CaptureSessionRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class LocalPackageExporter(private val context: Context) {

    suspend fun exportToDocuments(session: CaptureSessionRecord): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val folderRelative = "${Environment.DIRECTORY_DOCUMENTS}/AstroStacker/${session.captureId}"
            val files = listOf(
                Triple(File(session.tiffPath), "stacked_linear.tiff", "image/tiff"),
                Triple(File(session.previewJpgPath), "preview_stretched.jpg", "image/jpeg"),
                Triple(File(session.telemetryJsonPath), "telemetry.json", "application/json")
            )

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                for ((src, name, mime) in files) {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                        put(MediaStore.MediaColumns.MIME_TYPE, mime)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, folderRelative)
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val uri = resolver.insert(collection, values)
                        ?: error("Falha ao criar item no MediaStore para $name")
                    resolver.openOutputStream(uri)?.use { out ->
                        src.inputStream().use { input -> input.copyTo(out) }
                    } ?: error("Falha ao abrir OutputStream para $name")
                    values.clear()
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                }
            } else {
                @Suppress("DEPRECATION")
                val docsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
                val targetDir = File(docsDir, "AstroStacker/${session.captureId}").apply { mkdirs() }
                for ((src, name, _) in files) {
                    src.copyTo(File(targetDir, name), overwrite = true)
                }
            }

            "Documents/AstroStacker/${session.captureId}"
        }
    }
}
