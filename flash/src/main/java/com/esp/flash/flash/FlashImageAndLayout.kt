package com.esp.flash.flash

import com.esp.flash.FlashErrorCode
import com.esp.flash.FlashException
import com.esp.flash.chips.ChipCapabilities
import com.esp.flash.chips.ChipRegistry
import com.esp.flash.image.FirmwareMetadata
import com.esp.flash.image.FirmwareSource
import com.esp.flash.util.ByteUtils
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale

class FlashSegment(
    val source: FirmwareSource,
    val flashOffset: Long,
    val imageType: ImageType = ImageType.RAW
) {
    enum class ImageType {
        MERGED,
        BOOTLOADER,
        PARTITION_TABLE,
        BOOT_APP0,
        APPLICATION,
        DATA,
        RAW
    }

    @Volatile
    private var measuredSizeBytes: Long = -1L

    fun setMeasuredSize(sizeBytes: Long) {
        if (sizeBytes >= 0L) {
            measuredSizeBytes = sizeBytes
        }
    }

    fun resolveSizeBytes(): Long {
        val measured = measuredSizeBytes
        if (measured >= 0L) return measured
        val direct = source.sizeBytes()
        if (direct >= 0L) {
            measuredSizeBytes = direct
            return direct
        }
        return -1L
    }
}

class FlashLayout(
    val segments: List<FlashSegment>,
    val targetChipHint: String? = null,
    val flashMode: FirmwareMetadata.FlashMode? = null,
    val flashFreq: FirmwareMetadata.FlashFreq? = null,
    val flashSize: FirmwareMetadata.FlashSize? = null,
    val partitionTableOffset: Long = 0x8000L
) {
    val totalByteSize: Long
        get() {
            var sum = 0L
            for (seg in segments) {
                val sz = seg.resolveSizeBytes().coerceAtLeast(0L)
                sum = try {
                    Math.addExact(sum, sz)
                } catch (_: ArithmeticException) {
                    return Long.MAX_VALUE
                }
            }
            return sum
        }

    @Throws(FlashException::class)
    fun validate(
        maxFirmwareSizeBytes: Long,
        ceilingCapacityBytes: Long = -1L,
        targetCap: ChipCapabilities? = null
    ) {
        if (segments.isEmpty()) {
            throw FlashException(
                FlashErrorCode.INVALID_ARGUMENT,
                "Flash layout contains no segments."
            )
        }

        if (targetCap != null && !targetCap.isSupportedByEngine) {
            throw FlashException(
                FlashErrorCode.UNSUPPORTED_CHIP,
                targetCap.unsupportedReason
                    ?: "${targetCap.chipName} is not supported by the current flash engine."
            )
        }

        val resolvedCap = targetCap ?: targetChipHint?.let { ChipRegistry.getDefault().findByName(it) }
        if (resolvedCap != null && !resolvedCap.isSupportedByEngine) {
            throw FlashException(
                FlashErrorCode.UNSUPPORTED_CHIP,
                resolvedCap.unsupportedReason
                    ?: "${resolvedCap.chipName} is not supported by the current flash engine."
            )
        }

        val ranges = mutableListOf<Triple<Long, Long, String>>()
        var runningTotal = 0L
        for (segment in segments) {
            val offset = segment.flashOffset
            val size = segment.resolveSizeBytes()

            if (offset < 0L) {
                throw FlashException(
                    FlashErrorCode.INVALID_ARGUMENT,
                    "Negative flash offset for '${segment.source.description}'."
                )
            }
            if ((offset % 4L) != 0L) {
                throw FlashException(
                    FlashErrorCode.INVALID_ARGUMENT,
                    "Flash offset 0x${offset.toString(16).uppercase(Locale.US)} must be 4-byte aligned."
                )
            }
            if (size <= 0L) {
                throw FlashException(
                    FlashErrorCode.INVALID_ARGUMENT,
                    "Segment '${segment.source.description}' has unknown or zero length ($size bytes)."
                )
            }
            if (size > maxFirmwareSizeBytes) {
                throw FlashException(
                    FlashErrorCode.INVALID_ARGUMENT,
                    "Segment '${segment.source.description}' ($size bytes) exceeds max limit ($maxFirmwareSizeBytes bytes)."
                )
            }
            if (runningTotal > Long.MAX_VALUE - size || runningTotal + size > maxFirmwareSizeBytes) {
                throw FlashException(
                    FlashErrorCode.INVALID_ARGUMENT,
                    "Combined firmware size exceeds max limit ($maxFirmwareSizeBytes bytes)."
                )
            }
            runningTotal += size

            if (offset > Long.MAX_VALUE - size) {
                throw FlashException(
                    FlashErrorCode.INVALID_ARGUMENT,
                    "Segment '${segment.source.description}' offset + size overflows 64-bit bounds."
                )
            }
            val endExclusive = offset + size
            if (endExclusive > 0xFFFFFFFFL) {
                throw FlashException(
                    FlashErrorCode.INVALID_ARGUMENT,
                    "Segment '${segment.source.description}' exceeds 32-bit flash address space."
                )
            }
            if (ceilingCapacityBytes > 0L && endExclusive > ceilingCapacityBytes) {
                throw FlashException(
                    FlashErrorCode.INVALID_ARGUMENT,
                    "Segment '${segment.source.description}' end 0x${endExclusive.toString(16).uppercase(Locale.US)} exceeds flash capacity."
                )
            }
            if (resolvedCap != null && resolvedCap.reservedLowAddressEnd > 0L &&
                offset < resolvedCap.reservedLowAddressEnd
            ) {
                throw FlashException(
                    FlashErrorCode.INVALID_ARGUMENT,
                    "${resolvedCap.chipName} reserves 0x0..0x${(resolvedCap.reservedLowAddressEnd - 1).toString(16).uppercase(Locale.US)} for key manager data; place bootloader at 0x${resolvedCap.reservedLowAddressEnd.toString(16).uppercase(Locale.US)} or higher."
                )
            }

            ranges += Triple(offset, endExclusive, segment.source.description)
        }

        val sorted = ranges.sortedBy { it.first }
        for (i in 0 until sorted.size - 1) {
            val cur = sorted[i]
            val next = sorted[i + 1]
            if (cur.second > next.first) {
                throw FlashException(
                    FlashErrorCode.INVALID_ARGUMENT,
                    "Overlap between '${cur.third}' [0x${cur.first.toString(16)}..0x${cur.second.toString(16)}) and '${next.third}' at 0x${next.first.toString(16)}."
                )
            }
        }
    }
}

