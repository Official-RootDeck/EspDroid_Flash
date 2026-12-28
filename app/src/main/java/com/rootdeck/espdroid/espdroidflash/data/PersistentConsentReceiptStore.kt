package com.rootdeck.espdroid.espdroidflash.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.BaseColumns
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import android.content.pm.PackageManager
import android.Manifest
import java.io.File
import java.io.FileOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Stores a small consent receipt in public Downloads so it can outlive app-private data.
 * On Android 10+ this uses the Downloads MediaStore collection and needs no broad storage
 * permission. On Android 9 and below the caller must obtain WRITE_EXTERNAL_STORAGE first.
 */
internal class PersistentConsentReceiptStore(context: Context) {
    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver

    fun write(json: String): Uri {
        require(json.toByteArray(Charsets.UTF_8).size in 1..MAX_RECEIPT_BYTES) {
            "The privacy consent receipt is empty or exceeds the supported size limit."
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            writeWithMediaStore(json)
        } else {
            writeLegacyFile(json)
        }
    }

    fun read(): String? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                readWithMediaStore()
            } else {
                readLegacyFile()
            }
        }.getOrNull()
    }

    fun delete() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val uri = findMediaStoreUri() ?: return
                resolver.delete(uri, null, null)
            } else {
                legacyFile().delete()
            }
        }
    }

    private fun requireLegacyStoragePermission() {
        val granted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
        check(granted) {
            "Storage permission is required on Android 9 and earlier to read or save the consent receipt in Downloads."
        }
    }

    private fun writeLegacyFile(json: String): Uri {
        requireLegacyStoragePermission()
        val destination = legacyFile()
        val parent = destination.parentFile
        check(parent != null && (parent.isDirectory || parent.mkdirs())) {
            "Unable to create the Downloads/EspDroidFlash directory."
        }

        val temporary = File(parent, "$FILE_NAME.tmp")
        val backup = File(parent, ".$FILE_NAME.bak")
        FileOutputStream(temporary).use { stream ->
            stream.write(json.toByteArray(Charsets.UTF_8))
            stream.flush()
            stream.fd.sync()
        }
        if (backup.exists()) check(backup.delete()) {
            "Unable to clean up an earlier temporary consent receipt backup."
        }
        val movedPrevious = destination.exists()
        if (movedPrevious) check(destination.renameTo(backup)) {
            temporary.delete()
            "Unable to preserve the existing consent receipt before replacing it."
        }
        if (!temporary.renameTo(destination)) {
            temporary.delete()
            if (movedPrevious) backup.renameTo(destination)
            error("Unable to save the privacy consent receipt in Downloads.")
        }
        if (backup.exists()) backup.delete()
        return Uri.fromFile(destination)
    }

    private fun readLegacyFile(): String? {
        if (!hasLegacyStoragePermission()) return null
        val file = legacyFile()
        return if (file.isFile && file.length() in 1..MAX_RECEIPT_BYTES.toLong()) {
            file.readText(Charsets.UTF_8)
        } else {
            null
        }
    }

    private fun hasLegacyStoragePermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED

    private fun legacyFile(): File = File(
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), SUBDIRECTORY),
        FILE_NAME
    )

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun writeWithMediaStore(json: String): Uri {
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val previousUri = findMediaStoreUri()
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, FILE_NAME)
            put(MediaStore.MediaColumns.MIME_TYPE, JSON_MIME_TYPE)
            put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_DOWNLOAD_PATH)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        // Write a new pending row first. Do not overwrite/delete the previous valid
        // receipt until the replacement has been completely written and published.
        val newUri = resolver.insert(collection, values)
            ?: error("Android could not create the privacy consent receipt in Downloads.")

        try {
            resolver.openOutputStream(newUri, "wt").use { output ->
                checkNotNull(output) { "Android could not open the privacy consent receipt for writing." }
                output.write(json.toByteArray(Charsets.UTF_8))
                output.flush()
            }
            val publishValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            check(resolver.update(newUri, publishValues, null, null) > 0) {
                "Android could not publish the privacy consent receipt in Downloads."
            }
            if (previousUri != null && previousUri != newUri) {
                // Best-effort cleanup only after new receipt is visible and complete.
                runCatching { resolver.delete(previousUri, null, null) }
            }
            return newUri
        } catch (t: Throwable) {
            // Preserve the previous accepted receipt if this replacement failed.
            runCatching { resolver.delete(newUri, null, null) }
            throw t
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun readWithMediaStore(): String? {
        val uri = findMediaStoreUri() ?: return null
        return resolver.openInputStream(uri)?.use { input ->
            String(input.readBounded(MAX_RECEIPT_BYTES), Charsets.UTF_8)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun findMediaStoreUri(): Uri? {
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val projection = arrayOf(BaseColumns._ID)
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?"
        val selectionArgs = arrayOf(FILE_NAME, RELATIVE_DOWNLOAD_PATH)
        return resolver.query(collection, projection, selection, selectionArgs, "${MediaStore.MediaColumns.DATE_MODIFIED} DESC")
            ?.use { cursor ->
                if (!cursor.moveToFirst()) null
                else {
                    val id = cursor.getLong(cursor.getColumnIndexOrThrow(BaseColumns._ID))
                    Uri.withAppendedPath(collection, id.toString())
                }
            }
    }

    companion object {
        const val SUBDIRECTORY = "EspDroidFlash"
        const val FILE_NAME = "PrivacyConsent.json"
        const val RELATIVE_DOWNLOAD_PATH = "Download/$SUBDIRECTORY/"
        const val DISPLAY_LOCATION = "Downloads/$SUBDIRECTORY/$FILE_NAME"
        private const val JSON_MIME_TYPE = "application/json"
        private const val MAX_RECEIPT_BYTES = 8 * 1024
    }
}

private fun InputStream.readBounded(maxBytes: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(1024)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        if (output.size() + count > maxBytes) {
            throw IllegalArgumentException("The saved privacy consent receipt exceeds the supported size limit.")
        }
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}
