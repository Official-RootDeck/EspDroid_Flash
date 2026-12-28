package com.esp.flash.partition

import com.esp.flash.FlashErrorCode
import com.esp.flash.FlashException
import com.esp.flash.flash.FlashSegment
import com.esp.flash.image.FirmwareSource
import com.esp.flash.util.ByteUtils
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

data class PartitionEntry(
    val name: String,
    val type: Int,
    val subtype: Int,
    val offset: Long,
    val size: Long,
    val flags: Int = 0
) {
    val endOffsetExclusive: Long
        get() = try {
            Math.addExact(offset, size)
        } catch (_: ArithmeticException) {
            Long.MAX_VALUE
        }
}

data class PartitionTable(
    val entries: List<PartitionEntry>,
    val tableOffset: Long = DEFAULT_PARTITION_TABLE_OFFSET.toLong()
) {
    @Throws(FlashException::class)
    fun validateAgainstFlashCapacity(capacityBytes: Long) {
        if (capacityBytes <= 0L) return
        if (tableOffset < 0L || tableOffset > Long.MAX_VALUE - TABLE_BINARY_SIZE || tableOffset + TABLE_BINARY_SIZE > capacityBytes) {
            throw FlashException(
                FlashErrorCode.PARTITION_PARSE_ERROR,
                "Partition table at 0x${tableOffset.toString(16)} exceeds flash capacity ($capacityBytes bytes)."
            )
        }
        for (entry in entries) {
            if (entry.offset < 0L || entry.size < 0L || entry.offset > Long.MAX_VALUE - entry.size || entry.endOffsetExclusive > capacityBytes) {
                throw FlashException(
                    FlashErrorCode.PARTITION_PARSE_ERROR,
                    "Partition '${entry.name}' ends past ${capacityBytes / (1024 * 1024)} MB flash capacity."
                )
            }
        }
    }

    companion object {
        const val DEFAULT_PARTITION_TABLE_OFFSET = 0x8000
        const val TABLE_BINARY_SIZE = 0xC00 // 3072 bytes
        const val ENTRY_SIZE = 32
        const val MAX_ENTRIES = 95 // (3072 - 32 MD5/terminator) / 32 = 95
        const val MIN_APP_ALIGNMENT = 0x10000L // 64 KiB
        const val MIN_DATA_ALIGNMENT = 0x1000L // 4 KiB

        @JvmStatic
        fun isErasedHeaderBytes(bytes: ByteArray): Boolean =
            bytes.size >= 4 &&
                bytes[0] == 0xFF.toByte() &&
                bytes[1] == 0xFF.toByte() &&
                bytes[2] == 0xFF.toByte() &&
                bytes[3] == 0xFF.toByte()
    }
}

object PartitionCsvParser {

    private val TYPE_MAP = mapOf(
        "app" to 0x00,
        "data" to 0x01
    )

    private val APP_SUBTYPE_MAP = buildMap {
        put("factory", 0x00)
        for (i in 0..15) {
            put("ota_$i", 0x10 + i)
        }
        put("test", 0x20)
    }

    private val DATA_SUBTYPE_MAP = mapOf(
        "ota" to 0x00,
        "phy" to 0x01,
        "nvs" to 0x02,
        "coredump" to 0x03,
        "nvs_keys" to 0x04,
        "efuse" to 0x05,
        "undefined" to 0x06,
        "esphttpd" to 0x80,
        "fat" to 0x81,
        "spiffs" to 0x82,
        "littlefs" to 0x83,
        "bootloader" to 0x80,
        "partition_table" to 0x81
    )

