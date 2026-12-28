package com.esp.flash.image

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import com.esp.flash.FlashErrorCode
import com.esp.flash.FlashException
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import kotlin.math.min

data class FirmwareMetadata(
    val isValidEspImageHeader: Boolean,
    val segmentCount: Int = 0,
    val flashMode: FlashMode? = null,
    val flashFreq: FlashFreq? = null,
    val flashSize: FlashSize? = null,
    val entryAddress: Long = 0L,
    val chipId: Int = -1,
    val isHashAppended: Boolean = false,
    val rawHeaderBytes: ByteArray = ByteArray(0)
) {
    enum class FlashMode(val headerByte: Int) {
        QIO(0),
        QOUT(1),
        DIO(2),
        DOUT(3);

        companion object {
            @JvmStatic
            fun fromHeaderByte(value: Int): FlashMode? =
                entries.firstOrNull { it.headerByte == (value and 0xFF) }

            @JvmStatic
            fun fromString(raw: String?): FlashMode? {
                val cleaned = raw?.trim()?.uppercase() ?: return null
                return entries.firstOrNull { it.name == cleaned }
            }
        }
    }

    enum class FlashFreq(val label: String, val nibble: Int) {
        FREQ_40M("40m", 0x0),
        FREQ_26M("26m", 0x1),
        FREQ_20M("20m", 0x2),
        FREQ_80M("80m", 0xF);

        companion object {
            @JvmStatic
            fun fromNibble(nibble: Int): FlashFreq? =
                entries.firstOrNull { it.nibble == (nibble and 0x0F) }

            @JvmStatic
            fun fromString(raw: String?): FlashFreq? {
                val cleaned = raw?.trim()?.lowercase() ?: return null
                return entries.firstOrNull {
                    it.label.equals(cleaned, ignoreCase = true) ||
                        it.name.equals(cleaned, ignoreCase = true)
                }
            }
        }
    }

    enum class FlashSize(val label: String, val bytes: Long, val headerNibble: Int) {
        SIZE_1MB("1MB", 1L * 1024L * 1024L, 0x0),
        SIZE_2MB("2MB", 2L * 1024L * 1024L, 0x1),
        SIZE_4MB("4MB", 4L * 1024L * 1024L, 0x2),
        SIZE_8MB("8MB", 8L * 1024L * 1024L, 0x3),
        SIZE_16MB("16MB", 16L * 1024L * 1024L, 0x4),
        SIZE_32MB("32MB", 32L * 1024L * 1024L, 0x5),
        SIZE_64MB("64MB", 64L * 1024L * 1024L, 0x6),
        SIZE_128MB("128MB", 128L * 1024L * 1024L, 0x7);

        companion object {
            @JvmStatic
            fun fromBytes(bytes: Long): FlashSize? =
                entries.firstOrNull { it.bytes == bytes }

            @JvmStatic
            fun fromHeaderNibble(nibble: Int): FlashSize? =
                entries.firstOrNull { it.headerNibble == (nibble and 0x0F) }

            @JvmStatic
            fun fromString(raw: String?): FlashSize? {
                val cleaned = raw?.trim() ?: return null
                return entries.firstOrNull {
                    it.label.equals(cleaned, ignoreCase = true) ||
                        it.name.equals(cleaned, ignoreCase = true)
                }
            }
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FirmwareMetadata) return false
        return isValidEspImageHeader == other.isValidEspImageHeader &&
            segmentCount == other.segmentCount &&
            flashMode == other.flashMode &&
            flashFreq == other.flashFreq &&
            flashSize == other.flashSize &&
            entryAddress == other.entryAddress &&
            chipId == other.chipId &&
            isHashAppended == other.isHashAppended &&
            rawHeaderBytes.contentEquals(other.rawHeaderBytes)
    }

    override fun hashCode(): Int {
        var result = isValidEspImageHeader.hashCode()
        result = 31 * result + segmentCount
        result = 31 * result + (flashMode?.hashCode() ?: 0)
        result = 31 * result + (flashFreq?.hashCode() ?: 0)
        result = 31 * result + (flashSize?.hashCode() ?: 0)
        result = 31 * result + entryAddress.hashCode()
        result = 31 * result + chipId
        result = 31 * result + isHashAppended.hashCode()
        result = 31 * result + rawHeaderBytes.contentHashCode()
        return result
    }
}

interface FirmwareSource {
    val description: String

    fun sizeBytes(): Long

    @Throws(IOException::class)
    fun openStream(): InputStream