object FlashImageParser {
    const val ESP_IMAGE_HEADER_MAGIC = 0xE9
    const val PARTITION_TABLE_MAGIC_BYTE0 = 0xAA
    const val PARTITION_TABLE_MAGIC_BYTE1 = 0x50
    const val SECURE_BOOT_V2_SIGNATURE_MAGIC = 0xE7
    const val ESP_IMAGE_HEADER_BYTES = 24

    data class BootloaderRegionInspection(
        val offsetInStream: Long,
        val metadata: FirmwareMetadata,
        val isSecureBootSignaturePresent: Boolean
    )

    @JvmStatic
    fun parseHeaderOnly(source: FirmwareSource): FirmwareMetadata = parseHeaderAt(source, 0L)

    @JvmStatic
    fun parseHeaderAt(source: FirmwareSource, offset: Long): FirmwareMetadata {
        val raw = source.readRange(offset, ESP_IMAGE_HEADER_BYTES)
        if (raw.size < ESP_IMAGE_HEADER_BYTES) {
            return FirmwareMetadata(
                isValidEspImageHeader = false,
                rawHeaderBytes = raw
            )
        }
        val magic = raw[0].toInt() and 0xFF
        if (magic != ESP_IMAGE_HEADER_MAGIC) {
            return FirmwareMetadata(
                isValidEspImageHeader = false,
                rawHeaderBytes = raw
            )
        }
        val segmentCount = raw[1].toInt() and 0xFF
        val flashMode = FirmwareMetadata.FlashMode.fromHeaderByte(raw[2].toInt() and 0xFF)
        val spiSpeedSize = raw[3].toInt() and 0xFF
        val flashFreq = FirmwareMetadata.FlashFreq.fromNibble(spiSpeedSize and 0x0F)
        val flashSize = FirmwareMetadata.FlashSize.fromHeaderNibble((spiSpeedSize ushr 4) and 0x0F)
        val entryAddress = ByteUtils.getIntLE(raw, 4).toLong() and 0xFFFFFFFFL
        val chipId = ByteUtils.getShortLE(raw, 12)
        val hashAppended = (raw[23].toInt() and 0xFF) == 1

        return FirmwareMetadata(
            isValidEspImageHeader = true,
            segmentCount = segmentCount,
            flashMode = flashMode,
            flashFreq = flashFreq,
            flashSize = flashSize,
            entryAddress = entryAddress,
            chipId = chipId,
            isHashAppended = hashAppended,
            rawHeaderBytes = raw
        )
    }

