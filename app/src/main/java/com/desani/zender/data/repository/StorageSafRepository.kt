package com.desani.zender.data.repository

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import com.desani.zender.domain.model.FileCategory
import com.desani.zender.domain.model.TransferFileItem
import com.desani.zender.security.FileNameSanitizer
import com.desani.zender.transfer.TransferEngine
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Handles Android Storage Access Framework (SAF) URIs, DocumentFile tree traversal for folders,
 * MediaStore queries, and internal/external storage metrics without requesting unrestricted storage access.
 */
@Singleton
class StorageSafRepository @Inject constructor(
    @ApplicationContext private val context: Context
) {

    data class StorageQuotaBreakdown(
        val totalBytes: Long,
        val usedBytes: Long,
        val availableBytes: Long,
        val zenderDownloadedBytes: Long,
        val zenderFileCount: Int,
        val downloadDirectoryPath: String
    ) {
        val usedFraction: Float
            get() = if (totalBytes <= 0L) 0f else (usedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
    }

    suspend fun resolveSingleUri(uri: Uri, relativeDir: String = ""): TransferFileItem? = withContext(Dispatchers.IO) {
        try {
            val contentResolver = context.contentResolver
            var displayName = "selected_file"
            var sizeBytes = 0L

            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        displayName = cursor.getString(nameIdx)
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        sizeBytes = cursor.getLong(sizeIdx)
                    }
                }
            }

            if (sizeBytes <= 0L && uri.scheme == "file") {
                val f = File(uri.path ?: "")
                displayName = f.name
                sizeBytes = f.length()
            }

            // Some SAF/cloud document providers omit OpenableColumns.SIZE.
            // AssetFileDescriptor can provide the real length without loading the file.
            if (sizeBytes <= 0L) {
                sizeBytes = queryDocumentSize(uri)
            }

            val sanitized = FileNameSanitizer.sanitizeFileName(displayName)
            val mimeType = contentResolver.getType(uri) ?: guessMimeTypeFromName(sanitized)
            val category = TransferEngine.categorizeMimeType(mimeType, sanitized)

            TransferFileItem(
                id = UUID.randomUUID().toString(),
                uriString = uri.toString(),
                fileName = displayName,
                sanitizedFileName = sanitized,
                mimeType = mimeType,
                sizeBytes = sizeBytes,
                category = category,
                relativePath = FileNameSanitizer.sanitizeRelativeDirectory(relativeDir)
            )
        } catch (e: Exception) {
            null
        }
    }

    suspend fun resolveMultipleUris(uris: List<Uri>): List<TransferFileItem> = withContext(Dispatchers.IO) {
        uris.mapNotNull { resolveSingleUri(it) }
    }

    /**
     * Traverses a folder selected via SAF `OpenDocumentTree` and recursively collects all child files
     * while preserving safe relative folder paths.
     */
    suspend fun resolveFolderTreeUri(treeUri: Uri): List<TransferFileItem> = withContext(Dispatchers.IO) {
        val rootDoc = DocumentFile.fromTreeUri(context, treeUri) ?: return@withContext emptyList()
        val collected = mutableListOf<TransferFileItem>()
        val rootName = FileNameSanitizer.sanitizeFileName(rootDoc.name ?: "SharedFolder")
        traverseDocumentTree(rootDoc, rootName, collected)
        collected
    }

    private suspend fun traverseDocumentTree(
        folder: DocumentFile,
        currentRelativePath: String,
        output: MutableList<TransferFileItem>
    ) {
        for (child in folder.listFiles()) {
            if (child.isDirectory) {
                val subName = FileNameSanitizer.sanitizeFileName(child.name ?: "Subfolder")
                traverseDocumentTree(child, "$currentRelativePath/$subName", output)
            } else if (child.isFile) {
                val rawName = child.name ?: "file.bin"
                val sanitized = FileNameSanitizer.sanitizeFileName(rawName)
                val mime = child.type ?: guessMimeTypeFromName(sanitized)
                val reportedSize = child.length()
                val size = if (reportedSize > 0L) reportedSize else queryDocumentSize(child.uri)
                output.add(
                    TransferFileItem(
                        id = UUID.randomUUID().toString(),
                        uriString = child.uri.toString(),
                        fileName = rawName,
                        sanitizedFileName = sanitized,
                        mimeType = mime,
                        sizeBytes = size,
                        category = TransferEngine.categorizeMimeType(mime, sanitized),
                        relativePath = currentRelativePath
                    )
                )
            }
        }
    }

    suspend fun listReceivedZenderFiles(): List<TransferFileItem> = withContext(Dispatchers.IO) {
        val zenderDir = getDefaultZenderDownloadDirectory()
        if (!zenderDir.exists()) return@withContext emptyList()
        zenderDir.walkTopDown()
            .filter { it.isFile && !it.name.startsWith(".zender_part_") }
            .sortedByDescending { it.lastModified() }
            .map { file ->
                val mime = guessMimeTypeFromName(file.name)
                TransferFileItem(
                    id = file.absolutePath.hashCode().toString(),
                    uriString = Uri.fromFile(file).toString(),
                    fileName = file.name,
                    sanitizedFileName = file.name,
                    mimeType = mime,
                    sizeBytes = file.length(),
                    category = TransferEngine.categorizeMimeType(mime, file.name),
                    savedUriString = file.absolutePath
                )
            }
            .toList()
    }

    fun inspectStorageQuota(): StorageQuotaBreakdown {
        val dataDir = Environment.getDataDirectory()
        val statFs = StatFs(dataDir.path)
        val total = statFs.totalBytes
        val available = statFs.availableBytes
        val used = (total - available).coerceAtLeast(0L)

        val zenderDir = getDefaultZenderDownloadDirectory()
        val files = zenderDir.walkTopDown().filter { it.isFile && !it.name.startsWith(".zender_part_") }.toList()
        val zenderBytes = files.sumOf { it.length() }

        return StorageQuotaBreakdown(
            totalBytes = total,
            usedBytes = used,
            availableBytes = available,
            zenderDownloadedBytes = zenderBytes,
            zenderFileCount = files.size,
            downloadDirectoryPath = zenderDir.absolutePath
        )
    }

    fun getDefaultZenderDownloadDirectory(): File {
        val pubDownload = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val dir = File(pubDownload, "Zender")
        return if (dir.exists() || dir.mkdirs()) {
            dir
        } else {
            File(context.filesDir, "ZenderDownloads").apply { mkdirs() }
        }
    }

    /**
     * Returns a provider-reported document length when available.
     * A non-positive value means the provider did not expose a reliable size.
     */
    private fun queryDocumentSize(uri: Uri): Long {
        return try {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { descriptor ->
                descriptor.length.takeIf { it > 0L } ?: 0L
            } ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    private fun guessMimeTypeFromName(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "mp4", "mkv", "webm" -> "video/mp4"
            "mp3", "wav", "flac", "m4a" -> "audio/mpeg"
            "pdf" -> "application/pdf"
            "apk" -> "application/vnd.android.package-archive"
            "zip" -> "application/zip"
            "txt", "md", "json" -> "text/plain"
            else -> "application/octet-stream"
        }
    }
}
