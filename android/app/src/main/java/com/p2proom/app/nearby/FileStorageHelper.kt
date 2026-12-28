package com.p2proom.app.nearby

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

data class LocalFileDescriptor(
    val uri: Uri,
    val name: String,
    val mimeType: String,
    val size: Long,
)

data class ReceiveOutputHandle(
    val uri: Uri,
    val outputStream: OutputStream,
    val finalize: () -> Unit,
    val discard: () -> Unit,
)

object FileStorageHelper {

    private const val DOWNLOAD_SUBDIR = "P2P Room"

    fun sanitizeFileName(raw: String): String {
        var cleaned = raw
            .replace(Regex("[\\u0000-\\u001f\\u007f/\\\\:*?\"<>|]"), "_")
            .trim()
            .trimStart('.')
            .take(180)
            .trimEnd('.', ' ')
        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") {
            cleaned = "file_${System.currentTimeMillis()}"
        }
        return cleaned
    }

    fun resolveFileDescriptor(context: Context, uri: Uri): LocalFileDescriptor? {
        val resolver: ContentResolver = context.contentResolver
        var displayName = ""
        var size = -1L
        resolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                    displayName = cursor.getString(nameIdx) ?: ""
                }
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    size = cursor.getLong(sizeIdx)
                }
            }
        }
        if (size < 0) {
            runCatching {
                resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    size = afd.length
                }
            }
        }
        if (displayName.isBlank()) {
            displayName = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        }
        val cleanName = sanitizeFileName(displayName)
        val mime = resolver.getType(uri)
            ?: guessMimeFromName(cleanName)
            ?: "application/octet-stream"
        return LocalFileDescriptor(
            uri = uri,
            name = cleanName,
            mimeType = mime,
            size = size.coerceAtLeast(0L),
        )
    }

    fun collectFolderFiles(context: Context, treeUri: Uri): List<LocalFileDescriptor> {
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: return emptyList()
        val results = mutableListOf<LocalFileDescriptor>()
        fun walk(dir: DocumentFile, prefix: String) {
            for (child in dir.listFiles()) {
                if (results.size >= 500) return
                val childName = sanitizeFileName(child.name ?: "item")
                if (child.isDirectory) {
                    walk(child, if (prefix.isEmpty()) childName else "$prefix/$childName")
                } else if (child.isFile) {
                    val mime = child.type ?: guessMimeFromName(childName) ?: "application/octet-stream"
                    val label = if (prefix.isEmpty()) childName else "$prefix - $childName"
                    results.add(
                        LocalFileDescriptor(
                            uri = child.uri,
                            name = sanitizeFileName(label),
                            mimeType = mime,
                            size = child.length().coerceAtLeast(0L),
                        ),
                    )
                }
            }
        }
        walk(root, "")
        return results
    }

    fun openReceiveOutput(context: Context, rawFileName: String, rawMimeType: String): ReceiveOutputHandle {
        val safeName = sanitizeFileName(rawFileName)
        val safeMime = rawMimeType.ifBlank { guessMimeFromName(safeName) ?: "application/octet-stream" }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, safeMime)
                put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DOWNLOADS}/$DOWNLOAD_SUBDIR",
                )
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Could not create file in Downloads")
            val stream = resolver.openOutputStream(uri, "w")
                ?: run {
                    resolver.delete(uri, null, null)
                    throw IllegalStateException("Could not open Downloads output stream")
                }
            return ReceiveOutputHandle(
                uri = uri,
                outputStream = stream,
                finalize = {
                    val done = ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }
                    runCatching { resolver.update(uri, done, null, null) }
                },
                discard = {
                    runCatching { stream.close() }
                    runCatching { resolver.delete(uri, null, null) }
                },
            )
        }

        // Legacy fallback for Android 8–9 (API 26–28)
        @Suppress("DEPRECATION")
        val baseDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val targetDir = File(baseDir, DOWNLOAD_SUBDIR)
        if (!targetDir.exists()) targetDir.mkdirs()
        val destFile = uniqueFile(targetDir, safeName)
        val stream = FileOutputStream(destFile)
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            destFile,
        )
        return ReceiveOutputHandle(
            uri = uri,
            outputStream = stream,
            finalize = { /* already written directly */ },
            discard = {
                runCatching { stream.close() }
                runCatching { destFile.delete() }
            },
        )
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 2
        while (candidate.exists()) {
            candidate = File(dir, "$stem ($i)$ext")
            i++
        }
        return candidate
    }

    fun openFileIntent(context: Context, uriString: String, mimeType: String) {
        val uri = Uri.parse(uriString)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType.ifBlank { "*/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(Intent.createChooser(intent, "Open with")) }
    }

    fun shareFileIntent(context: Context, uriString: String, mimeType: String) {
        val uri = Uri.parse(uriString)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType.ifBlank { "*/*" }
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(Intent.createChooser(intent, "Share file")) }
    }

    private fun guessMimeFromName(name: String): String? {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty()) return null
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
    }
}
