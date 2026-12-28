package com.esp.flash.protocol

import com.esp.flash.FlashConfig
import com.esp.flash.FlashErrorCode
import com.esp.flash.FlashException
import com.esp.flash.RecoveryAdvice
import com.esp.flash.RecoveryStep
import com.esp.flash.chips.ChipCapabilities
import com.esp.flash.chips.ChipInfo
import com.esp.flash.chips.ChipRegistry
import com.esp.flash.stubs.StubAssetLoader
import com.esp.flash.stubs.StubBinary
import com.esp.flash.usb.AndroidUsbManager
import com.esp.flash.usb.BridgeType
import com.esp.flash.usb.SerialTransport
import com.esp.flash.usb.SerialTransportFailureException
import com.esp.flash.util.ByteUtils
import com.esp.flash.util.FlashLogger
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

enum class ProtocolMode {
    ROM_ONLY,
    RAM_STUB
}

object EspCommand {
    const val DIRECTION_REQUEST = 0x00
    const val DIRECTION_RESPONSE = 0x01

    const val FLASH_BEGIN = 0x02
    const val FLASH_DATA = 0x03
    const val FLASH_END = 0x04
    const val MEM_BEGIN = 0x05
    const val MEM_END = 0x06
    const val MEM_DATA = 0x07
    const val SYNC = 0x08
    const val WRITE_REG = 0x09
    const val READ_REG = 0x0A
    const val SPI_SET_PARAMS = 0x0B
    const val SPI_ATTACH = 0x0D
    const val READ_FLASH_ROM = 0x0E
    const val CHANGE_BAUDRATE = 0x0F
    const val FLASH_DEFL_BEGIN = 0x10
    const val FLASH_DEFL_DATA = 0x11
    const val FLASH_DEFL_END = 0x12
    const val SPI_FLASH_MD5 = 0x13
    const val GET_SECURITY_INFO = 0x14
    const val ERASE_FLASH = 0xD0
    const val ERASE_REGION = 0xD1
    const val READ_FLASH_STUB = 0xD2
}

object SlipCodec {
    const val END = 0xC0
    const val ESC = 0xDB
    const val ESC_END = 0xDC
    const val ESC_ESC = 0xDD

    @JvmStatic
    fun encodePacket(payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(payload.size + 16)
        out.write(END)
        for (b in payload) {
            when (val u = b.toInt() and 0xFF) {
                END -> {
                    out.write(ESC)
                    out.write(ESC_END)
                }
                ESC -> {
                    out.write(ESC)
                    out.write(ESC_ESC)
                }
                else -> out.write(u)
            }
        }
        out.write(END)
        return out.toByteArray()
    }

    @JvmStatic
    @Throws(FlashException::class)
    fun readPacket(
        transport: SerialTransport,
        timeoutMs: Int,
        isCancelled: () -> Boolean,
        maxPacketBytes: Int = DEFAULT_MAX_PACKET_BYTES
    ): ByteArray {
        return SlipStreamReader(maxPacketBytes).readPacket(transport, timeoutMs, isCancelled)
    }

    const val DEFAULT_MAX_PACKET_BYTES = 64 * 1024
}

/**
 * Stateful SLIP frame decoder backed by a single transport read buffer so coalesced
 * back-to-back frames or frames split across arbitrary chunk boundaries never drop trailing
 * or partial bytes between calls.
 */
class SlipStreamReader(
    private val maxPacketBytes: Int = SlipCodec.DEFAULT_MAX_PACKET_BYTES
) {
    private val readBuf = ByteArray(1024)
    private var bufPos = 0
    private var bufLimit = 0
    private val packet = ByteArrayOutputStream(256)
    private var started = false
    private var escaping = false

    fun reset() {
        bufPos = 0
        bufLimit = 0
        packet.reset()
        started = false
        escaping = false
    }

    @Throws(FlashException::class)
    fun readPacket(
        transport: SerialTransport,
        timeoutMs: Int,
        isCancelled: () -> Boolean
    ): ByteArray {
        val deadline = System.currentTimeMillis() + timeoutMs.toLong()

        while (true) {
            if (isCancelled()) {
                throw FlashException(FlashErrorCode.CANCELLED, "Operation cancelled while reading SLIP frame.")
            }

            while (bufPos < bufLimit) {
                if (isCancelled()) {
                    throw FlashException(FlashErrorCode.CANCELLED, "Operation cancelled while reading SLIP frame.")
                }
                val u = readBuf[bufPos++].toInt() and 0xFF
                if (!started) {
                    if (u == SlipCodec.END) {
                        started = true
                        packet.reset()
                        escaping = false
                    }
                    continue
                }
                if (u == SlipCodec.END) {
                    escaping = false
                    if (packet.size() > 0) {
                        val completed = packet.toByteArray()
                        packet.reset()
                        started = false
                        return completed
                    }
                    // Extra leading 0xC0 delimiter — stay in started state waiting for frame payload
                    continue
                }
                if (escaping) {
                    escaping = false
                    when (u) {
                        SlipCodec.ESC_END -> packet.write(SlipCodec.END)
                        SlipCodec.ESC_ESC -> packet.write(SlipCodec.ESC)
                        else -> {
                            packet.reset()
                            started = false
                            throw FlashException(
                                FlashErrorCode.PACKET_CORRUPTION,
                                "Invalid SLIP escape byte 0x${u.toString(16)}."
                            )
                        }
                    }
                } else if (u == SlipCodec.ESC) {
                    escaping = true
                } else {
                    packet.write(u)
                }
                if (packet.size() > maxPacketBytes) {
                    packet.reset()
                    started = false
                    escaping = false
                    throw FlashException(
                        FlashErrorCode.PACKET_CORRUPTION,
                        "SLIP frame exceeded safety ceiling ($maxPacketBytes bytes)."
                    )
                }
            }

            bufPos = 0
            bufLimit = 0

            val remaining = (deadline - System.currentTimeMillis()).toInt()
            if (remaining <= 0) {
                throw FlashException(
                    FlashErrorCode.TRANSFER_TIMEOUT,
                    "Timed out after ${timeoutMs}ms waiting for ESP SLIP response."
                )
            }

            val n = try {
                transport.read(readBuf, minOf(remaining, 100))
            } catch (e: SerialTransportFailureException) {
                throw FlashException(
                    e.errorCode,
                    e.message ?: "Serial read failed: ${e.errorCode.name}",
                    e
                )
            } catch (e: IOException) {
                throw FlashException(
                    FlashErrorCode.USB_DISCONNECTED,
                    "Serial read failed: ${e.message}",
                    e
                )
            }
            if (n < 0) {
                throw FlashException(
                    FlashErrorCode.USB_DISCONNECTED,
                    "Serial transport closed (EOF) while reading SLIP frame."
                )
            }
            if (n == 0) continue
            bufLimit = minOf(n, readBuf.size)
        }
    }
}

data class EspResponse(
    val command: Int,
    val value: Long,
    val data: ByteArray,
    val failed: Boolean,
    val statusError: Int
)

interface EspProtocolHandler {
    val mode: ProtocolMode
    val statusBytesLength: Int

    @Throws(FlashException::class)
    fun attachSpiFlash(session: EspProtocolSession, spiConfig: Int = 0)

    @Throws(FlashException::class)
    fun flashBegin(
        session: EspProtocolSession,
        capabilities: ChipCapabilities,
        offset: Long,
        uncompressedSize: Long,
        blockSize: Int,
        blockCount: Int,
        useCompression: Boolean
    ): Boolean

    @Throws(FlashException::class)
    fun flashBlock(
        session: EspProtocolSession,
        sequence: Int,
        blockData: ByteArray,
        compressed: Boolean
    )

    @Throws(FlashException::class)
    fun flashEnd(
        session: EspProtocolSession,
        stayInLoader: Boolean,
        compressed: Boolean
    )

    @Throws(FlashException::class)
    fun eraseFlash(
        session: EspProtocolSession,
        flashSizeBytes: Long = DEFAULT_ERASE_FLASH_SIZE_BYTES
    )

    @Throws(FlashException::class)
    fun eraseRegion(session: EspProtocolSession, offset: Long, size: Long)

    @Throws(FlashException::class)
    fun computeFlashMd5(session: EspProtocolSession, address: Long, size: Long): String

    @Throws(FlashException::class)
    fun readFlash(
        session: EspProtocolSession,
        address: Long,
        size: Long,
        onChunk: (chunk: ByteArray, length: Int, totalRead: Long, totalSize: Long) -> Unit
    )