    @Throws(FlashException::class)
    fun parse(
        csvText: String,
        tableOffset: Long = PartitionTable.DEFAULT_PARTITION_TABLE_OFFSET.toLong()
    ): PartitionTable {
        if (tableOffset < 0L || tableOffset > 0xFFFFFFFFL - 0x1000L || (tableOffset % 0x1000L) != 0L) {
            throw FlashException(
                FlashErrorCode.PARTITION_PARSE_ERROR,
                "Partition table offset 0x${tableOffset.toString(16)} must be valid and 4 KiB aligned."
            )
        }

        val lines = csvText.lineSequence().toList()
        val entries = mutableListOf<PartitionEntry>()
        var nextAutoOffset = tableOffset + 0x1000L

        lines.forEachIndexed { zeroIdx, rawLine ->
            val lineNum = zeroIdx + 1
            val stripped = rawLine.substringBefore('#').trim()
            if (stripped.isEmpty()) return@forEachIndexed

            val fields = stripped.split(',').map { it.trim() }
            if (fields.size < 5) {
                throw FlashException(
                    FlashErrorCode.PARTITION_PARSE_ERROR,
                    "Line $lineNum: expected at least 5 CSV columns (Name, Type, SubType, Offset, Size)."
                )
            }

            val name = fields[0]
            if (name.isEmpty()) {
                throw FlashException(
                    FlashErrorCode.PARTITION_PARSE_ERROR,
                    "Line $lineNum: partition name cannot be empty."
                )
            }
            if (name.toByteArray(StandardCharsets.UTF_8).size > 16) {
                throw FlashException(
                    FlashErrorCode.PARTITION_PARSE_ERROR,
                    "Line $lineNum: partition name '$name' exceeds 16 bytes."
                )
            }
            if (entries.any { it.name == name }) {
                throw FlashException(
                    FlashErrorCode.PARTITION_PARSE_ERROR,
                    "Line $lineNum: duplicate partition name '$name'."
                )
            }

            val type = parseType(fields[1], lineNum)
            val subtype = parseSubtype(type, fields[2], lineNum)
            val alignment = if (type == 0x00) {
                PartitionTable.MIN_APP_ALIGNMENT
            } else {
                PartitionTable.MIN_DATA_ALIGNMENT
            }

            val offset = if (fields[3].isBlank()) {
                alignUp(nextAutoOffset, alignment, lineNum)
            } else {
                parseSizeOrAddress(fields[3], lineNum, "offset")
            }

            val size = parseSizeOrAddress(fields[4], lineNum, "size")
            if (size <= 0L) {
                throw FlashException(
                    FlashErrorCode.PARTITION_PARSE_ERROR,
                    "Line $lineNum: partition '$name' size must be > 0."
                )
            }
            if (offset < 0L || offset > 0x1_0000_0000L || size > 0x1_0000_0000L - offset) {
                throw FlashException(
                    FlashErrorCode.PARTITION_PARSE_ERROR,
                    "Line $lineNum: partition '$name' offset/size overflows 32-bit flash address space."
                )
            }
            if ((offset % 4L) != 0L || (size % 4L) != 0L) {
                throw FlashException(
                    FlashErrorCode.PARTITION_PARSE_ERROR,
                    "Line $lineNum: partition '$name' offset and size must be 4-byte aligned."
                )
            }
            if (type == 0x00 && (offset % PartitionTable.MIN_APP_ALIGNMENT) != 0L) {
                throw FlashException(
                    FlashErrorCode.PARTITION_PARSE_ERROR,
                    "Line $lineNum: app partition '$name' offset 0x${offset.toString(16)} must be 64 KiB aligned."
                )
            }

            val flags = if (fields.size >= 6 && fields[5].isNotBlank()) {
                parseFlags(fields[5], lineNum)
            } else {
                0
            }

            val entry = PartitionEntry(
                name = name,
                type = type,
                subtype = subtype,
                offset = offset,
                size = size,
                flags = flags
            )
            entries += entry
            nextAutoOffset = maxOf(nextAutoOffset, entry.endOffsetExclusive)
        }

        if (entries.isEmpty()) {
            throw FlashException(
                FlashErrorCode.PARTITION_PARSE_ERROR,
                "Partition CSV defines no partition entries."
            )
        }
        if (entries.size > PartitionTable.MAX_ENTRIES) {
            throw FlashException(
                FlashErrorCode.PARTITION_PARSE_ERROR,
                "Partition table contains ${entries.size} entries, exceeding maximum ${PartitionTable.MAX_ENTRIES}."
            )
        }

        // Validate table region collision & pairwise overlaps
        val tableEnd = tableOffset + 0x1000L
        val sorted = entries.sortedBy { it.offset }
        for (i in sorted.indices) {
            val e = sorted[i]
            if (e.offset < tableEnd && e.endOffsetExclusive > tableOffset) {
                throw FlashException(
                    FlashErrorCode.PARTITION_PARSE_ERROR,
                    "Partition '${e.name}' [0x${e.offset.toString(16)}..0x${e.endOffsetExclusive.toString(16)}) overlaps partition table sector at 0x${tableOffset.toString(16)}."
                )
            }
            if (i + 1 < sorted.size) {
                val next = sorted[i + 1]
                if (e.endOffsetExclusive > next.offset) {
                    throw FlashException(
                        FlashErrorCode.PARTITION_PARSE_ERROR,
                        "Partition '${e.name}' overlaps '${next.name}' at 0x${next.offset.toString(16)}."
                    )
                }
            }
        }

        return PartitionTable(entries = entries, tableOffset = tableOffset)
    }

