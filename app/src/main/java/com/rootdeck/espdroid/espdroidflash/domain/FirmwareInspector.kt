package com.rootdeck.espdroid.espdroidflash.domain

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.net.toUri
import com.esp.flash.FlashConfig
import com.esp.flash.chips.ChipRegistry
import com.esp.flash.flash.FlashImageParser
import com.esp.flash.image.FirmwareMetadata
import com.esp.flash.image.FirmwareSource
import com.esp.flash.util.ByteUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.Locale

class FirmwareInspector(
    private val context: Context,
    private val chipRegistry: ChipRegistry = ChipRegistry.getDefault()
) {

    fun validateBinExtension(displayName: String): String? {
        val trimmed = displayName.trim()
        if (trimmed.isEmpty()) {
            return "Selected file has no filename. Choose a valid .bin firmware binary."
        }
        val lower = trimmed.lowercase(Locale.US)
        if (!lower.endsWith(".bin")) {
            val ext = trimmed.substringAfterLast('.', missingDelimiterValue = "none")
            val hint = when (ext.lowercase(Locale.US)) {
                "csv" -> "Load partition tables via 'Load default partition CSV' instead."
                "elf", "hex", "json", "zip", "txt" -> "Only compiled .bin firmware images are supported."
                else -> "Only .bin firmware files are allowed in the flash address table."
            }
            return "Rejected '$trimmed': .$ext is not a .bin firmware file. $hint"
        }
        return null
    }

    suspend fun verifyUriAccessible(uriString: String): String? = withContext(Dispatchers.IO) {
        val uri = runCatching { uriString.toUri() }.getOrNull()
            ?: return@withContext "Invalid firmware document URI. Remove and re-add the .bin file."
        if ("file".equals(uri.scheme, ignoreCase = true)) {
            val path = uri.path ?: return@withContext "Firmware file path is missing."
            val candidateFile = File(path).canonicalFile
            if (!com.rootdeck.espdroid.espdroidflash.data.TempFileManager.isInsideDirectory(candidateFile, context.cacheDir) &&
                !com.rootdeck.espdroid.espdroidflash.data.TempFileManager.isInsideDirectory(candidateFile, context.filesDir)
            ) {
                return@withContext "Blocked untrusted external file:// URI."
            }
            if (!candidateFile.exists() || !candidateFile.canRead()) {
                return@withContext "Source file is no longer accessible (file deleted or unreadable). Remove and re-add the .bin file."
            }
            return@withContext null
        }

        try {
            val stream = context.contentResolver.openInputStream(uri)
                ?: return@withContext "Source file could not be opened (permission revoked or document deleted). Remove and re-add the .bin file."
            stream.use { it.read() }
            null
        } catch (_: SecurityException) {
            "Read permission for source document was revoked. Remove and re-add the .bin file."
        } catch (_: Exception) {
            "Source document is no longer accessible (deleted or moved). Remove and re-add the .bin file."
        }
    }

    suspend fun inspectBinaryUri(
        uri: Uri,
        partitionTableCheckOffset: Long = 0x8000L
    ): Result<InspectedFile> = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
        } catch (_: UnsupportedOperationException) {
        }

        val displayName = resolveDisplayName(uri)
        val extensionError = validateBinExtension(displayName)
        if (extensionError != null) {
            return@withContext Result.failure(IllegalArgumentException(extensionError))
        }

        val reportedSize = resolveByteSize(uri)
        val source = if ("file".equals(uri.scheme, ignoreCase = true) && !uri.path.isNullOrBlank()) {
            val candidateFile = File(uri.path!!).canonicalFile
            if (com.rootdeck.espdroid.espdroidflash.data.TempFileManager.isInsideDirectory(candidateFile, context.cacheDir) ||
                com.rootdeck.espdroid.espdroidflash.data.TempFileManager.isInsideDirectory(candidateFile, context.filesDir)
            ) {
                FirmwareSource.fromFile(candidateFile)
            } else {
                return@withContext Result.failure(
                    SecurityException("Blocked untrusted external file:// URI outside ContentResolver.")
                )
            }
        } else {
            FirmwareSource.fromUri(resolver, uri, displayName)
        }

        try {
            val shaPrefixAndActualSize = computeShortSha256Streaming(source)
            val actualSize = if (shaPrefixAndActualSize.second > 0L) {
                shaPrefixAndActualSize.second
            } else {
                reportedSize.coerceAtLeast(0L)
            }

            if (actualSize <= 0L) {
                return@withContext Result.success(
                    InspectedFile(
                        uriString = uri.toString(),
                        displayName = displayName,
                        byteSize = 0L,
                        sha256ShortHex = null,
                        metadata = null,
                        hasPartitionTableMagicAt0 = false,
                        hasMergedPartitionMagicAt8000 = false,
                        suggestedChipName = null,
                        inspectionError = "File '$displayName' is empty (0 bytes)."
                    )
                )
            }

            if (actualSize > FlashConfig.DEFAULT_MAX_FIRMWARE_SIZE_BYTES) {
                return@withContext Result.success(
                    InspectedFile(
                        uriString = uri.toString(),
                        displayName = displayName,
                        byteSize = actualSize,
                        sha256ShortHex = shaPrefixAndActualSize.first,
                        metadata = null,
                        hasPartitionTableMagicAt0 = false,
                        hasMergedPartitionMagicAt8000 = false,
                        suggestedChipName = null,
                        inspectionError = "File '$displayName' ($actualSize bytes) exceeds the ${FlashConfig.DEFAULT_MAX_FIRMWARE_SIZE_BYTES / (1024 * 1024)} MiB streaming cap."
                    )
                )
            }

            val headerMetadata: FirmwareMetadata = FlashImageParser.parseHeaderOnly(source)
            val isPartBinAt0 = FlashImageParser.hasPartitionTableMagicAt(source, 0x0L)
            val hasPartMagicAtTableOffset = if (actualSize >= partitionTableCheckOffset + 32L) {
                FlashImageParser.hasPartitionTableMagicAt(source, partitionTableCheckOffset)
            } else {
                false
            }

            if (!headerMetadata.isValidEspImageHeader && !isPartBinAt0 && looksLikeDisguisedTextDocument(source)) {
                return@withContext Result.failure(
                    IllegalArgumentException("Rejected '$displayName': file content looks like HTML/JSON/XML/CSV text rather than a binary firmware image.")
                )
            }

            val suggestedChip = if (headerMetadata.isValidEspImageHeader && headerMetadata.chipId >= 0) {
                chipRegistry.findByImageChipId(headerMetadata.chipId)?.chipName
            } else {
                null
            }

            Result.success(
                InspectedFile(
                    uriString = uri.toString(),
                    displayName = displayName,
                    byteSize = actualSize,
                    sha256ShortHex = shaPrefixAndActualSize.first,
                    metadata = headerMetadata,
                    hasPartitionTableMagicAt0 = isPartBinAt0,
                    hasMergedPartitionMagicAt8000 = hasPartMagicAtTableOffset,
                    suggestedChipName = suggestedChip,
                    inspectionError = null
                )
            )
        } catch (e: Exception) {
            Result.success(
                InspectedFile(
                    uriString = uri.toString(),
                    displayName = displayName,
                    byteSize = reportedSize.coerceAtLeast(0L),
                    sha256ShortHex = null,
                    metadata = null,
                    hasPartitionTableMagicAt0 = false,
                    hasMergedPartitionMagicAt8000 = false,
                    suggestedChipName = null,
                    inspectionError = e.message ?: "Unable to read '$displayName'."
                )
            )
        }
    }

    private fun resolveDisplayName(uri: Uri): String {
        val resolver = context.contentResolver
        try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        } catch (_: RuntimeException) {
        }
        return uri.lastPathSegment?.takeIf { it.isNotBlank() } ?: ""
    }

    private fun resolveByteSize(uri: Uri): Long {
        if ("file".equals(uri.scheme, ignoreCase = true) && !uri.path.isNullOrBlank()) {
            val f = File(uri.path!!)
            if (f.exists()) return f.length()
        }
        val resolver = context.contentResolver
        try {
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && !cursor.isNull(idx)) {
                        val size = cursor.getLong(idx)
                        if (size >= 0L) return size
                    }
                }
            }
        } catch (_: RuntimeException) {
        }
        return -1L
    }

    private fun looksLikeDisguisedTextDocument(source: FirmwareSource): Boolean {
        val head = source.readRange(0L, 64)
        if (head.isEmpty()) return false
        val text = String(head, Charsets.UTF_8).trimStart().lowercase(Locale.US)
        return text.startsWith("<!doctype") ||
            text.startsWith("<html") ||
            text.startsWith("<?xml") ||
            text.startsWith("{") ||
            text.startsWith("[") ||
            text.startsWith("# name,")
    }

    private fun computeShortSha256Streaming(source: FirmwareSource): Pair<String?, Long> {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        var total = 0L
        val hardStreamCap = FlashConfig.DEFAULT_MAX_FIRMWARE_SIZE_BYTES + 1L
        source.openStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                digest.update(buf, 0, n)
                if (total > hardStreamCap) {
                    break
                }
            }
        }
        val hex = ByteUtils.toHex(digest.digest())
        return hex.take(12) to total
    }
}