    fun supports32BitAddressing(): Boolean
    fun supportsCompression(capabilities: ChipCapabilities): Boolean
    fun supportsFlashMd5(capabilities: ChipCapabilities): Boolean
    fun supportsReadFlash(capabilities: ChipCapabilities): Boolean
    fun maxMd5SizeBytes(capabilities: ChipCapabilities): Long

    companion object {
        const val DEFAULT_ERASE_FLASH_SIZE_BYTES = 4L * 1024L * 1024L
        private const val MIN_FULL_ERASE_TIMEOUT_MS = 25_000L
        private const val MAX_FULL_ERASE_TIMEOUT_MS = 240_000L
        private const val MIN_REGION_ERASE_TIMEOUT_MS = 15_000L
        private const val MAX_REGION_ERASE_TIMEOUT_MS = 180_000L

        @JvmStatic
        fun computeFullEraseTimeoutMs(flashSizeBytes: Long): Int {
            val safeBytes = if (flashSizeBytes > 0L) flashSizeBytes else DEFAULT_ERASE_FLASH_SIZE_BYTES
            val megabytes = (safeBytes + (1024L * 1024L - 1L)) / (1024L * 1024L)
            return (15_000L + megabytes * 7_500L)
                .coerceIn(MIN_FULL_ERASE_TIMEOUT_MS, MAX_FULL_ERASE_TIMEOUT_MS)
                .toInt()
        }

        @JvmStatic
        fun computeRegionEraseTimeoutMs(regionSizeBytes: Long): Int {
            val safeBytes = regionSizeBytes.coerceAtLeast(4096L)
            val blocks64k = (safeBytes + 65535L) / 65536L
            return (10_000L + blocks64k * 450L)
                .coerceIn(MIN_REGION_ERASE_TIMEOUT_MS, MAX_REGION_ERASE_TIMEOUT_MS)
                .toInt()
        }
    }
}

class RomProtocolHandler(
    private val isEsp8266: Boolean = false,
    private val chipName: String = ""
) : EspProtocolHandler {
    override val mode: ProtocolMode = ProtocolMode.ROM_ONLY
    override val statusBytesLength: Int
        get() = if (isEsp8266) 2 else 4

    override fun supports32BitAddressing(): Boolean = false

    // Classic ESP32 and ESP8266 ROM bootloaders do not implement FLASH_DEFL_BEGIN/DATA/END.
    override fun supportsCompression(capabilities: ChipCapabilities): Boolean =
        capabilities.chipName != "ESP8266" && capabilities.chipName != "ESP32"

    // Classic ESP32 and ESP8266 ROM bootloaders do not implement SPI_FLASH_MD5 (0x13).
    override fun supportsFlashMd5(capabilities: ChipCapabilities): Boolean =
        !isEsp8266 && capabilities.chipName != "ESP8266" && capabilities.chipName != "ESP32"

    // ESP32+ ROMs implement READ_FLASH_SLOW (0x0E); ESP8266 ROM requires stub for flash reads.
    override fun supportsReadFlash(capabilities: ChipCapabilities): Boolean =
        !isEsp8266 && capabilities.chipName != "ESP8266"

    override fun maxMd5SizeBytes(capabilities: ChipCapabilities): Long = ROM_MAX_ADDRESS_BYTES

    override fun attachSpiFlash(session: EspProtocolSession, spiConfig: Int) {
        // ROM SPI_ATTACH strictly requires 8 bytes: 4B spi_config + 4B zero placeholder
        val payload = ByteArray(8)
        ByteUtils.putIntLE(payload, 0, spiConfig)
        ByteUtils.putIntLE(payload, 4, 0)
        session.sendCommandChecked(EspCommand.SPI_ATTACH, payload, timeoutMs = 3000)
    }

    override fun flashBegin(
        session: EspProtocolSession,
        capabilities: ChipCapabilities,
        offset: Long,
        uncompressedSize: Long,
        blockSize: Int,
        blockCount: Int,
        useCompression: Boolean
    ): Boolean {
        if (offset < 0L || uncompressedSize < 0L || offset > ROM_MAX_ADDRESS_BYTES || uncompressedSize > ROM_MAX_ADDRESS_BYTES - offset) {
            throw FlashException(
                FlashErrorCode.UNSUPPORTED_CAPABILITY,
                "ROM bootloader is limited to 24-bit (< 16 MB) flash addressing; enable RAM stub for offsets >= 16 MB."
            )
        }
        val useDeflate = useCompression && supportsCompression(capabilities)
        val cmd = if (useDeflate) EspCommand.FLASH_DEFL_BEGIN else EspCommand.FLASH_BEGIN

        // Non-ESP8266 ROM erases on 4 KB sector granularity; rounding to 64 KB blocks risks wiping adjacent partitions.
        val sectors = ((uncompressedSize + SECTOR_SIZE - 1L) / SECTOR_SIZE).toInt()
        val eraseSize = if (isEsp8266) {
            computeEsp8266RomEraseSize(offset, sectors)
        } else {
            ((uncompressedSize + SECTOR_SIZE - 1L) / SECTOR_SIZE) * SECTOR_SIZE
        }

        val includeEncryptionField = capabilities.encryptionInBeginFlashCmd
        val payload = ByteArray(if (includeEncryptionField) 20 else 16)
        ByteUtils.putIntLE(payload, 0, eraseSize.toInt())
        ByteUtils.putIntLE(payload, 4, blockCount)
        ByteUtils.putIntLE(payload, 8, blockSize)
        ByteUtils.putIntLE(payload, 12, offset.toInt())
        if (includeEncryptionField) {
            ByteUtils.putIntLE(payload, 16, 0)
        }
        // Larger scaled timeout because ROM erases flash synchronously in FLASH_BEGIN
        val timeoutMs = EspProtocolHandler.computeRegionEraseTimeoutMs(eraseSize).coerceAtLeast(25_000)
        session.sendCommandChecked(cmd, payload, timeoutMs = timeoutMs)
        return useDeflate
    }

    override fun flashBlock(
        session: EspProtocolSession,
        sequence: Int,
        blockData: ByteArray,
        compressed: Boolean
    ) {
        val cmd = if (compressed) EspCommand.FLASH_DEFL_DATA else EspCommand.FLASH_DATA
        val payload = ByteArray(16 + blockData.size)
        ByteUtils.putIntLE(payload, 0, blockData.size)
        ByteUtils.putIntLE(payload, 4, sequence)
        ByteUtils.putIntLE(payload, 8, 0)
        ByteUtils.putIntLE(payload, 12, 0)
        System.arraycopy(blockData, 0, payload, 16, blockData.size)
        val checksum = ByteUtils.espChecksum(blockData)
        session.sendCommandChecked(cmd, payload, checksum = checksum, timeoutMs = 5000)
    }

    override fun flashEnd(session: EspProtocolSession, stayInLoader: Boolean, compressed: Boolean) {
        val cmd = if (compressed) EspCommand.FLASH_DEFL_END else EspCommand.FLASH_END
        val payload = ByteArray(4)
        ByteUtils.putIntLE(payload, 0, if (stayInLoader) 1 else 0)
        session.sendCommandChecked(cmd, payload, timeoutMs = 3000)
    }

    override fun eraseFlash(session: EspProtocolSession, flashSizeBytes: Long) {
        throw FlashException(
            FlashErrorCode.UNSUPPORTED_CAPABILITY,
            "Full-chip ERASE_FLASH (0xD0) requires RAM Stub mode and is unavailable in ROM-only mode."
        )
    }

    override fun eraseRegion(session: EspProtocolSession, offset: Long, size: Long) {
        throw FlashException(
            FlashErrorCode.UNSUPPORTED_CAPABILITY,
            "ERASE_REGION (0xD1) requires RAM Stub mode and is unavailable in ROM-only mode."
        )
    }

    override fun computeFlashMd5(session: EspProtocolSession, address: Long, size: Long): String {
        if (isEsp8266 || chipName == "ESP32") {
            val targetLabel = if (isEsp8266) "ESP8266" else "ESP32"
            throw FlashException(
                FlashErrorCode.UNSUPPORTED_CAPABILITY,
                "$targetLabel ROM bootloader does not support SPI_FLASH_MD5 (0x13); use RAM stub, readback verification, or NONE."
            )
        }
        if (address < 0L || size <= 0L || address > ROM_MAX_ADDRESS_BYTES || size > ROM_MAX_ADDRESS_BYTES - address) {
            throw FlashException(
                FlashErrorCode.UNSUPPORTED_CAPABILITY,
                "ROM SPI_FLASH_MD5 is limited to valid 24-bit (< 16 MB) ranges; enable RAM stub for >= 16 MB offsets."
            )
        }
        val payload = ByteArray(16)
        ByteUtils.putIntLE(payload, 0, address.toInt())
        ByteUtils.putIntLE(payload, 4, size.toInt())
        ByteUtils.putIntLE(payload, 8, 0)
        ByteUtils.putIntLE(payload, 12, 0)
        val timeoutMs = (15_000L + (size / (1024L * 1024L)) * 3_000L).coerceIn(15_000L, 90_000L).toInt()
        val resp = session.sendCommandChecked(EspCommand.SPI_FLASH_MD5, payload, timeoutMs = timeoutMs)
        // ROM returns 32 ASCII hex bytes!
        if (resp.data.size < 32) {
            throw FlashException(
                FlashErrorCode.FLASH_VERIFY_FAILED,
                "ROM SPI_FLASH_MD5 returned ${resp.data.size} bytes (expected 32 ASCII hex chars)."
            )
        }
        return String(resp.data, 0, 32, StandardCharsets.US_ASCII).lowercase(Locale.US)
    }

    override fun readFlash(
        session: EspProtocolSession,
        address: Long,
        size: Long,
        onChunk: (chunk: ByteArray, length: Int, totalRead: Long, totalSize: Long) -> Unit
    ) {
        if (isEsp8266 || chipName == "ESP8266") {
            throw FlashException(
                FlashErrorCode.UNSUPPORTED_CAPABILITY,
                "ESP8266 ROM bootloader does not implement READ_FLASH_SLOW (0x0E); RAM stub is required for flash readback."
            )
        }
        if (address < 0L || size <= 0L || address > ROM_MAX_ADDRESS_BYTES || size > ROM_MAX_ADDRESS_BYTES - address) {
            throw FlashException(
                FlashErrorCode.UNSUPPORTED_CAPABILITY,
                "ROM READ_FLASH_SLOW (0x0E) is limited to valid 24-bit (< 16 MB) ranges."
            )
        }
        val chunkCount = (size + ROM_READ_CHUNK_BYTES - 1L) / ROM_READ_CHUNK_BYTES
        val deadlineMs = System.currentTimeMillis() + maxOf(10_000L, chunkCount * 40L).coerceAtMost(600_000L)
        var readSoFar = 0L
        val reqPayload = ByteArray(8)
        while (readSoFar < size) {
            session.checkCancelled("Flash readback cancelled in ROM mode.")
            val remainingMs = (deadlineMs - System.currentTimeMillis()).toInt()
            if (remainingMs <= 0) {
                throw FlashException(
                    FlashErrorCode.TRANSFER_TIMEOUT,
                    "ROM READ_FLASH_SLOW exceeded bounded readback deadline after $readSoFar/$size bytes."
                )
            }
            val chunkLen = minOf(ROM_READ_CHUNK_BYTES.toLong(), size - readSoFar).toInt()
            val curAddr = address + readSoFar
            ByteUtils.putIntLE(reqPayload, 0, curAddr.toInt())
            ByteUtils.putIntLE(reqPayload, 4, chunkLen)
            val resp = session.sendCommandChecked(
                EspCommand.READ_FLASH_ROM,
                reqPayload,
                timeoutMs = minOf(remainingMs, 3_000)
            )
            if (resp.data.size < chunkLen) {
                throw FlashException(
                    FlashErrorCode.FLASH_VERIFY_FAILED,
                    "ROM READ_FLASH_SLOW at 0x${curAddr.toString(16)} returned ${resp.data.size} bytes (expected $chunkLen)."
                )
            }
            val slice = if (resp.data.size == chunkLen) resp.data else resp.data.copyOf(chunkLen)
            readSoFar += chunkLen
            onChunk(slice, chunkLen, readSoFar, size)
        }
    }

    private fun computeEsp8266RomEraseSize(offset: Long, sectors: Int): Long {
        val sectorsPerBlock = 16
        val sectorOffset = ((offset / SECTOR_SIZE) % sectorsPerBlock).toInt()
        val headSectors = sectorsPerBlock - sectorOffset
        return if (sectors < 2 * headSectors) {
            ((sectors + 1) / 2).toLong() * SECTOR_SIZE
        } else {
            (sectors - headSectors).toLong() * SECTOR_SIZE
        }
    }

    companion object {
        const val SECTOR_SIZE = 4096L
        const val ROM_MAX_ADDRESS_BYTES = 16L * 1024L * 1024L
        const val ROM_READ_CHUNK_BYTES = 64
    }
}