    @Throws(IOException::class)
    fun readRange(offset: Long, length: Int): ByteArray {
        require(offset >= 0L) { "Negative read offset: $offset" }
        require(length in 0..MAX_BOUNDED_RANGE_BYTES) {
            "Range length $length exceeds bounded read cap ($MAX_BOUNDED_RANGE_BYTES bytes)."
        }
        if (length == 0) return ByteArray(0)
        openStream().use { input ->
            skipExact(input, offset)
            val buffer = ByteArray(length)
            var readTotal = 0
            while (readTotal < length) {
                val n = input.read(buffer, readTotal, length - readTotal)
                if (n <= 0) break
                readTotal += n
            }
            return if (readTotal == length) buffer else buffer.copyOf(readTotal)
        }
    }

    companion object {
        const val MAX_BOUNDED_RANGE_BYTES = 64 * 1024

        @JvmStatic
        fun fromBytes(bytes: ByteArray, description: String = "memory"): FirmwareSource {
            return ByteArrayFirmwareSource(bytes.copyOf(), description)
        }

        @JvmStatic
        fun fromFile(file: File): FirmwareSource {
            return FileFirmwareSource(file)
        }

        @JvmStatic
        fun fromUri(resolver: ContentResolver, uri: Uri, displayName: String? = null): FirmwareSource {
            return UriFirmwareSource(resolver, uri, displayName)
        }

        private fun skipExact(input: InputStream, offset: Long) {
            var remaining = offset
            val scratch = ByteArray(min(8192L, maxOf(1L, offset)).toInt())
            while (remaining > 0L) {
                val skipped = input.skip(remaining)
                if (skipped > 0L) {
                    remaining -= skipped
                } else {
                    val toRead = min(scratch.size.toLong(), remaining).toInt()
                    val n = input.read(scratch, 0, toRead)
                    if (n <= 0) break
                    remaining -= n
                }
            }
        }
    }
}

private class ByteArrayFirmwareSource(
    private val bytes: ByteArray,
    override val description: String
) : FirmwareSource {
    override fun sizeBytes(): Long = bytes.size.toLong()

    override fun openStream(): InputStream = ByteArrayInputStream(bytes)

    override fun readRange(offset: Long, length: Int): ByteArray {
        require(offset >= 0L) { "Negative read offset: $offset" }
        require(length in 0..FirmwareSource.MAX_BOUNDED_RANGE_BYTES) {
            "Range length $length exceeds bounded read cap."
        }
        if (offset >= bytes.size || length == 0) return ByteArray(0)
        val start = offset.toInt()
        val end = min(bytes.size, start + length)
        return bytes.copyOfRange(start, end)
    }
}

private class FileFirmwareSource(
    private val file: File
) : FirmwareSource {
    override val description: String = file.name

    override fun sizeBytes(): Long = if (file.exists() && file.isFile) file.length() else -1L

    override fun openStream(): InputStream {
        if (!file.exists() || !file.isFile) {
            throw FlashException(
                FlashErrorCode.IMAGE_PARSE_ERROR,
                "Firmware file '${file.name}' does not exist or cannot be read."
            )
        }
        return FileInputStream(file)
    }

    override fun readRange(offset: Long, length: Int): ByteArray {
        require(offset >= 0L) { "Negative read offset: $offset" }
        require(length in 0..FirmwareSource.MAX_BOUNDED_RANGE_BYTES) {
            "Range length $length exceeds bounded read cap."
        }
        if (length == 0 || !file.exists() || !file.isFile) return ByteArray(0)
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            if (offset >= len) return ByteArray(0)
            raf.seek(offset)
            val available = min(length.toLong(), len - offset).toInt()
            val out = ByteArray(available)
            var total = 0
            while (total < available) {
                val n = raf.read(out, total, available - total)
                if (n <= 0) break
                total += n
            }
            return if (total == available) out else out.copyOf(total)
        }
    }
}

private class UriFirmwareSource(
    private val resolver: ContentResolver,
    private val uri: Uri,
    displayName: String?
) : FirmwareSource {
    override val description: String = displayName ?: uri.lastPathSegment ?: "firmware.bin"

    override fun sizeBytes(): Long {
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
        try {
            resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                if (afd.length >= 0L) return afd.length
            }
        } catch (_: Exception) {
        }
        return -1L
    }

    override fun openStream(): InputStream {
        return resolver.openInputStream(uri)
            ?: throw FlashException(
                FlashErrorCode.IMAGE_PARSE_ERROR,
                "Unable to open stream for '$description'."
            )
    }
}
