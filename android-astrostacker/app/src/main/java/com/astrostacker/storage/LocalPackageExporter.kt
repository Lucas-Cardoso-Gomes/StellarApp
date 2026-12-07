package com.astrostacker.storage

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import com.astrostacker.data.model.CaptureSessionRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

class LocalPackageExporter(private val context: Context) {

    companion object {
        const val GALLERY_ALBUM_NAME = "AstroStacker"
        private const val GALLERY_MARKER_FILE = "gallery_uri.txt"
        private val FILE_TS_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.US).withZone(ZoneOffset.UTC)
        private val EXIF_TS_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss", Locale.US).withZone(ZoneOffset.UTC)
    }

    fun readTrackedGalleryUri(sessionDir: File): String? {
        val marker = File(sessionDir, GALLERY_MARKER_FILE)
        if (!marker.exists()) return null
        return runCatching { marker.readText().trim().takeIf { it.isNotEmpty() } }.getOrNull()
    }

    fun hasGalleryMarker(sessionDir: File): Boolean = File(sessionDir, GALLERY_MARKER_FILE).exists()

    fun isGalleryEntryPresent(galleryUri: String?): Boolean {
        if (galleryUri.isNullOrBlank()) return false
        return runCatching {
            if (galleryUri.startsWith("content://")) {
                val uri = Uri.parse(galleryUri)
                context.contentResolver.query(
                    uri,
                    arrayOf(MediaStore.MediaColumns._ID),
                    null,
                    null,
                    null
                )?.use { cursor -> cursor.moveToFirst() } ?: false
            } else {
                File(galleryUri).exists()
            }
        }.getOrDefault(false)
    }

    /**
     * Publishes the capture's stretched JPEG preview to the phone's public Gallery
     * (`Pictures/AstroStacker`) via MediaStore (Android 10+) or public Pictures + MediaScanner
     * (Android 8-9), embedding camera/GPS EXIF metadata and tracking the resulting URI so it
     * is never duplicated and can be cleanly removed if the user deletes the capture.
     */
    suspend fun publishToGallery(
        session: CaptureSessionRecord,
        forceReplace: Boolean = false
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val sessionDir = File(session.sessionDirPath)
            val existing = session.galleryUri ?: readTrackedGalleryUri(sessionDir)
            if (!forceReplace && existing != null && isGalleryEntryPresent(existing)) {
                return@runCatching existing
            }
            if (forceReplace && existing != null) {
                deleteFromGallery(session)
            }

            val srcJpg = File(session.previewJpgPath)
            require(srcJpg.exists() && srcJpg.length() > 0L) {
                "Arquivo de preview não encontrado para publicar na galeria."
            }

            val instant = runCatching { Instant.parse(session.telemetry.timestampUtc) }
                .getOrElse { Instant.ofEpochMilli(srcJpg.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()) }
            val dateTakenMs = instant.toEpochMilli()
            val shortId = session.captureId.replace("-", "").take(8)
            val displayName = "AstroStacker_${FILE_TS_FORMATTER.format(instant)}_$shortId.jpg"

            // Write EXIF metadata into a temporary copy before streaming to MediaStore
            val exifTemp = File(sessionDir, ".gallery_exif_tmp.jpg")
            try {
                srcJpg.copyTo(exifTemp, overwrite = true)
                applyExifMetadata(exifTemp, session, instant)

                val savedRef: String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val resolver = context.contentResolver
                    val relativePath = "${Environment.DIRECTORY_PICTURES}/$GALLERY_ALBUM_NAME"
                    val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

                    // Avoid duplicates if an entry with the exact display name already exists
                    val existingUri = findExistingMediaStoreImage(relativePath, displayName)
                    val targetUri = existingUri ?: run {
                        val values = ContentValues().apply {
                            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                            put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
                            put(MediaStore.Images.Media.DATE_TAKEN, dateTakenMs)
                            put(MediaStore.Images.Media.DATE_ADDED, dateTakenMs / 1000L)
                            put(MediaStore.Images.Media.IS_PENDING, 1)
                        }
                        resolver.insert(collection, values)
                            ?: error("Falha ao criar item na galeria para $displayName")
                    }

                    if (existingUri == null) {
                        try {
                            resolver.openOutputStream(targetUri)?.use { out ->
                                exifTemp.inputStream().use { input -> input.copyTo(out) }
                            } ?: error("Falha ao gravar imagem na galeria")

                            val readyValues = ContentValues().apply {
                                put(MediaStore.Images.Media.IS_PENDING, 0)
                            }
                            resolver.update(targetUri, readyValues, null, null)
                        } catch (writeErr: Exception) {
                            runCatching { resolver.delete(targetUri, null, null) }
                            throw writeErr
                        }
                    }

                    targetUri.toString()
                } else {
                    @Suppress("DEPRECATION")
                    val picturesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
                    val albumDir = File(picturesDir, GALLERY_ALBUM_NAME).apply { mkdirs() }
                    val destFile = File(albumDir, displayName)
                    exifTemp.copyTo(destFile, overwrite = true)
                    destFile.setLastModified(dateTakenMs)
                    MediaScannerConnection.scanFile(
                        context,
                        arrayOf(destFile.absolutePath),
                        arrayOf("image/jpeg"),
                        null
                    )
                    destFile.absolutePath
                }

                runCatching {
                    File(sessionDir, GALLERY_MARKER_FILE).writeText(savedRef)
                }
                savedRef
            } finally {
                exifTemp.delete()
            }
        }
    }

    /**
     * Deletes the gallery copy associated with this capture (if present).
     * Never throws if the image was already removed externally by the user.
     */
    suspend fun deleteFromGallery(session: CaptureSessionRecord): Boolean = withContext(Dispatchers.IO) {
        val sessionDir = File(session.sessionDirPath)
        val trackedRef = session.galleryUri ?: readTrackedGalleryUri(sessionDir)
        var removed = false

        if (!trackedRef.isNullOrBlank()) {
            runCatching {
                if (trackedRef.startsWith("content://")) {
                    val count = context.contentResolver.delete(Uri.parse(trackedRef), null, null)
                    removed = count > 0
                } else {
                    val file = File(trackedRef)
                    if (file.exists()) {
                        removed = file.delete()
                        @Suppress("DEPRECATION")
                        context.contentResolver.delete(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                            "${MediaStore.MediaColumns.DATA} = ?",
                            arrayOf(file.absolutePath)
                        )
                    }
                }
            }
        }

        // Also check by unique shortId in Pictures/AstroStacker in case marker was missing
        if (!removed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val shortId = session.captureId.replace("-", "").take(8)
                val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val selection = "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Images.Media.DISPLAY_NAME} LIKE ?"
                val args = arrayOf("%$GALLERY_ALBUM_NAME%", "%_$shortId.jpg")
                val count = context.contentResolver.delete(collection, selection, args)
                if (count > 0) removed = true
            }
        }

        removed
    }

    private fun findExistingMediaStoreImage(relativePath: String, displayName: String): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val projection = arrayOf(MediaStore.Images.Media._ID)
        val selection = "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Images.Media.DISPLAY_NAME} = ?"
        val args = arrayOf("$relativePath%", displayName)
        return runCatching {
            context.contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    ContentUris.withAppendedId(collection, id)
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun applyExifMetadata(file: File, session: CaptureSessionRecord, instant: Instant) {
        runCatching {
            val exif = ExifInterface(file.absolutePath)
            val t = session.telemetry
            if (t.device.manufacturer.isNotBlank()) {
                exif.setAttribute(ExifInterface.TAG_MAKE, t.device.manufacturer)
            }
            if (t.device.model.isNotBlank()) {
                exif.setAttribute(ExifInterface.TAG_MODEL, t.device.model)
            }
            val exifDate = EXIF_TS_FORMATTER.format(instant)
            exif.setAttribute(ExifInterface.TAG_DATETIME, exifDate)
            exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, exifDate)
            exif.setAttribute(ExifInterface.TAG_SOFTWARE, "AstroStacker")
            exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, t.stackInfo.iso.toString())
            val expSec = t.stackInfo.totalIntegrationSec
            val expFormatted = if (expSec < 1.0) {
                String.format(Locale.US, "%.6f", expSec)
            } else {
                String.format(Locale.US, "%.2f", expSec)
            }
            exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, expFormatted)
            if (t.optics.focalLengthMm > 0.0) {
                val num = (t.optics.focalLengthMm * 100.0).toInt().coerceAtLeast(1)
                exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "$num/100")
            }
            if (t.optics.aperture > 0.0) {
                exif.setAttribute(
                    ExifInterface.TAG_F_NUMBER,
                    String.format(Locale.US, "%.2f", t.optics.aperture)
                )
            }
            if (t.location.latitude != 0.0 || t.location.longitude != 0.0) {
                exif.setLatLong(t.location.latitude, t.location.longitude)
            }
            exif.setAttribute(
                ExifInterface.TAG_IMAGE_DESCRIPTION,
                String.format(
                    Locale.US,
                    "AstroStacker %d frames x %.1fs (%.0fs) ISO %d | Az %.1f Alt %.1f",
                    t.stackInfo.frameCount,
                    t.stackInfo.singleExposureSec,
                    t.stackInfo.totalIntegrationSec,
                    t.stackInfo.iso,
                    t.pointing.azimuthTrueDeg,
                    t.pointing.altitudeDeg
                )
            )
            exif.saveAttributes()
        }
    }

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