class StubProtocolHandler : EspProtocolHandler {
    override val mode: ProtocolMode = ProtocolMode.RAM_STUB
    override val statusBytesLength: Int = 2

    override fun supports32BitAddressing(): Boolean = true

    override fun supportsCompression(capabilities: ChipCapabilities): Boolean = true

    override fun supportsFlashMd5(capabilities: ChipCapabilities): Boolean = true

    override fun supportsReadFlash(capabilities: ChipCapabilities): Boolean = true

    override fun maxMd5SizeBytes(capabilities: ChipCapabilities): Long = MAX_STUB_MD5_BYTES

    override fun attachSpiFlash(session: EspProtocolSession, spiConfig: Int) {
        // Stub initializes SPI flash automatically, or takes 4-byte config without ROM padding
        val payload = ByteArray(4)
        ByteUtils.putIntLE(payload, 0, spiConfig)
        session.sendCommandChecked(EspCommand.SPI_ATTACH, payload, timeoutMs = 3000)
    }

    override fun flashBegin(
        session: EspProtocolSession,
        capabilities: ChipCapabilities,
        offset: Long,
        uncompressedSize: Long,
        blockSize: Int,
        blockCount: Int,
        useCompression: Boolean
    ): Boolean {
        if (offset < 0L || uncompressedSize < 0L || offset > 0x1_0000_0000L - uncompressedSize) {
            throw FlashException(
                FlashErrorCode.INVALID_ARGUMENT,
                "Stub flashBegin offset/size [0x${offset.toString(16)} + $uncompressedSize] exceeds 32-bit address space."
            )
        }
        val cmd = if (useCompression) EspCommand.FLASH_DEFL_BEGIN else EspCommand.FLASH_BEGIN
        // Stub FLASH_DEFL_BEGIN and FLASH_BEGIN take exact uncompressed size in erase_size.
        val payload = ByteArray(16)
        ByteUtils.putIntLE(payload, 0, uncompressedSize.toInt())
        ByteUtils.putIntLE(payload, 4, blockCount)
        ByteUtils.putIntLE(payload, 8, blockSize)
        ByteUtils.putIntLE(payload, 12, offset.toInt())
        val timeoutMs = EspProtocolHandler.computeRegionEraseTimeoutMs(uncompressedSize).coerceAtLeast(30_000)
        session.sendCommandChecked(cmd, payload, timeoutMs = timeoutMs)
        return useCompression
    }

    override fun flashBlock(
        session: EspProtocolSession,
        sequence: Int,
        blockData: ByteArray,
        compressed: Boolean
    ) {
        val cmd = if (compressed) EspCommand.FLASH_DEFL_DATA else EspCommand.FLASH_DATA
        val payload = ByteArray(16 + blockData.size)
        ByteUtils.putIntLE(payload, 0, blockData.size)
        ByteUtils.putIntLE(payload, 4, sequence)
        ByteUtils.putIntLE(payload, 8, 0)
        ByteUtils.putIntLE(payload, 12, 0)
        System.arraycopy(blockData, 0, payload, 16, blockData.size)
        val checksum = ByteUtils.espChecksum(blockData)
        session.sendCommandChecked(cmd, payload, checksum = checksum, timeoutMs = 5000)
    }

    override fun flashEnd(session: EspProtocolSession, stayInLoader: Boolean, compressed: Boolean) {
        val cmd = if (compressed) EspCommand.FLASH_DEFL_END else EspCommand.FLASH_END
        val payload = ByteArray(4)
        ByteUtils.putIntLE(payload, 0, if (stayInLoader) 1 else 0)
        session.sendCommandChecked(cmd, payload, timeoutMs = 3000)
    }

    override fun eraseFlash(session: EspProtocolSession, flashSizeBytes: Long) {
        val timeoutMs = EspProtocolHandler.computeFullEraseTimeoutMs(flashSizeBytes)
        session.sendCommandChecked(EspCommand.ERASE_FLASH, ByteArray(0), timeoutMs = timeoutMs)
    }