    private fun parseType(raw: String, lineNum: Int): Int {
        val lower = raw.trim().lowercase(Locale.US)
        TYPE_MAP[lower]?.let { return it }
        val parsed = parseIntValue(lower)
        if (parsed == null || parsed !in 0..0xFE) {
            throw FlashException(
                FlashErrorCode.PARTITION_PARSE_ERROR,
                "Line $lineNum: invalid partition type '$raw'."
            )
        }
        return parsed
    }

    private fun parseSubtype(type: Int, raw: String, lineNum: Int): Int {
        val lower = raw.trim().lowercase(Locale.US)
        if (type == 0x00) {
            APP_SUBTYPE_MAP[lower]?.let { return it }
        } else if (type == 0x01) {
            DATA_SUBTYPE_MAP[lower]?.let { return it }
        }
        val parsed = parseIntValue(lower)
        if (parsed == null || parsed !in 0..0xFF) {
            throw FlashException(
                FlashErrorCode.PARTITION_PARSE_ERROR,
                "Line $lineNum: invalid partition subtype '$raw' for type $type."
            )
        }
        return parsed
    }

    private fun parseFlags(raw: String, lineNum: Int): Int {
        var acc = 0
        for (token in raw.split(':', '|', '+').map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }) {
            when (token) {
                "encrypted" -> acc = acc or 0x01
                "readonly" -> acc = acc or 0x02
                else -> {
                    val v = parseIntValue(token)
                    if (v == null || v < 0) {
                        throw FlashException(
                            FlashErrorCode.PARTITION_PARSE_ERROR,
                            "Line $lineNum: unknown partition flag '$token'."
                        )
                    }
                    acc = acc or v
                }
            }
        }
        return acc
    }

    private fun parseIntValue(token: String): Int? {
        return try {
            if (token.startsWith("0x", ignoreCase = true)) {
                token.substring(2).toInt(16)
            } else {
                token.toInt(10)
            }
        } catch (_: NumberFormatException) {
            null
        }
    }

    private fun parseSizeOrAddress(raw: String, lineNum: Int, fieldName: String): Long {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            throw FlashException(
                FlashErrorCode.PARTITION_PARSE_ERROR,
                "Line $lineNum: missing partition $fieldName."
            )
        }
        val lastChar = trimmed.last().uppercaseChar()
        val multiplier = when (lastChar) {
            'K' -> 1024L
            'M' -> 1024L * 1024L
            else -> 1L
        }
        val numericPart = if (multiplier > 1L) trimmed.dropLast(1).trim() else trimmed
        val baseValue = try {
            if (numericPart.startsWith("0x", ignoreCase = true)) {
                numericPart.substring(2).toLong(16)
            } else {
                numericPart.toLong(10)
            }
        } catch (_: NumberFormatException) {
            throw FlashException(
                FlashErrorCode.PARTITION_PARSE_ERROR,
                "Line $lineNum: invalid $fieldName '$raw'."
            )
        }
        if (baseValue < 0L) {
            throw FlashException(
                FlashErrorCode.PARTITION_PARSE_ERROR,
                "Line $lineNum: negative $fieldName '$raw' is invalid."
            )
        }
        return try {
            Math.multiplyExact(baseValue, multiplier)
        } catch (_: ArithmeticException) {
            throw FlashException(
                FlashErrorCode.PARTITION_PARSE_ERROR,
                "Line $lineNum: $fieldName '$raw' overflows 64-bit bounds."
            )
        }
    }

    private fun alignUp(value: Long, alignment: Long, lineNum: Int): Long {
        val rem = value % alignment
        if (rem == 0L) return value
        val delta = alignment - rem
        if (value > Long.MAX_VALUE - delta) {
            throw FlashException(
                FlashErrorCode.PARTITION_PARSE_ERROR,
                "Line $lineNum: aligned partition offset overflows 64-bit bounds."
            )
        }
        return value + delta
    }
}