    @JvmStatic
    fun hasPartitionTableMagicAt(source: FirmwareSource, offset: Long): Boolean {
        val bytes = source.readRange(offset, 2)
        return bytes.size >= 2 &&
            (bytes[0].toInt() and 0xFF) == PARTITION_TABLE_MAGIC_BYTE0 &&
            (bytes[1].toInt() and 0xFF) == PARTITION_TABLE_MAGIC_BYTE1
    }

    @JvmStatic
    fun inspectBootloaderRegion(
        source: FirmwareSource,
        offsetInStream: Long = 0L
    ): BootloaderRegionInspection? {
        val meta = parseHeaderAt(source, offsetInStream)
        if (!meta.isValidEspImageHeader) return null

        val secureBootPresent = detectSecureBootV2Signature(source, offsetInStream, meta)
        return BootloaderRegionInspection(
            offsetInStream = offsetInStream,
            metadata = meta,
            isSecureBootSignaturePresent = secureBootPresent
        )
    }

    /**
     * Walks ESP image segments starting at [offsetInStream] (bounded 8-byte segment headers) to
     * locate the post-image checksum/hash boundary, then checks the 4096-byte aligned signature
     * sector for Secure Boot V2 block magic `0xE7 0x02`.
     */
    private fun detectSecureBootV2Signature(
        source: FirmwareSource,
        offsetInStream: Long,
        meta: FirmwareMetadata
    ): Boolean {
        val size = source.sizeBytes()
        if (offsetInStream < 0L || size <= offsetInStream + ESP_IMAGE_HEADER_BYTES) return false
        if (meta.segmentCount !in 0..MAX_ESP_IMAGE_SEGMENTS) return false

        var cursor = offsetInStream + ESP_IMAGE_HEADER_BYTES
        for (i in 0 until meta.segmentCount) {
            if (cursor > size - 8L) return false
            val segHdr = source.readRange(cursor, 8)
            if (segHdr.size < 8) return false
            val dataLen = ByteUtils.getIntLE(segHdr, 4).toLong() and 0xFFFFFFFFL
            if (dataLen > 32L * 1024L * 1024L) return false
            if (cursor > size - (8L + dataLen)) return false
            cursor += 8L + dataLen
        }
        // Align to 16 bytes for XOR checksum byte at the end of the image
        val checksumEnd = ((cursor + 16L) / 16L) * 16L
        val hashEnd = if (meta.isHashAppended) checksumEnd + 32L else checksumEnd
        // Secure Boot V2 signature block sits at the next 4096-byte boundary relative to offsetInStream
        val relEnd = hashEnd - offsetInStream
        val alignedSigRel = ((relEnd + 4095L) / 4096L) * 4096L
        val sigAbs = offsetInStream + alignedSigRel
        if (sigAbs >= 0L && sigAbs <= size - 2L) {
            val sigHeader = source.readRange(sigAbs, 2)
            if (sigHeader.size >= 2 &&
                (sigHeader[0].toInt() and 0xFF) == SECURE_BOOT_V2_SIGNATURE_MAGIC &&
                (sigHeader[1].toInt() and 0xFF) == 0x02
            ) {
                return true
            }
        }
        return false
    }