    override fun eraseRegion(session: EspProtocolSession, offset: Long, size: Long) {
        if ((offset % 4096L) != 0L || (size % 4096L) != 0L) {
            throw FlashException(
                FlashErrorCode.INVALID_ARGUMENT,
                "ERASE_REGION offset (0x${offset.toString(16)}) and size ($size) must be 4096-byte aligned."
            )
        }
        if (offset < 0L || size <= 0L || offset > 0x1_0000_0000L - size) {
            throw FlashException(
                FlashErrorCode.INVALID_ARGUMENT,
                "ERASE_REGION range [0x${offset.toString(16)} + $size] exceeds 32-bit flash bounds."
            )
        }
        val payload = ByteArray(8)
        ByteUtils.putIntLE(payload, 0, offset.toInt())
        ByteUtils.putIntLE(payload, 4, size.toInt())
        val timeoutMs = EspProtocolHandler.computeRegionEraseTimeoutMs(size)
        session.sendCommandChecked(EspCommand.ERASE_REGION, payload, timeoutMs = timeoutMs)
    }

    override fun computeFlashMd5(session: EspProtocolSession, address: Long, size: Long): String {
        if (address < 0L || size <= 0L || address > 0x1_0000_0000L - size) {
            throw FlashException(
                FlashErrorCode.INVALID_ARGUMENT,
                "SPI_FLASH_MD5 range [0x${address.toString(16)} + $size] exceeds 32-bit flash bounds."
            )
        }
        if (size > MAX_STUB_MD5_BYTES) {
            throw FlashException(
                FlashErrorCode.UNSUPPORTED_CAPABILITY,
                "SPI_FLASH_MD5 range (${size / (1024 * 1024)} MB) exceeds stub MD5 single-call limit; use READ_FLASH_STUB readback."
            )
        }
        val payload = ByteArray(16)
        ByteUtils.putIntLE(payload, 0, address.toInt())
        ByteUtils.putIntLE(payload, 4, size.toInt())
        ByteUtils.putIntLE(payload, 8, 0)
        ByteUtils.putIntLE(payload, 12, 0)
        val timeoutMs = (15_000L + (size / (1024L * 1024L)) * 2_000L).coerceIn(15_000L, 90_000L).toInt()
        val resp = session.sendCommandChecked(EspCommand.SPI_FLASH_MD5, payload, timeoutMs = timeoutMs)
        // Stub returns 16 raw binary MD5 bytes!
        if (resp.data.size < 16) {
            throw FlashException(
                FlashErrorCode.FLASH_VERIFY_FAILED,
                "Stub SPI_FLASH_MD5 returned ${resp.data.size} bytes (expected 16 raw MD5 bytes)."
            )
        }
        return ByteUtils.toHex(resp.data.copyOf(16)).lowercase(Locale.US)
    }

    override fun readFlash(
        session: EspProtocolSession,
        address: Long,
        size: Long,
        onChunk: (chunk: ByteArray, length: Int, totalRead: Long, totalSize: Long) -> Unit
    ) {
        if (address < 0L || size <= 0L || address > 0x1_0000_0000L - size) {
            throw FlashException(
                FlashErrorCode.INVALID_ARGUMENT,
                "READ_FLASH_STUB range [0x${address.toString(16)} + $size] exceeds 32-bit flash bounds."
            )
        }
        val reqPayload = ByteArray(16)
        ByteUtils.putIntLE(reqPayload, 0, address.toInt())
        ByteUtils.putIntLE(reqPayload, 4, size.toInt())
        ByteUtils.putIntLE(reqPayload, 8, STUB_READ_BLOCK_BYTES)
        ByteUtils.putIntLE(reqPayload, 12, 1) // max_in_flight = 1 for lockstep SLIP ACK flow control

        session.sendCommandChecked(EspCommand.READ_FLASH_STUB, reqPayload, timeoutMs = 5_000)

        val deadlineMs = System.currentTimeMillis() + maxOf(15_000L, ((size + 1023L) / 1024L) * 80L).coerceAtMost(600_000L)
        val md5 = MessageDigest.getInstance("MD5")
        val ackPayload = ByteArray(4)
        var received = 0L
        while (received < size) {
            session.checkCancelled("Flash readback cancelled in RAM stub mode.")
            val remainingMs = (deadlineMs - System.currentTimeMillis()).toInt()
            if (remainingMs <= 0) {
                throw FlashException(
                    FlashErrorCode.TRANSFER_TIMEOUT,
                    "READ_FLASH_STUB timed out after $received/$size bytes."
                )
            }
            val chunk = session.readRawSlipPacket(timeoutMs = minOf(remainingMs, 5_000))
            val expectedMax = minOf(STUB_READ_BLOCK_BYTES.toLong(), size - received)
            if (chunk.isEmpty() || chunk.size.toLong() > expectedMax) {
                throw FlashException(
                    FlashErrorCode.PACKET_CORRUPTION,
                    "READ_FLASH_STUB received invalid data packet (${chunk.size}B, expected 1..$expectedMax B)."
                )
            }
            md5.update(chunk, 0, chunk.size)
            received += chunk.size
            onChunk(chunk, chunk.size, received, size)

            ByteUtils.putIntLE(ackPayload, 0, received.toInt())
            session.sendRawSlipPacket(ackPayload)
        }

        val remainingMs = (deadlineMs - System.currentTimeMillis()).toInt().coerceAtLeast(1)
        val digestPacket = session.readRawSlipPacket(timeoutMs = minOf(remainingMs, 5_000))
        if (digestPacket.size != 16) {
            throw FlashException(
                FlashErrorCode.FLASH_VERIFY_FAILED,
                "READ_FLASH_STUB trailing MD5 frame was ${digestPacket.size} bytes (expected 16)."
            )
        }
        val expectedDigest = md5.digest()
        if (!MessageDigest.isEqual(expectedDigest, digestPacket)) {
            throw FlashException(
                FlashErrorCode.FLASH_VERIFY_FAILED,
                "READ_FLASH_STUB MD5 mismatch: host=${ByteUtils.toHex(expectedDigest)} stub=${ByteUtils.toHex(digestPacket)}."
            )
        }
    }

    companion object {
        const val STUB_READ_BLOCK_BYTES = 4096
        const val MAX_STUB_MD5_BYTES = 16L * 1024L * 1024L
    }
}