object PartitionTableCompiler {

    data class CompiledPartitionTable(
        val table: PartitionTable,
        val binaryData: ByteArray,
        val md5Hex: String
    ) {
        val sizeBytes: Int get() = binaryData.size

        fun toFlashSegment(label: String = "partition-table.bin"): FlashSegment {
            val source = FirmwareSource.fromBytes(binaryData, label)
            val seg = FlashSegment(source, table.tableOffset, FlashSegment.ImageType.PARTITION_TABLE)
            seg.setMeasuredSize(binaryData.size.toLong())
            return seg
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CompiledPartitionTable) return false
            return table == other.table && md5Hex == other.md5Hex && binaryData.contentEquals(other.binaryData)
        }

        override fun hashCode(): Int {
            var result = table.hashCode()
            result = 31 * result + binaryData.contentHashCode()
            result = 31 * result + md5Hex.hashCode()
            return result
        }
    }

    @JvmStatic
    @Throws(FlashException::class)
    fun compile(table: PartitionTable): CompiledPartitionTable {
        if (table.entries.isEmpty()) {
            throw FlashException(FlashErrorCode.PARTITION_PARSE_ERROR, "Cannot compile empty partition table.")
        }
        if (table.entries.size > PartitionTable.MAX_ENTRIES) {
            throw FlashException(
                FlashErrorCode.PARTITION_PARSE_ERROR,
                "Too many partition entries (${table.entries.size}); max is ${PartitionTable.MAX_ENTRIES}."
            )
        }

        val out = ByteArray(PartitionTable.TABLE_BINARY_SIZE) { 0xFF.toByte() }
        var pos = 0

        for (entry in table.entries) {
            // Magic 0xAA 0x50 (little-endian 0x50AA)
            out[pos] = 0xAA.toByte()
            out[pos + 1] = 0x50.toByte()
            out[pos + 2] = (entry.type and 0xFF).toByte()
            out[pos + 3] = (entry.subtype and 0xFF).toByte()
            ByteUtils.putIntLE(out, pos + 4, (entry.offset and 0xFFFFFFFFL).toInt())
            ByteUtils.putIntLE(out, pos + 8, (entry.size and 0xFFFFFFFFL).toInt())

            // Zero-padded 16-byte label (gen_esp32part.py packs 16s with \x00)
            for (i in 0 until 16) {
                out[pos + 12 + i] = 0
            }
            val nameBytes = entry.name.toByteArray(StandardCharsets.UTF_8)
            val copyLen = minOf(nameBytes.size, 16)
            System.arraycopy(nameBytes, 0, out, pos + 12, copyLen)

            ByteUtils.putIntLE(out, pos + 28, entry.flags)
            pos += PartitionTable.ENTRY_SIZE
        }

        // Compute MD5 over serialized entries [0 until pos)
        val digest = MessageDigest.getInstance("MD5")
        digest.update(out, 0, pos)
        val md5Bytes = digest.digest()

        // Append MD5 entry: 0xEB 0xEB + 14 * 0xFF + 16-byte MD5
        out[pos] = 0xEB.toByte()
        out[pos + 1] = 0xEB.toByte()
        for (i in 2 until 16) {
            out[pos + i] = 0xFF.toByte()
        }
        System.arraycopy(md5Bytes, 0, out, pos + 16, 16)

        return CompiledPartitionTable(
            table = table,
            binaryData = out,
            md5Hex = ByteUtils.toHex(md5Bytes)
        )
    }
}