    /**
     * Streams [source] into a temporary file inside [cacheDir], patching the ESP bootloader header
     * bytes at [bootloaderOffsetInStream] (SPI mode/freq/size) and recalculating the appended
     * SHA-256 digest if present. Refuses header mutations on Secure Boot v2 signed images or
     * malformed/truncated segment chains instead of silently altering or ignoring settings.
     * Caller owns deleting the returned file.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(FlashException::class)
    fun createPatchedTempFile(
        source: FirmwareSource,
        bootloaderOffsetInStream: Long,
        targetMode: FirmwareMetadata.FlashMode?,
        targetFreq: FirmwareMetadata.FlashFreq?,
        targetSize: FirmwareMetadata.FlashSize?,
        cacheDir: File,
        forceRejectHeaderMutation: Boolean = false
    ): Pair<File, List<String>>? {
        if (targetMode == null && targetFreq == null && targetSize == null) return null
        val inspection = inspectBootloaderRegion(source, bootloaderOffsetInStream) ?: return null
        val meta = inspection.metadata
        if (meta.segmentCount !in 0..MAX_ESP_IMAGE_SEGMENTS) {
            throw FlashException(
                FlashErrorCode.IMAGE_PARSE_ERROR,
                "Malformed ESP image header at 0x${bootloaderOffsetInStream.toString(16)}: invalid segment count ${meta.segmentCount} (expected 0..$MAX_ESP_IMAGE_SEGMENTS)."
            )
        }

        val raw = meta.rawHeaderBytes
        if (raw.size < ESP_IMAGE_HEADER_BYTES) return null

        val oldMode = raw[2].toInt() and 0xFF
        val oldSpeedSize = raw[3].toInt() and 0xFF
        val oldFreq = oldSpeedSize and 0x0F
        val oldSize = (oldSpeedSize ushr 4) and 0x0F

        val newMode = targetMode?.headerByte ?: oldMode
        val newFreq = targetFreq?.nibble ?: oldFreq
        val newSize = targetSize?.headerNibble ?: oldSize
        val newSpeedSize = ((newSize and 0x0F) shl 4) or (newFreq and 0x0F)

        if (newMode == oldMode && newSpeedSize == oldSpeedSize) {
            return null
        }

        if (inspection.isSecureBootSignaturePresent) {
            throw FlashException(
                FlashErrorCode.SECURE_DOWNLOAD_RESTRICTED,
                "Refusing to modify SPI header on '${source.description}' because a Secure Boot v2 signature block is present; patching header bytes breaks the signature. Set Flash Mode/Freq/Size to Auto/Keep."
            )
        }
        if (forceRejectHeaderMutation) {
            throw FlashException(
                FlashErrorCode.SECURE_DOWNLOAD_RESTRICTED,
                "Refusing to modify SPI header on '${source.description}' because Secure Boot or Flash Encryption is enabled on the target chip. Set Flash Mode/Freq/Size to Auto/Keep."
            )
        }

        // Locate SHA-256 digest offset if hash_appended == 1
        var hashOffsetInStream = -1L
        if (meta.isHashAppended) {
            val totalSize = source.sizeBytes()
            var cursor = bootloaderOffsetInStream + ESP_IMAGE_HEADER_BYTES
            for (i in 0 until meta.segmentCount) {
                if (cursor > totalSize - 8L) {
                    throw FlashException(
                        FlashErrorCode.IMAGE_PARSE_ERROR,
                        "Image '${source.description}' sets hash_appended=1, but segment $i header is truncated at 0x${cursor.toString(16)}."
                    )
                }
                val segHdr = source.readRange(cursor, 8)
                if (segHdr.size < 8) {
                    throw FlashException(
                        FlashErrorCode.IMAGE_PARSE_ERROR,
                        "Image '${source.description}' segment $i header unreadable at 0x${cursor.toString(16)}."
                    )
                }
                val segLen = ByteUtils.getIntLE(segHdr, 4).toLong() and 0xFFFFFFFFL
                if (segLen > 32L * 1024L * 1024L || cursor > totalSize - (8L + segLen)) {
                    throw FlashException(
                        FlashErrorCode.IMAGE_PARSE_ERROR,
                        "Image '${source.description}' segment $i length ($segLen B) exceeds image bounds ($totalSize B)."
                    )
                }
                cursor += 8L + segLen
            }
            val checksumEnd = ((cursor + 16L) / 16L) * 16L
            if (checksumEnd > totalSize - 32L) {
                throw FlashException(
                    FlashErrorCode.IMAGE_PARSE_ERROR,
                    "Image '${source.description}' sets hash_appended=1, but lacks 32 trailing digest bytes after 0x${checksumEnd.toString(16)}."
                )
            }
            hashOffsetInStream = checksumEnd
        }

        val notes = mutableListOf<String>()
        if (newMode != oldMode) {
            notes += "SPI mode byte 0x${oldMode.toString(16)} -> 0x${newMode.toString(16)}"
        }
        if (newFreq != oldFreq) {
            notes += "SPI freq nibble 0x${oldFreq.toString(16)} -> 0x${newFreq.toString(16)}"
        }
        if (newSize != oldSize) {
            notes += "SPI size nibble 0x${oldSize.toString(16)} -> 0x${newSize.toString(16)}"
        }

        cacheDir.mkdirs()
        val tempFile = File.createTempFile("esp_hdr_patch_", ".bin", cacheDir)
        val canonicalWorkspace = cacheDir.canonicalFile
        val canonicalTemp = tempFile.canonicalFile
        if (canonicalTemp.parentFile != canonicalWorkspace) {
            tempFile.delete()
            throw SecurityException("Patched temp file escaped isolated workspace.")
        }
        var succeeded = false
        try {
            val digest = if (hashOffsetInStream >= 0L) MessageDigest.getInstance("SHA-256") else null
            val sourceSha = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(16 * 1024)
            var streamPos = 0L

            source.openStream().use { input ->
                FileOutputStream(tempFile).use { out ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n <= 0) break

                        sourceSha.update(buffer, 0, n)

                        // Patch bytes [bootloaderOffsetInStream + 2 .. +3] if within this chunk
                        for (relHdrByte in listOf(2L, 3L)) {
                            val absIdx = bootloaderOffsetInStream + relHdrByte
                            if (absIdx >= streamPos && absIdx < streamPos + n) {
                                val localIdx = (absIdx - streamPos).toInt()
                                buffer[localIdx] = if (relHdrByte == 2L) newMode.toByte() else newSpeedSize.toByte()
                            }
                        }

                        // Feed appended image SHA-256 over [bootloaderOffsetInStream .. hashOffsetInStream)
                        if (digest != null && hashOffsetInStream > bootloaderOffsetInStream) {
                            val hashStart = maxOf(streamPos, bootloaderOffsetInStream)
                            val hashEnd = minOf(streamPos + n, hashOffsetInStream)
                            if (hashEnd > hashStart) {
                                digest.update(
                                    buffer,
                                    (hashStart - streamPos).toInt(),
                                    (hashEnd - hashStart).toInt()
                                )
                            }
                        }

                        out.write(buffer, 0, n)
                        streamPos += n
                    }
                }
            }

            if (digest != null && hashOffsetInStream >= 0L) {
                val newHash = digest.digest()
                java.io.RandomAccessFile(tempFile, "rw").use { raf ->
                    raf.seek(hashOffsetInStream)
                    raf.write(newHash)
                }
                notes += "Appended SHA-256 recalculated"
            }

            val patchedSha = MessageDigest.getInstance("SHA-256")
            tempFile.inputStream().use { patchedIn ->
                while (true) {
                    val n = patchedIn.read(buffer)
                    if (n <= 0) break
                    patchedSha.update(buffer, 0, n)
                }
            }
            notes += "Source SHA-256: ${ByteUtils.toHex(sourceSha.digest())}"
            notes += "Patched SHA-256: ${ByteUtils.toHex(patchedSha.digest())}"

            succeeded = true
            return tempFile to notes
        } finally {
            if (!succeeded) {
                tempFile.delete()
            }
        }
    }

    const val MAX_ESP_IMAGE_SEGMENTS = 16
}