class EspProtocolSession(
    private val transport: SerialTransport,
    private val logger: FlashLogger,
    private val isCancelled: () -> Boolean
) {
    private val slipReader = SlipStreamReader()

    var handler: EspProtocolHandler = RomProtocolHandler()
        private set

    val mode: ProtocolMode
        get() = handler.mode

    fun resetParser() {
        slipReader.reset()
    }

    @Throws(FlashException::class)
    @JvmOverloads
    fun sync(
        attempts: Int = 7,
        expectedChipName: String? = null,
        resetProfile: FlashConfig.ResetProfile = FlashConfig.ResetProfile.AUTO
    ) {
        val syncPayload = ByteArray(36).apply {
            this[0] = 0x07
            this[1] = 0x07
            this[2] = 0x12
            this[3] = 0x20
            for (i in 4 until 36) this[i] = 0x55
        }
        var lastError: FlashException? = null
        for (attempt in 1..attempts) {
            if (isCancelled()) {
                throw FlashException(FlashErrorCode.CANCELLED, "Cancelled during SYNC.")
            }
            try {
                transport.purgeBuffers()
                slipReader.reset()
                sendRawCommand(EspCommand.SYNC, syncPayload, checksum = 0)
                // Expect first valid SYNC response
                val first = readResponseForCommand(EspCommand.SYNC, timeoutMs = 250)
                if (!first.failed) {
                    // Drain remaining 7 trailing SYNC responses briefly
                    repeat(7) {
                        try {
                            readResponseForCommand(EspCommand.SYNC, timeoutMs = 40)
                        } catch (_: FlashException) {
                        }
                    }
                    logger.info("PROTO", "Bootloader SYNC succeeded on attempt $attempt")
                    return
                }
            } catch (e: FlashException) {
                lastError = e
                if (e.errorCode == FlashErrorCode.CANCELLED || e.errorCode == FlashErrorCode.USB_DISCONNECTED) {
                    throw e
                }
                AndroidUsbManager.sleepCancellable(60L, isCancelled)
            }
        }
        val advice = buildBootloaderSyncRecoveryAdvice(
            chipName = expectedChipName,
            bridgeType = transport.bridgeType,
            resetProfile = resetProfile
        )
        throw FlashException(
            errorCode = FlashErrorCode.BOOTLOADER_SYNC_FAILED,
            description = "Failed to sync with ESP bootloader after $attempts attempts${lastError?.let { ": ${it.description}" } ?: "."}",
            cause = lastError,
            recommendedAction = advice.summary,
            recoveryAdvice = advice
        )
    }

    @Throws(FlashException::class)
    fun readRegister(address: Long): Long {
        val payload = ByteArray(4)
        ByteUtils.putIntLE(payload, 0, address.toInt())
        val resp = sendCommandChecked(EspCommand.READ_REG, payload, timeoutMs = 2000)
        return resp.value and 0xFFFFFFFFL
    }

    @Throws(FlashException::class)
    fun writeRegister(address: Long, value: Long, mask: Long = 0xFFFFFFFFL, delayUs: Int = 0) {
        val payload = ByteArray(16)
        ByteUtils.putIntLE(payload, 0, address.toInt())
        ByteUtils.putIntLE(payload, 4, value.toInt())
        ByteUtils.putIntLE(payload, 8, mask.toInt())
        ByteUtils.putIntLE(payload, 12, delayUs)
        sendCommandChecked(EspCommand.WRITE_REG, payload, timeoutMs = 2000)
    }

    @Throws(FlashException::class)
    fun modifyRegister(address: Long, clearMask: Long, setMask: Long) {
        val current = readRegister(address)
        val next = (current and clearMask.inv()) or setMask
        writeRegister(address, next)
    }

    @Throws(FlashException::class)
    fun detectChip(
        chipRegistry: ChipRegistry,
        explicitFlashSizeBytes: Long? = null
    ): ChipInfo {
        var securityChipId = -1
        var ecoVersion = -1
        var secBoot = false
        var flashCrypt = false
        var secureDownload = false
        var detectionSource = "GET_SECURITY_INFO"

        // 1. Always probe GET_SECURITY_INFO (0x14) FIRST (required for ESP32-S31, P4, etc.)
        var capabilities: ChipCapabilities? = try {
            val secResp = sendCommandChecked(EspCommand.GET_SECURITY_INFO, ByteArray(0), timeoutMs = 2000)
            val data = secResp.data
            if (data.size >= 12) {
                val flags = ByteUtils.getIntLE(data, 0)
                val cryptCnt = data[4].toInt() and 0xFF
                secBoot = (flags and 0x01) != 0
                flashCrypt = cryptCnt != 0 || (flags and 0x02) != 0
                secureDownload = (flags and 0x04) != 0
                if (data.size >= 20) {
                    securityChipId = ByteUtils.getIntLE(data, 12)
                    ecoVersion = ByteUtils.getIntLE(data, 16)
                } else {
                    // ESP32-S2 returns 12-byte security info response -> chip_id = 2
                    securityChipId = 2
                }
                chipRegistry.findBySecurityChipId(securityChipId)
            } else {
                null
            }
        } catch (e: FlashException) {
            if (e.errorCode == FlashErrorCode.CANCELLED || e.errorCode == FlashErrorCode.USB_DISCONNECTED) {
                throw e
            }
            logger.debug("DETECT", "GET_SECURITY_INFO unavailable (${e.description}); falling back to magic register")
            null
        }

        // 2. Fallback to CHIP_DETECT_MAGIC_REG_ADDR (0x40001000) if GET_SECURITY_INFO didn't resolve a chip
        if (capabilities == null) {
            detectionSource = "MAGIC_REGISTER"
            val magic = readRegister(CHIP_DETECT_MAGIC_REG_ADDR)
            capabilities = chipRegistry.findByMagicValue(magic) ?: throw FlashException(
                FlashErrorCode.CHIP_DETECTION_FAILED,
                "Unrecognized chip magic 0x${magic.toString(16).uppercase(Locale.US)} and security chip_id=$securityChipId."
            )
        }

        if (capabilities.chipName == "ESP32-S31" && detectionSource != "GET_SECURITY_INFO") {
            throw FlashException(
                FlashErrorCode.CHIP_DETECTION_FAILED,
                "ESP32-S31 must be identified via GET_SECURITY_INFO (0x14) to prevent P4 misdetection."
            )
        }

        if (!capabilities.isSupportedByEngine) {
            throw FlashException(
                FlashErrorCode.UNSUPPORTED_CHIP,
                capabilities.unsupportedReason
                    ?: "${capabilities.chipName} is not supported by the current engine."
            )
        }

        // Switch ROM status length & target rules when chip is identified
        if (handler is RomProtocolHandler) {
            handler = RomProtocolHandler(
                isEsp8266 = capabilities.chipName == "ESP8266",
                chipName = capabilities.chipName
            )
        }

        // 3. Determine chip revision (prefer eFuse when readable for P4/C2, fallback cleanly to ecoVersion)
        val (rev, revKnown) = readChipRevisionSafe(capabilities, ecoVersion, secureDownload)

        // 4. ESP32-P4 v3.1+ flash rail power-on quirk before SPI_ATTACH / JEDEC ID (blocked in SDM)
        if (capabilities.chipName == "ESP32-P4" && revKnown && rev >= 301) {
            powerOnFlashEsp32P4(rev, secureDownload)
        }

        // 5. Attach SPI flash so we can read JEDEC capacity (unless caller overrode)
        var detectedFlashBytes = explicitFlashSizeBytes ?: -1L
        var flashReliable = explicitFlashSizeBytes != null
        if (!secureDownload && explicitFlashSizeBytes == null) {
            try {
                handler.attachSpiFlash(this, 0)
                val jedecId = readJedecFlashId(capabilities)
                val decoded = decodeJedecFlashSizeBytes(jedecId)
                if (decoded > 0L) {
                    detectedFlashBytes = decoded
                    flashReliable = true
                    logger.info("DETECT", "JEDEC Flash ID=0x${jedecId.toString(16)}, size=${decoded / (1024 * 1024)} MB")
                }
            } catch (e: FlashException) {
                logger.warn("DETECT", "SPI JEDEC size probe failed: ${e.description}")
            }
        }

        return ChipInfo(
            chipName = capabilities.chipName,
            architecture = capabilities.architecture,
            chipId = if (securityChipId >= 0) securityChipId else capabilities.imageChipId,
            chipRevision = rev,
            isChipRevisionKnown = revKnown,
            capabilities = capabilities,
            detectedFlashSizeBytes = detectedFlashBytes,
            isFlashSizeReliable = flashReliable,
            isSecureBootEnabled = secBoot,
            isFlashEncryptionEnabled = flashCrypt,
            isSecureDownloadModeEnabled = secureDownload,
            detectionSource = detectionSource
        )
    }

    @Throws(FlashException::class)
    fun uploadAndEnterStub(
        chipInfo: ChipInfo,
        stubAssetLoader: StubAssetLoader,
        requestedPlugins: List<String> = emptyList()
    ): StubBinary? {
        val stubFile = stubAssetLoader.resolveStubFileName(
            capabilities = chipInfo.capabilities,
            chipRevision = chipInfo.chipRevision,
            isRevisionKnown = chipInfo.isChipRevisionKnown
        ) ?: run {
            logger.info("STUB", "No stub configured for ${chipInfo.chipName} rev=${chipInfo.chipRevision}; staying in ROM_ONLY mode.")
            return null
        }

        val stub = stubAssetLoader.loadStub(stubFile)
        val uploadPlan = stub.prepareUploadPlan(requestedPlugins)
        if (uploadPlan.entryAddress <= 0L || uploadPlan.entryAddress > 0xFFFFFFFFL) {
            throw FlashException(
                FlashErrorCode.STUB_UPLOAD_FAILED,
                "Stub ${stub.fileName} has invalid entry address 0x${uploadPlan.entryAddress.toString(16)}."
            )
        }
        val pluginDesc = if (uploadPlan.appliedPlugins.isEmpty()) "none" else uploadPlan.appliedPlugins.joinToString(",")
        logger.info(
            "STUB",
            "Uploading RAM stub ${stub.fileName} (segments=${uploadPlan.segments.size}, plugins=$pluginDesc)"
        )

        // Upload order mandated by esp-flasher-stub v2.0.0:
        // base.text -> plugin.text(s) -> base.data (+ FPT patch + BSS zero-fill + plugin.data)
        for (segment in uploadPlan.segments) {
            logger.debug("STUB", "Uploading stub segment ${segment.label} @ 0x${segment.startAddress.toString(16)} (${segment.bytes.size}B)")
            uploadRamSegment(segment.startAddress, segment.bytes)
        }

        // Send MEM_END(execute=0, entryAddress) ONLY after all base/plugin segments completed
        val memEnd = ByteArray(8)
        ByteUtils.putIntLE(memEnd, 0, 0)
        ByteUtils.putIntLE(memEnd, 4, uploadPlan.entryAddress.toInt())
        sendCommandChecked(EspCommand.MEM_END, memEnd, timeoutMs = 3000)

        // Wait for "OHAI" greeting SLIP frame from RAM stub via the same stateful SLIP reader
        val greeting = slipReader.readPacket(transport, timeoutMs = 3000, isCancelled = isCancelled)
        val greetingText = String(greeting, StandardCharsets.US_ASCII)
        if (!greetingText.contains("OHAI")) {
            throw FlashException(
                FlashErrorCode.STUB_UPLOAD_FAILED,
                "RAM stub failed to send OHAI greeting (received ${ByteUtils.toHex(greeting)})."
            )
        }

        handler = StubProtocolHandler()
        logger.info("STUB", "RAM stub active (OHAI confirmed)")
        return stub
    }

    private fun uploadRamSegment(startAddress: Long, bytes: ByteArray) {
        if (bytes.isEmpty()) {
            throw FlashException(FlashErrorCode.STUB_UPLOAD_FAILED, "Refusing to upload zero-byte RAM stub segment.")
        }
        if (startAddress <= 0L || startAddress > 0xFFFFFFFFL) {
            throw FlashException(
                FlashErrorCode.STUB_UPLOAD_FAILED,
                "Invalid RAM upload start address 0x${startAddress.toString(16)}."
            )
        }
        val endAddress = try {
            Math.addExact(startAddress, bytes.size.toLong())
        } catch (e: ArithmeticException) {
            throw FlashException(FlashErrorCode.STUB_UPLOAD_FAILED, "RAM upload address range overflowed.", e)
        }
        if (endAddress > 0x1_0000_0000L) {
            throw FlashException(
                FlashErrorCode.STUB_UPLOAD_FAILED,
                "RAM upload range [0x${startAddress.toString(16)}..0x${endAddress.toString(16)}) exceeds 32-bit address space."
            )
        }

        val blockSize = 1800
        val numBlocks = ((bytes.size.toLong() + blockSize - 1L) / blockSize).toInt()
        if (numBlocks <= 0) {
            throw FlashException(FlashErrorCode.STUB_UPLOAD_FAILED, "Invalid RAM upload block count ($numBlocks).")
        }
        if (isCancelled()) {
            throw FlashException(FlashErrorCode.CANCELLED, "Cancelled before RAM stub MEM_BEGIN.")
        }

        val beginPayload = ByteArray(16)
        ByteUtils.putIntLE(beginPayload, 0, bytes.size)
        ByteUtils.putIntLE(beginPayload, 4, numBlocks)
        ByteUtils.putIntLE(beginPayload, 8, blockSize)
        ByteUtils.putIntLE(beginPayload, 12, startAddress.toInt())
        sendCommandChecked(EspCommand.MEM_BEGIN, beginPayload, timeoutMs = 5000)

        var offset = 0
        var seq = 0
        while (offset < bytes.size) {
            if (isCancelled()) {
                throw FlashException(FlashErrorCode.CANCELLED, "Cancelled during RAM stub upload.")
            }
            val len = minOf(blockSize, bytes.size - offset)
            if (len <= 0 || len > blockSize) {
                throw FlashException(FlashErrorCode.STUB_UPLOAD_FAILED, "Invalid RAM block payload length $len.")
            }
            val chunk = bytes.copyOfRange(offset, offset + len)
            val dataPayload = ByteArray(16 + len)
            ByteUtils.putIntLE(dataPayload, 0, len)
            ByteUtils.putIntLE(dataPayload, 4, seq)
            ByteUtils.putIntLE(dataPayload, 8, 0)
            ByteUtils.putIntLE(dataPayload, 12, 0)
            System.arraycopy(chunk, 0, dataPayload, 16, len)
            sendCommandChecked(
                EspCommand.MEM_DATA,
                dataPayload,
                checksum = ByteUtils.espChecksum(chunk),
                timeoutMs = 5000
            )
            offset += len
            seq++
        }
        if (seq != numBlocks || offset != bytes.size) {
            throw FlashException(
                FlashErrorCode.STUB_UPLOAD_FAILED,
                "RAM stub segment upload incomplete (sent $seq/$numBlocks blocks, $offset/${bytes.size} bytes)."
            )
        }
    }

    @Throws(FlashException::class)
    fun changeBaudRate(newBaudRate: Int) {
        val oldBaud = transport.currentBaudRate
        if (oldBaud == newBaudRate) return
        val payload = ByteArray(8)
        ByteUtils.putIntLE(payload, 0, newBaudRate)
        ByteUtils.putIntLE(payload, 4, if (mode == ProtocolMode.RAM_STUB) oldBaud else 0)
        sendCommandChecked(EspCommand.CHANGE_BAUDRATE, payload, timeoutMs = 3000)
        try {
            transport.setBaudRate(newBaudRate)
            AndroidUsbManager.sleepCancellable(50L, isCancelled)
            transport.purgeBuffers()
            slipReader.reset()
        } catch (e: IOException) {
            try {
                transport.setBaudRate(oldBaud)
            } catch (_: Exception) {
            }
            throw FlashException(
                FlashErrorCode.USB_CONNECTION_FAILED,
                "Failed switching host USB baud to $newBaudRate: ${e.message}",
                e
            )
        }
    }

    @Throws(FlashException::class)
    fun setSpiFlashParams(totalSizeBytes: Long) {
        val payload = ByteArray(24)
        ByteUtils.putIntLE(payload, 0, 0) // id = 0
        ByteUtils.putIntLE(payload, 4, totalSizeBytes.toInt())
        ByteUtils.putIntLE(payload, 8, 64 * 1024) // block_size
        ByteUtils.putIntLE(payload, 12, 4 * 1024) // sector_size
        ByteUtils.putIntLE(payload, 16, 256) // page_size
        ByteUtils.putIntLE(payload, 20, 0xFFFF) // status_mask
        sendCommandChecked(EspCommand.SPI_SET_PARAMS, payload, timeoutMs = 3000)
    }

    @Throws(FlashException::class)
    fun readJedecFlashId(capabilities: ChipCapabilities): Int {
        val spi = capabilities.spiRegisters
        val oldUsr = readRegister(spi.usr)
        val oldUsr2 = readRegister(spi.usr2)

        return try {
            // Enable USR_MISO (bit 28) and USR_COMMAND (bit 31)
            val usrVal = (1L shl 31) or (1L shl 28)
            writeRegister(spi.usr, usrVal)
            // Command length 7 (8 bits) in bits [31:28], RDID opcode 0x9F in bits [7:0]
            val usr2Val = (7L shl 28) or 0x9FL
            writeRegister(spi.usr2, usr2Val)
            if (spi.hasDlenRegisters) {
                writeRegister(spi.mosiDlen, 0L)
                writeRegister(spi.misoDlen, 23L)
            } else {
                // ESP8266 uses USR1 register for MISO bit length
                val usr1Val = 23L shl 8
                writeRegister(spi.usr1, usr1Val)
            }
            writeRegister(spi.w0, 0L)
            // Trigger SPI CMD_USR (bit 18)
            writeRegister(spi.cmd, 1L shl 18)
            // Wait briefly for SPI completion
            var tries = 0
            while (tries < 20) {
                if ((readRegister(spi.cmd) and (1L shl 18)) == 0L) break
                tries++
                AndroidUsbManager.sleepCancellable(5L, isCancelled)
            }
            val rawW0 = readRegister(spi.w0)
            (rawW0 and 0xFFFFFFL).toInt()
        } finally {
            try {
                writeRegister(spi.usr, oldUsr)
                writeRegister(spi.usr2, oldUsr2)
            } catch (_: FlashException) {
            }
        }
    }

    private fun readChipRevisionSafe(
        capabilities: ChipCapabilities,
        ecoVersion: Int,
        isSecureDownloadMode: Boolean
    ): Pair<Int, Boolean> {
        val needsEfuseRevision = capabilities.chipName == "ESP32-P4" || capabilities.chipName == "ESP32-C2"
        if (needsEfuseRevision && !isSecureDownloadMode) {
            try {
                // ESP32-P4: EFUSE_RD_MAC_SYS_0 base = efuseBase + 0x44 -> w3 (+12), w4 (+16)
                //   major = ((w4 >> 4) & 0x1) << 2 | ((w3 >> 22) & 0x3); minor = (w3 >> 18) & 0xF
                // ESP32-C2 (ESP8684): EFUSE_RD_BLK2_DATA0 base = efuseBase + 0x40 (macEfuseOffset) -> w3 (+12)
                //   major = (w3 >> 20) & 0x3; minor = (w3 >> 16) & 0xF
                val sysDataBase = capabilities.efuseBase + capabilities.macEfuseOffset
                when (capabilities.chipName) {
                    "ESP32-P4" -> {
                        val w3 = readRegister(sysDataBase + 12L)
                        val w4 = readRegister(sysDataBase + 16L)
                        val major = (((w4 shr 4) and 0x1) shl 2) or ((w3 shr 22) and 0x3)
                        val minor = (w3 shr 18) and 0xF
                        return (major.toInt() * 100 + minor.toInt()) to true
                    }
                    "ESP32-C2" -> {
                        val w3 = readRegister(sysDataBase + 12L)
                        val major = (w3 shr 20) and 0x3
                        val minor = (w3 shr 16) and 0xF
                        return (major.toInt() * 100 + minor.toInt()) to true
                    }
                }
            } catch (e: FlashException) {
                if (e.errorCode == FlashErrorCode.CANCELLED || e.errorCode == FlashErrorCode.USB_DISCONNECTED) {
                    throw e
                }
                logger.warn("DETECT", "eFuse revision probe failed for ${capabilities.chipName}: ${e.description}")
            }
        }

        if (ecoVersion >= 0) {
            val major = (ecoVersion ushr 8) and 0xFF
            val minor = ecoVersion and 0xFF
            if (major > 0) {
                return (major * 100 + minor) to true
            }
            // Small integers (< 0x100, e.g., api_version 0..3 from GET_SECURITY_INFO) must NOT
            // masquerade as validated major*100+minor wafer revisions for P4 (<300 vs >=300) or C2 (rev0).
            if (needsEfuseRevision) {
                logger.warn(
                    "DETECT",
                    "${capabilities.chipName} revision unvalidated (eco/api_version=$ecoVersion, sdm=$isSecureDownloadMode); treating revision as unknown."
                )
                return 0 to false
            }
            return ecoVersion to true
        }
        return 0 to false
    }

    private fun powerOnFlashEsp32P4(revision: Int, isSecureDownloadMode: Boolean) {
        if (isSecureDownloadMode) {
            logger.warn(
                "P4",
                "Secure Download Mode active: skipping ESP32-P4 flash LDO register sequence (rev=$revision) because register access is prohibited."
            )
            return
        }
        val efuseRepeat1 = 0x5012D034L
        val lpSysAnaXpdPadGroup = 0x5011010CL
        val pmuExtLdoAna = 0x501151BCL
        val pmuExtLdo = 0x501151B8L
        val pmuDate = 0x501153FCL
        val pmuDateForceOn = 0x3L

        fun safeReadReg(addr: Long): Long {
            check(!isSecureDownloadMode) { "Forbidden READ_REG during Secure Download Mode" }
            return readRegister(addr)
        }

        fun safeWriteReg(addr: Long, value: Long) {
            check(!isSecureDownloadMode) { "Forbidden WRITE_REG during Secure Download Mode" }
            writeRegister(addr, value)
        }

        fun safeModifyReg(addr: Long, clearMask: Long, setMask: Long) {
            check(!isSecureDownloadMode) { "Forbidden register modify during Secure Download Mode" }
            modifyRegister(addr, clearMask, setMask)
        }

        if (revision >= 302) {
            val efuse = safeReadReg(efuseRepeat1)
            if ((efuse and (1L shl 16)) != 0L) {
                if (revision == 302) {
                    val date = safeReadReg(pmuDate)
                    if ((date and pmuDateForceOn) == pmuDateForceOn) {
                        safeWriteReg(pmuDate, date and pmuDateForceOn.inv())
                    }
                }
                return
            }
        }

        safeWriteReg(lpSysAnaXpdPadGroup, 1L)
        AndroidUsbManager.sleepCancellable(10L, isCancelled)
        safeModifyReg(pmuExtLdoAna, 0L, 1L shl 27)
        safeModifyReg(pmuExtLdo, 0L, 1L shl 7)
        safeModifyReg(pmuDate, 0L, pmuDateForceOn)
        AndroidUsbManager.sleepCancellable(1L, isCancelled)
        safeModifyReg(pmuExtLdoAna, 1L shl 27, 0L)
        safeModifyReg(pmuExtLdo, 0xFFL shl 23, 0L)
        safeModifyReg(pmuExtLdo, 0xFFL shl 23, 0x80L shl 23)
        safeModifyReg(pmuExtLdo, 1L shl 7, 0L)
        AndroidUsbManager.sleepCancellable(2L, isCancelled)
        logger.debug("P4", "Powered on ESP32-P4 flash LDO rail for rev=$revision")
    }

    internal fun checkCancelled(message: String = "Operation cancelled.") {
        if (isCancelled()) {
            throw FlashException(FlashErrorCode.CANCELLED, message)
        }
    }

    @Throws(FlashException::class)
    internal fun readRawSlipPacket(timeoutMs: Int): ByteArray {
        return slipReader.readPacket(transport, timeoutMs, isCancelled)
    }

    @Throws(FlashException::class)
    internal fun sendRawSlipPacket(payload: ByteArray) {
        val encoded = SlipCodec.encodePacket(payload)
        try {
            transport.write(encoded, 5000, isCancelled)
        } catch (e: SerialTransportFailureException) {
            throw FlashException(
                e.errorCode,
                e.message ?: "USB serial write failed: ${e.errorCode.name}",
                e
            )
        } catch (e: IOException) {
            throw FlashException(
                FlashErrorCode.USB_DISCONNECTED,
                "USB serial write failed: ${e.message}",
                e
            )
        }
    }

    fun probePartitionTableErasedSafe(chipInfo: ChipInfo): Boolean? {
        if (chipInfo.isSecureDownloadModeEnabled || !handler.supportsReadFlash(chipInfo.capabilities)) {
            return null
        }
        return try {
            var allErased = true
            handler.readFlash(
                session = this,
                address = chipInfo.capabilities.defaultPartitionTableOffset.toLong(),
                size = 4L
            ) { chunk, len, _, _ ->
                for (i in 0 until len) {
                    if ((chunk[i].toInt() and 0xFF) != 0xFF) {
                        allErased = false
                    }
                }
            }
            allErased
        } catch (e: FlashException) {
            if (e.errorCode == FlashErrorCode.CANCELLED || e.errorCode == FlashErrorCode.USB_DISCONNECTED) {
                throw e
            }
            logger.debug("DETECT", "Erased partition-table probe skipped: ${e.description}")
            null
        }
    }

    @Throws(FlashException::class)
    fun sendCommandChecked(
        command: Int,
        payload: ByteArray,
        checksum: Int = 0,
        timeoutMs: Int = 5000
    ): EspResponse {
        sendRawCommand(command, payload, checksum)
        val resp = readResponseForCommand(command, timeoutMs)
        if (resp.failed) {
            val errDesc = describeErrorCode(resp.statusError)
            throw FlashException(
                mapProtocolError(command, resp.statusError),
                "Command 0x${command.toString(16)} failed: $errDesc (0x${resp.statusError.toString(16)})."
            )
        }
        return resp
    }

    private fun sendRawCommand(command: Int, payload: ByteArray, checksum: Int) {
        val frame = ByteArray(8 + payload.size)
        frame[0] = EspCommand.DIRECTION_REQUEST.toByte()
        frame[1] = (command and 0xFF).toByte()
        ByteUtils.putShortLE(frame, 2, payload.size)
        ByteUtils.putIntLE(frame, 4, checksum)
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, frame, 8, payload.size)
        }
        val encoded = SlipCodec.encodePacket(frame)
        try {
            transport.write(encoded, 5000, isCancelled)
        } catch (e: SerialTransportFailureException) {
            throw FlashException(
                e.errorCode,
                e.message ?: "USB serial write failed: ${e.errorCode.name}",
                e
            )
        } catch (e: IOException) {
            throw FlashException(
                FlashErrorCode.USB_DISCONNECTED,
                "USB serial write failed: ${e.message}",
                e
            )
        }
    }

    private fun readResponseForCommand(expectedCmd: Int, timeoutMs: Int): EspResponse {
        val deadline = System.currentTimeMillis() + timeoutMs.toLong()
        while (true) {
            val remaining = (deadline - System.currentTimeMillis()).toInt()
            if (remaining <= 0) {
                throw FlashException(
                    FlashErrorCode.TRANSFER_TIMEOUT,
                    "Timed out waiting for response to cmd 0x${expectedCmd.toString(16)}."
                )
            }
            val raw = slipReader.readPacket(transport, remaining, isCancelled)
            if (raw.size < 8) continue
            val dir = raw[0].toInt() and 0xFF
            val cmd = raw[1].toInt() and 0xFF
            if (dir != EspCommand.DIRECTION_RESPONSE || cmd != expectedCmd) continue

            val size = ByteUtils.getShortLE(raw, 2)
            val value = ByteUtils.getIntLE(raw, 4).toLong() and 0xFFFFFFFFL
            val bodyLen = raw.size - 8
            val expectedStatusLen = if (handler is StubProtocolHandler || bodyLen < 4) 2 else handler.statusBytesLength
            if (bodyLen < expectedStatusLen || size < expectedStatusLen || size > bodyLen) {
                throw FlashException(
                    FlashErrorCode.PACKET_CORRUPTION,
                    "Malformed response status length ($bodyLen bytes, header size=$size) for cmd 0x${cmd.toString(16)}."
                )
            }
            val dataLen = bodyLen - expectedStatusLen
            val data = if (dataLen > 0) raw.copyOfRange(8, 8 + dataLen) else ByteArray(0)
            val failed = (raw[8 + dataLen].toInt() and 0xFF) != 0
            val statusError = raw[8 + dataLen + 1].toInt() and 0xFF
            return EspResponse(cmd, value, data, failed, statusError)
        }
    }

    companion object {
        const val CHIP_DETECT_MAGIC_REG_ADDR = 0x40001000L

        @JvmStatic
        fun decodeJedecFlashSizeBytes(jedecId: Int): Long {
            val sizeCode = (jedecId ushr 16) and 0xFF
            return when (sizeCode) {
                0x12 -> 256L * 1024L
                0x13 -> 512L * 1024L
                0x14 -> 1L * 1024L * 1024L
                0x15 -> 2L * 1024L * 1024L
                0x16 -> 4L * 1024L * 1024L
                0x17 -> 8L * 1024L * 1024L
                0x18 -> 16L * 1024L * 1024L
                0x19 -> 32L * 1024L * 1024L
                0x1A -> 64L * 1024L * 1024L
                0x1B -> 128L * 1024L * 1024L
                else -> -1L
            }
        }

        private fun describeErrorCode(code: Int): String = when (code) {
            0x05 -> "INVALID_COMMAND"
            0x06 -> "COMMAND_FAILED"
            0x07 -> "INVALID_CRC"
            0x08 -> "FLASH_WRITE_ERR"
            0x09 -> "FLASH_READ_ERR"
            0x0A -> "READ_LENGTH_ERR"
            0x0B -> "DEFLATE_ERROR"
            0xC0 -> "STUB_BAD_DATA_LEN"
            0xC1 -> "STUB_BAD_DATA_CHECKSUM"
            0xC2 -> "STUB_BAD_BLOCKSIZE"
            0xC3 -> "STUB_INVALID_COMMAND"
            0xC4 -> "STUB_FAILED_SPI_OP"
            0xC5 -> "STUB_FAILED_SPI_UNLOCK"
            0xC6 -> "STUB_NOT_IN_FLASH_MODE"
            0xC7 -> "STUB_INFLATE_ERROR"
            0xC8 -> "STUB_NOT_ENOUGH_DATA"
            0xC9 -> "STUB_TOO_MUCH_DATA"
            0xFF -> "STUB_CMD_NOT_IMPLEMENTED"
            else -> "ERR_0x${code.toString(16)}"
        }

        private fun mapProtocolError(command: Int, statusError: Int): FlashErrorCode {
            return when (statusError) {
                0x07, 0xC1 -> FlashErrorCode.PACKET_CORRUPTION
                0xC4, 0xC5, 0x08 -> FlashErrorCode.FLASH_WRITE_FAILED
                0xFF -> FlashErrorCode.UNSUPPORTED_CAPABILITY
                else -> when (command) {
                    EspCommand.SPI_FLASH_MD5 -> FlashErrorCode.FLASH_VERIFY_FAILED
                    else -> FlashErrorCode.FLASH_WRITE_FAILED
                }
            }
        }

        @JvmStatic
        fun buildBootloaderSyncRecoveryAdvice(
            chipName: String? = null,
            bridgeType: BridgeType? = null,
            resetProfile: FlashConfig.ResetProfile = FlashConfig.ResetProfile.AUTO
        ): RecoveryAdvice {
            val normalized = ChipRegistry.normalizeName(chipName)
            val steps = mutableListOf<RecoveryStep>()

            when (normalized) {
                "ESP32" -> {
                    steps += RecoveryStep("Hold the BOOT button (GPIO0 = LOW) and ensure GPIO2 is floating or LOW.")
                    steps += RecoveryStep("While holding BOOT, tap the EN / RST button once, wait 0.5 seconds, then release BOOT.")
                    steps += RecoveryStep("If your DevKit still fails auto-reset, a 1 uF–10 uF capacitor between EN and GND can stabilize DTR/RTS timing.")
                }
                "ESP32-S2" -> {
                    steps += RecoveryStep("Hold the BOOT button (GPIO0 = LOW).")
                    steps += RecoveryStep("Tap RST / CHIP_PU while holding GPIO0, then release GPIO0.")
                    steps += RecoveryStep("If using native USB OTG on ESP32-S2, ensure the USB device re-enumerated into DFU/ROM bootloader mode and grant USB permission.")
                }
                "ESP32-S3" -> {
                    steps += RecoveryStep("Hold the BOOT button (GPIO0 = LOW).")
                    steps += RecoveryStep("Press and release RST / CHIP_PU, wait 0.5 seconds, then release BOOT (GPIO0).")
                    steps += RecoveryStep("Dual-USB S3 boards: confirm your cable is plugged into the UART or USB-JTAG/Serial port rather than an unconfigured OTG-only port.")
                }
                "ESP32-C2", "ESP32-C3" -> {
                    steps += RecoveryStep("Hold the BOOT button (GPIO9 = LOW) with GPIO8 kept HIGH/floating.")
                    steps += RecoveryStep("Tap EN / RST while holding GPIO9, then release GPIO9.")
                }
                "ESP32-C6", "ESP32-H2" -> {
                    steps += RecoveryStep("Hold the BOOT button (GPIO9 = LOW).")
                    steps += RecoveryStep("Press and release CHIP_EN / RST while holding GPIO9, then release GPIO9.")
                }
                "ESP8266" -> {
                    steps += RecoveryStep("Pull GPIO0 LOW and GPIO15 LOW (with GPIO2 HIGH/pulled up).")
                    steps += RecoveryStep("Pulse RST LOW briefly while holding GPIO0 LOW, then release GPIO0.")
                    steps += RecoveryStep("Disconnect any external sensors wired to TX/RX, GPIO0, GPIO2, or GPIO15.")
                }
                "ESP32-P4", "ESP32-C5", "ESP32-C61", "ESP32-H21", "ESP32-H4", "ESP32-S31" -> {
                    steps += RecoveryStep("Hold the board's BOOT / Download Mode strap button.")
                    steps += RecoveryStep("Tap RST / CHIP_EN while holding BOOT, then release BOOT.")
                    steps += RecoveryStep("If the board exposes multiple Type-C connectors, verify you are connected to the USB-Serial/JTAG or UART bridge port.")
                }
                else -> {
                    steps += RecoveryStep("Hold your board's BOOT strap button (GPIO0 on ESP32/S2/S3/8266, GPIO9 on ESP32-C2/C3/C6/H2).")
                    steps += RecoveryStep("While holding BOOT, press and release EN / RST, then release BOOT.")
                }
            }

            when {
                resetProfile == FlashConfig.ResetProfile.NO_RESET ->
                    steps += RecoveryStep("Reset Profile is set to NO_RESET — manual BOOT+RST entry is required before starting Flash or Identify.")
                bridgeType == BridgeType.CH34X ->
                    steps += RecoveryStep("CH340/CH341 bridges can lag on high-capacitance EN pins; try CLASSIC_DTR_RTS or manual BOOT+RST if AUTO fails.")
                bridgeType == BridgeType.ESPRESSIF_CDC ->
                    steps += RecoveryStep("If using native USB Serial/JTAG (0x303A), try Reset Profile USB_SERIAL_JTAG or lower baud rate to 115200 bps.")
                else ->
                    steps += RecoveryStep("Check USB OTG cable power delivery, RX/TX jumpers, or switch Reset Profile in Advanced/Settings.")
            }

            val chipLabel = normalized.ifBlank { "ESP target" }
            val summary = when (normalized) {
                "ESP32", "ESP32-S2", "ESP32-S3", "ESP8266" ->
                    "Enter $chipLabel ROM bootloader manually: hold BOOT (GPIO0), tap EN/RST, then release BOOT and tap Retry."
                "ESP32-C2", "ESP32-C3", "ESP32-C6", "ESP32-H2" ->
                    "Enter $chipLabel ROM bootloader manually: hold BOOT (GPIO9), tap EN/RST, then release BOOT and tap Retry."
                else ->
                    "Put $chipLabel into ROM Download Mode using the BOOT + RST buttons, then tap Retry."
            }
            return RecoveryAdvice(summary = summary, steps = steps)
        }
    }
}
