package com.esp.flash

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.esp.flash.callbacks.FlashListener
import com.esp.flash.chips.ChipCapabilities
import com.esp.flash.chips.ChipRegistry
import com.esp.flash.flash.FlashLayout
import com.esp.flash.flash.FlashSegment
import com.esp.flash.image.FirmwareMetadata
import com.esp.flash.image.FirmwareSource
import com.esp.flash.protocol.EspCommand
import com.esp.flash.protocol.EspProtocolSession
import com.esp.flash.protocol.ProtocolMode
import com.esp.flash.protocol.RomProtocolHandler
import com.esp.flash.protocol.SlipCodec
import com.esp.flash.protocol.SlipStreamReader
import com.esp.flash.protocol.StubProtocolHandler
import com.esp.flash.stubs.StubAssetLoader
import com.esp.flash.usb.BridgeType
import com.esp.flash.usb.SerialTransport
import com.esp.flash.usb.UsbDeviceInfo
import com.esp.flash.FlashConfig
import com.esp.flash.FlashErrorCode
import com.esp.flash.FlashException
import com.esp.flash.FlashProgress
import com.esp.flash.FlashRequest
import com.esp.flash.FlashResult
import com.esp.flash.FlashState
import com.esp.flash.VerificationOutcome
import com.esp.flash.protocol.EspProtocolHandler
import com.esp.flash.util.ByteUtils
import com.esp.flash.util.FlashLogger
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProtocolAndSlipTest {

    private class ScriptedSerialTransport(
        private val rxFrames: MutableList<ByteArray> = mutableListOf(),
        private val maxReadChunkBytes: Int = Int.MAX_VALUE,
        private val eofWhenEmpty: Boolean = false,
        private val autoResponder: ((txDecodedFrame: ByteArray, transport: ScriptedSerialTransport) -> Unit)? = null
    ) : SerialTransport {
        val txPackets = mutableListOf<ByteArray>()
        var baud: Int = 115200
        var failNextSetBaud: Boolean = false
        val baudHistory = mutableListOf<Int>()

        override val currentBaudRate: Int get() = baud
        override val bridgeType: BridgeType = BridgeType.CP210X
        override val vendorId: Int = 0x10C4
        override val productId: Int = 0xEA60

        fun enqueueResponse(
            command: Int,
            value: Long = 0L,
            data: ByteArray = ByteArray(0),
            failed: Boolean = false,
            statusError: Int = 0,
            statusBytesLen: Int = 4
        ) {
            rxFrames += buildEncodedResponse(command, value, data, failed, statusError, statusBytesLen)
        }

        fun buildEncodedResponse(
            command: Int,
            value: Long = 0L,
            data: ByteArray = ByteArray(0),
            failed: Boolean = false,
            statusError: Int = 0,
            statusBytesLen: Int = 4
        ): ByteArray {
            val bodyLen = data.size + statusBytesLen
            val frame = ByteArray(8 + bodyLen)
            frame[0] = EspCommand.DIRECTION_RESPONSE.toByte()
            frame[1] = (command and 0xFF).toByte()
            ByteUtils.putShortLE(frame, 2, bodyLen)
            ByteUtils.putIntLE(frame, 4, value.toInt())
            if (data.isNotEmpty()) {
                System.arraycopy(data, 0, frame, 8, data.size)
            }
            frame[8 + data.size] = if (failed) 1 else 0
            frame[8 + data.size + 1] = (statusError and 0xFF).toByte()
            return SlipCodec.encodePacket(frame)
        }

        fun enqueueRawSlipBytes(raw: ByteArray) {
            rxFrames += raw
        }

        fun decodeFrame(encoded: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            var i = 0
            while (i < encoded.size) {
                val u = encoded[i].toInt() and 0xFF
                if (u == SlipCodec.END) {
                    i++
                    continue
                }
                if (u == SlipCodec.ESC && i + 1 < encoded.size) {
                    val esc = encoded[i + 1].toInt() and 0xFF
                    out.write(if (esc == SlipCodec.ESC_END) SlipCodec.END else SlipCodec.ESC)
                    i += 2
                } else {
                    out.write(u)
                    i++
                }
            }
            return out.toByteArray()
        }

        fun decodeLastTxFrame(): ByteArray = decodeFrame(txPackets.last())

        fun allDecodedTxFrames(): List<ByteArray> = txPackets.map { decodeFrame(it) }

        override fun open(baudRate: Int) {
            baud = baudRate
            baudHistory += baudRate
        }

        override fun setBaudRate(baudRate: Int) {
            if (failNextSetBaud) {
                failNextSetBaud = false
                throw IOException("Simulated host USB baud switch failure")
            }
            baud = baudRate
            baudHistory += baudRate
        }

        override fun write(data: ByteArray, timeoutMs: Int): Int {
            txPackets += data
            autoResponder?.invoke(decodeFrame(data), this)
            return data.size
        }

        override fun read(buffer: ByteArray, timeoutMs: Int): Int {
            if (rxFrames.isEmpty()) return if (eofWhenEmpty) -1 else 0
            val next = rxFrames.removeAt(0)
            val count = minOf(buffer.size, next.size, maxReadChunkBytes)
            System.arraycopy(next, 0, buffer, 0, count)
            if (count < next.size) {
                rxFrames.add(0, next.copyOfRange(count, next.size))
            }
            return count
        }

        override fun purgeBuffers() = Unit
        override fun setDtrRts(dtr: Boolean, rts: Boolean) = Unit
        override fun close() = Unit
    }

    @Test
    fun slipCodecRoundTripsEscapedBytesAndHandlesLeadingDelimiters() {
        val original = byteArrayOf(0x01, 0xC0.toByte(), 0xDB.toByte(), 0x42, 0xC0.toByte(), 0xDC.toByte(), 0xDD.toByte())
        val encoded = SlipCodec.encodePacket(original)
        val extraDelimited = byteArrayOf(0xC0.toByte(), 0xC0.toByte()) + encoded

        val transport = ScriptedSerialTransport().apply { enqueueRawSlipBytes(extraDelimited) }
        val decoded = SlipCodec.readPacket(transport, timeoutMs = 500, isCancelled = { false })
        assertArrayEquals(original, decoded)
    }

    @Test
    fun slipStreamReaderPreservesCoalescedAndSplitFramesWithoutDataLoss() {
        val f1 = byteArrayOf(0x01, 0x08, 0xC0.toByte(), 0xDB.toByte(), 0x55)
        val f2 = byteArrayOf(0x02, 0x13, 0x00, 0xAA.toByte(), 0xDB.toByte(), 0xC0.toByte())
        val f3 = ByteArray(180) { (it and 0xFF).toByte() }
        val stream = SlipCodec.encodePacket(f1) + SlipCodec.encodePacket(f2) + SlipCodec.encodePacket(f3)

        // Case 1: All three frames returned in a SINGLE transport.read()
        val coalescedTransport = ScriptedSerialTransport().apply { enqueueRawSlipBytes(stream) }
        val reader1 = SlipStreamReader()
        assertArrayEquals(f1, reader1.readPacket(coalescedTransport, 200) { false })
        assertArrayEquals(f2, reader1.readPacket(coalescedTransport, 200) { false })
        assertArrayEquals(f3, reader1.readPacket(coalescedTransport, 200) { false })

        // Case 2: Split 1 byte at a time (including splitting inside 0xDB 0xDC and 0xDB 0xDD escape sequences)
        val byteByByteTransport = ScriptedSerialTransport(maxReadChunkBytes = 1).apply {
            enqueueRawSlipBytes("ets Jun  8 2016\r\nrst:0x1 (POWERON_RESET)\r\n".toByteArray(StandardCharsets.US_ASCII))
            enqueueRawSlipBytes(byteArrayOf(0xC0.toByte(), 0xC0.toByte()) + stream)
        }
        val reader2 = SlipStreamReader()
        assertArrayEquals(f1, reader2.readPacket(byteByByteTransport, 500) { false })
        assertArrayEquals(f2, reader2.readPacket(byteByByteTransport, 500) { false })
        assertArrayEquals(f3, reader2.readPacket(byteByByteTransport, 500) { false })
    }

    @Test
    fun slipStreamReaderRecoversAfterOversizeErrorAndFailsFastOnTimeoutOrEof() {
        val reader = SlipStreamReader(maxPacketBytes = 16)
        val transport = ScriptedSerialTransport().apply {
            enqueueRawSlipBytes(SlipCodec.encodePacket(ByteArray(32) { 0x42 }))
            enqueueRawSlipBytes(SlipCodec.encodePacket(byteArrayOf(0x11, 0x22, 0x33)))
        }
        try {
            reader.readPacket(transport, 200) { false }
            fail("Expected PACKET_CORRUPTION for oversized frame")
        } catch (e: FlashException) {
            assertEquals(FlashErrorCode.PACKET_CORRUPTION, e.errorCode)
        }
        // Clean state allows decoding the very next frame cleanly
        assertArrayEquals(byteArrayOf(0x11, 0x22, 0x33), reader.readPacket(transport, 200) { false })

        // Partial frame without closing 0xC0 times out cleanly
        val timeoutTransport = ScriptedSerialTransport().apply {
            enqueueRawSlipBytes(byteArrayOf(0xC0.toByte(), 0x01, 0x02, 0x03))
        }
        try {
            SlipStreamReader().readPacket(timeoutTransport, 30) { false }
            fail("Expected TRANSFER_TIMEOUT")
        } catch (e: FlashException) {
            assertEquals(FlashErrorCode.TRANSFER_TIMEOUT, e.errorCode)
        }

        // Transport EOF throws USB_DISCONNECTED without waiting for full timeout
        val eofTransport = ScriptedSerialTransport(eofWhenEmpty = true)
        try {
            SlipStreamReader().readPacket(eofTransport, 5000) { false }
            fail("Expected USB_DISCONNECTED on EOF")
        } catch (e: FlashException) {
            assertEquals(FlashErrorCode.USB_DISCONNECTED, e.errorCode)
        }
    }

    @Test
    fun espProtocolSessionReadsCoalescedMemEndResponseAndOhaiGreeting() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val loader = StubAssetLoader(context)
        val cap = ChipRegistry.getDefault().findByName("ESP32")!!
        val stubInfo = com.esp.flash.chips.ChipInfo(
            chipName = cap.chipName,
            architecture = cap.architecture,
            chipId = cap.imageChipId,
            chipRevision = 300,
            isChipRevisionKnown = true,
            capabilities = cap,
            detectedFlashSizeBytes = 4L * 1024L * 1024L,
            isFlashSizeReliable = true
        )
        val stubBin = loader.loadStub("esp32.json")
        val textBlocks = (stubBin.textBytes.size + 1799) / 1800
        val dataBlocks = (stubBin.dataBytes.size + 1799) / 1800

        val transport = ScriptedSerialTransport()
        val session = EspProtocolSession(transport, FlashLogger()) { false }

        // TEXT segment: MEM_BEGIN + MEM_DATA*
        transport.enqueueResponse(EspCommand.MEM_BEGIN, statusBytesLen = 4)
        repeat(textBlocks) { transport.enqueueResponse(EspCommand.MEM_DATA, statusBytesLen = 4) }
        // DATA segment: MEM_BEGIN + MEM_DATA*
        if (stubBin.dataBytes.isNotEmpty()) {
            transport.enqueueResponse(EspCommand.MEM_BEGIN, statusBytesLen = 4)
            repeat(dataBlocks) { transport.enqueueResponse(EspCommand.MEM_DATA, statusBytesLen = 4) }
        }
        // Coalesce MEM_END response + OHAI SLIP greeting into ONE buffer!
        val memEndResp = transport.buildEncodedResponse(EspCommand.MEM_END, statusBytesLen = 4)
        val ohaiFrame = SlipCodec.encodePacket("OHAI".toByteArray(StandardCharsets.US_ASCII))
        transport.enqueueRawSlipBytes(memEndResp + ohaiFrame)

        val loaded = session.uploadAndEnterStub(stubInfo, loader)
        assertNotNull(loaded)
        assertEquals(ProtocolMode.RAM_STUB, session.mode)
    }

    @Test
    fun slipCodecRejectsCorruptedEscapeByte() {
        val bad = byteArrayOf(0xC0.toByte(), 0xDB.toByte(), 0x99.toByte(), 0xC0.toByte())
        val transport = ScriptedSerialTransport().apply { enqueueRawSlipBytes(bad) }
        try {
            SlipCodec.readPacket(transport, timeoutMs = 500, isCancelled = { false })
            fail("Expected PACKET_CORRUPTION")
        } catch (e: FlashException) {
            assertEquals(FlashErrorCode.PACKET_CORRUPTION, e.errorCode)
        }
    }

    @Test
    fun slipCodecHonorsCancellation() {
        val transport = ScriptedSerialTransport()
        try {
            SlipCodec.readPacket(transport, timeoutMs = 500, isCancelled = { true })
            fail("Expected CANCELLED")
        } catch (e: FlashException) {
            assertEquals(FlashErrorCode.CANCELLED, e.errorCode)
        }
    }

    @Test
    fun romHandlerVsStubHandlerProtocolDifferences() {
        val rom = RomProtocolHandler(isEsp8266 = false)
        val rom8266 = RomProtocolHandler(isEsp8266 = true)
        val stub = StubProtocolHandler()

        assertEquals(ProtocolMode.ROM_ONLY, rom.mode)
        assertEquals(4, rom.statusBytesLength)
        assertEquals(2, rom8266.statusBytesLength)
        assertEquals(ProtocolMode.RAM_STUB, stub.mode)
        assertEquals(2, stub.statusBytesLength)
        assertFalse(rom8266.supportsFlashMd5(ChipRegistry.getDefault().findByName("ESP8266")!!))
        assertTrue(stub.supportsFlashMd5(ChipRegistry.getDefault().findByName("ESP8266")!!))

        // SPI_ATTACH: ROM sends 8 bytes, Stub sends 4 bytes
        val transport = ScriptedSerialTransport()
        val session = EspProtocolSession(transport, FlashLogger()) { false }

        transport.enqueueResponse(EspCommand.SPI_ATTACH, statusBytesLen = 4)
        rom.attachSpiFlash(session, 0)
        val romAttachFrame = transport.decodeLastTxFrame()
        assertEquals(8, ByteUtils.getShortLE(romAttachFrame, 2))

        transport.enqueueResponse(EspCommand.SPI_ATTACH, statusBytesLen = 2)
        stub.attachSpiFlash(session, 0)
        val stubAttachFrame = transport.decodeLastTxFrame()
        assertEquals(4, ByteUtils.getShortLE(stubAttachFrame, 2))

        // ROM > 16MB blocked
        val s3Cap = ChipRegistry.getDefault().findByName("ESP32-S3")!!
        try {
            rom.flashBegin(session, s3Cap, offset = 16L * 1024L * 1024L, uncompressedSize = 4096L, blockSize = 1024, blockCount = 4, useCompression = true)
            fail("ROM must block >= 16MB addressing")
        } catch (e: FlashException) {
            assertEquals(FlashErrorCode.UNSUPPORTED_CAPABILITY, e.errorCode)
        }

        // ROM eraseFlash blocked, Stub sends ERASE_FLASH
        try {
            rom.eraseFlash(session)
            fail("ROM must reject ERASE_FLASH")
        } catch (e: FlashException) {
            assertEquals(FlashErrorCode.UNSUPPORTED_CAPABILITY, e.errorCode)
        }

        transport.enqueueResponse(EspCommand.ERASE_FLASH, statusBytesLen = 2)
        stub.eraseFlash(session)
        assertEquals(EspCommand.ERASE_FLASH, transport.decodeLastTxFrame()[1].toInt() and 0xFF)

        // Verify ESP32-S31 uses 4-byte status in ROM mode and StubProtocolHandler parses 16 raw MD5 bytes
        val expectedMd5 = "0123456789abcdef0123456789abcdef"
        transport.enqueueResponse(
            EspCommand.SPI_FLASH_MD5,
            data = expectedMd5.toByteArray(StandardCharsets.US_ASCII),
            statusBytesLen = 4
        )
        assertEquals(expectedMd5, rom.computeFlashMd5(session, 0x10000L, 4096L))

        val stubSessionTransport = ScriptedSerialTransport()
        val stubSession = EspProtocolSession(stubSessionTransport, FlashLogger()) { false }
        val stubField = EspProtocolSession::class.java.getDeclaredField("handler").apply { isAccessible = true }
        stubField.set(stubSession, stub)
        val raw16 = ByteArray(16) { idx ->
            expectedMd5.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
        }
        stubSessionTransport.enqueueResponse(EspCommand.SPI_FLASH_MD5, data = raw16, statusBytesLen = 2)
        assertEquals(expectedMd5, stub.computeFlashMd5(stubSession, 0x10000L, 4096L))
    }

    @Test
    fun detectChipProbesGetSecurityInfoFirstAndRecognizesS31() {
        val transport = ScriptedSerialTransport()
        val session = EspProtocolSession(transport, FlashLogger()) { false }

        val secData = ByteArray(20)
        ByteUtils.putIntLE(secData, 0, 0x01)
        ByteUtils.putIntLE(secData, 12, 32)
        ByteUtils.putIntLE(secData, 16, 0x0100)
        transport.enqueueResponse(EspCommand.GET_SECURITY_INFO, data = secData, statusBytesLen = 4)
        transport.enqueueResponse(EspCommand.SPI_ATTACH, statusBytesLen = 4)
        transport.enqueueResponse(EspCommand.READ_REG, value = 0L, statusBytesLen = 4)
        transport.enqueueResponse(EspCommand.READ_REG, value = 0L, statusBytesLen = 4)
        repeat(6) { transport.enqueueResponse(EspCommand.WRITE_REG, statusBytesLen = 4) }
        transport.enqueueResponse(EspCommand.READ_REG, value = 0L, statusBytesLen = 4)
        transport.enqueueResponse(EspCommand.READ_REG, value = 0x001740EFL, statusBytesLen = 4)
        transport.enqueueResponse(EspCommand.WRITE_REG, statusBytesLen = 4)
        transport.enqueueResponse(EspCommand.WRITE_REG, statusBytesLen = 4)

        val info = session.detectChip(ChipRegistry.getDefault())
        assertEquals("ESP32-S31", info.chipName)
        assertEquals("GET_SECURITY_INFO", info.detectionSource)
        assertTrue(info.isSecureBootEnabled)
        assertEquals(8L * 1024L * 1024L, info.detectedFlashSizeBytes)
        val firstCmd = SlipCodec.readPacket(
            ScriptedSerialTransport().apply { enqueueRawSlipBytes(transport.txPackets.first()) },
            timeoutMs = 100,
            isCancelled = { false }
        )[1].toInt() and 0xFF
        assertEquals(EspCommand.GET_SECURITY_INFO, firstCmd)
    }

    @Test
    fun detectChipFallsBackToMagicRegisterAndRejectsUnsupportedE22() {
        val transport = ScriptedSerialTransport()
        val session = EspProtocolSession(transport, FlashLogger()) { false }

        transport.enqueueResponse(EspCommand.GET_SECURITY_INFO, failed = true, statusError = 0x05, statusBytesLen = 4)
        transport.enqueueResponse(EspCommand.READ_REG, value = 0x9L, statusBytesLen = 4)
        transport.enqueueResponse(EspCommand.SPI_ATTACH, failed = true, statusError = 0x06, statusBytesLen = 4)

        val info = session.detectChip(ChipRegistry.getDefault())
        assertEquals("ESP32-S3", info.chipName)
        assertEquals("MAGIC_REGISTER", info.detectionSource)

        val e22 = ChipRegistry.getDefault().findByName("ESP32-E22")!!
        assertFalse(e22.isSupportedByEngine)
        assertTrue(e22.unsupportedReason?.contains("esp-flasher-stub", ignoreCase = true) == true)
    }

    @Test
    fun romAndStubFlashBeginEraseCalculationsRespectProtocolRules() {
        val rom = RomProtocolHandler(isEsp8266 = false, chipName = "ESP32-S3")
        val romEsp32 = RomProtocolHandler(isEsp8266 = false, chipName = "ESP32")
        val rom8266 = RomProtocolHandler(isEsp8266 = true, chipName = "ESP8266")
        val stub = StubProtocolHandler()
        val s3Cap = ChipRegistry.getDefault().findByName("ESP32-S3")!!
        val esp32Cap = ChipRegistry.getDefault().findByName("ESP32")!!
        val esp8266Cap = ChipRegistry.getDefault().findByName("ESP8266")!!

        val transport = ScriptedSerialTransport()
        val session = EspProtocolSession(transport, FlashLogger()) { false }

        // 1. ESP32-S3 ROM: supports deflate & rounds to 4 KB sector granularity (10_000 -> 12_288), NOT 64 KB
        transport.enqueueResponse(EspCommand.FLASH_DEFL_BEGIN, statusBytesLen = 4)
        val s3DidDeflate = rom.flashBegin(session, s3Cap, offset = 0x1000L, uncompressedSize = 10_000L, blockSize = 1024, blockCount = 10, useCompression = true)
        assertTrue(s3DidDeflate)
        val s3Begin = transport.decodeLastTxFrame()
        assertEquals(EspCommand.FLASH_DEFL_BEGIN, s3Begin[1].toInt() and 0xFF)
        assertEquals(12_288, ByteUtils.getIntLE(s3Begin, 8))

        // 2. Classic ESP32 ROM: disables deflate -> falls back to FLASH_BEGIN with 4 KB sector rounding (12_288)
        transport.enqueueResponse(EspCommand.FLASH_BEGIN, statusBytesLen = 4)
        val esp32DidDeflate = romEsp32.flashBegin(session, esp32Cap, offset = 0x1000L, uncompressedSize = 10_000L, blockSize = 1024, blockCount = 10, useCompression = true)
        assertFalse(esp32DidDeflate)
        assertFalse(romEsp32.supportsFlashMd5(esp32Cap))
        val esp32Begin = transport.decodeLastTxFrame()
        assertEquals(EspCommand.FLASH_BEGIN, esp32Begin[1].toInt() and 0xFF)
        assertEquals(12_288, ByteUtils.getIntLE(esp32Begin, 8))

        // 3. ESP8266 ROM: uses dedicated computeEsp8266RomEraseSize() formula
        transport.enqueueResponse(EspCommand.FLASH_BEGIN, statusBytesLen = 2)
        val esp8266DidDeflate = rom8266.flashBegin(session, esp8266Cap, offset = 0x0L, uncompressedSize = 10_000L, blockSize = 1024, blockCount = 10, useCompression = true)
        assertFalse(esp8266DidDeflate)
        val esp8266Begin = transport.decodeLastTxFrame()
        assertEquals(EspCommand.FLASH_BEGIN, esp8266Begin[1].toInt() and 0xFF)
        assertEquals(8192, ByteUtils.getIntLE(esp8266Begin, 8)) // 3 sectors < 32 => ((3+1)/2)*4096 = 8192

        // 4. Stub: uses exact uncompressed size (10_000) for FLASH_DEFL_BEGIN
        transport.enqueueResponse(EspCommand.FLASH_DEFL_BEGIN, statusBytesLen = 2)
        assertTrue(stub.flashBegin(session, esp32Cap, offset = 0x10000L, uncompressedSize = 10_000L, blockSize = 16384, blockCount = 1, useCompression = true))
        val stubBegin = transport.decodeLastTxFrame()
        assertEquals(10_000, ByteUtils.getIntLE(stubBegin, 8))
    }

    @Test
    fun esp8266RomRejectsExplicitMd5BeforeWritingAndMarksAutoUnsupported() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val payload = ByteArray(1025) { (it and 0x7F).toByte() }
        val device = UsbDeviceInfo(
            vendorId = 0x10C4,
            productId = 0xEA60,
            deviceName = "/dev/bus/usb/001/010",
            productName = "CP2102",
            bridgeType = BridgeType.CP210X,
            permissionGrantedOverride = true
        )

        fun buildEsp8266RomTransport(): ScriptedSerialTransport {
            lateinit var tr: ScriptedSerialTransport
            tr = ScriptedSerialTransport { frame, self ->
                val cmd = frame[1].toInt() and 0xFF
                when (cmd) {
                    EspCommand.GET_SECURITY_INFO ->
                        self.enqueueResponse(cmd, failed = true, statusError = 0x05, statusBytesLen = 2)
                    EspCommand.READ_REG -> {
                        val addr = ByteUtils.getIntLE(frame, 8).toLong() and 0xFFFFFFFFL
                        if (addr == EspProtocolSession.CHIP_DETECT_MAGIC_REG_ADDR) {
                            self.enqueueResponse(cmd, value = 0xFFF0C101L, statusBytesLen = 4)
                        } else {
                            self.enqueueResponse(cmd, value = 0L, statusBytesLen = 2)
                        }
                    }
                    else -> self.enqueueResponse(cmd, statusBytesLen = 2)
                }
            }
            return tr
        }

        // 1. Explicit VerificationMode.MD5 in ESP8266 ROM_ONLY -> must reject BEFORE FLASH_BEGIN
        val explicitTransport = buildEsp8266RomTransport()
        val managerExplicit = EspFlashManager(
            context,
            FlashConfig(useStub = false, autoBaudSwitch = false, verificationMode = FlashConfig.VerificationMode.MD5)
        ) { _, baud -> explicitTransport.apply { open(baud) } }

        val err = runFlashAndExpectError(
            managerExplicit,
            FlashRequest.Builder()
                .setDevice(device)
                .setLayout(FlashLayout(listOf(FlashSegment(FirmwareSource.fromBytes(payload, "fw.bin"), 0x0L)), "ESP8266"))
                .setExpectedChipName("ESP8266")
                .build()
        )
        managerExplicit.close()
        assertEquals(FlashErrorCode.UNSUPPORTED_CAPABILITY, err.errorCode)
        val explicitCmds = explicitTransport.allDecodedTxFrames().map { it[1].toInt() and 0xFF }
        assertFalse(explicitCmds.contains(EspCommand.FLASH_BEGIN))
        assertFalse(explicitCmds.contains(EspCommand.SPI_FLASH_MD5))

        // 2. VerificationMode.AUTO in ESP8266 ROM_ONLY -> flashes with 1024B blocks, never claims verified
        val autoTransport = buildEsp8266RomTransport()
        val managerAuto = EspFlashManager(
            context,
            FlashConfig(useStub = false, autoBaudSwitch = false, verificationMode = FlashConfig.VerificationMode.AUTO, useCompression = false)
        ) { _, baud -> autoTransport.apply { open(baud) } }

        val result = runFlashAndExpectComplete(
            managerAuto,
            FlashRequest.Builder()
                .setDevice(device)
                .setLayout(FlashLayout(listOf(FlashSegment(FirmwareSource.fromBytes(payload, "fw.bin"), 0x0L)), "ESP8266"))
                .setExpectedChipName("ESP8266")
                .build()
        )
        managerAuto.close()
        assertEquals(FlashResult.Status.FLASH_SUCCESS_WITHOUT_VERIFICATION, result.status)
        assertEquals(VerificationOutcome.VERIFICATION_UNSUPPORTED, result.verificationOutcome)
        assertEquals("UNSUPPORTED", result.verificationMethodUsed)
        assertFalse(result.segmentSummaries.first().isVerified)

        val autoFrames = autoTransport.allDecodedTxFrames()
        assertFalse(autoFrames.any { (it[1].toInt() and 0xFF) == EspCommand.SPI_FLASH_MD5 })
        val flashBegin = autoFrames.first { (it[1].toInt() and 0xFF) == EspCommand.FLASH_BEGIN }
        assertEquals(1024, ByteUtils.getIntLE(flashBegin, 8 + 8)) // ROM write block size 0x400
        assertEquals(2, ByteUtils.getIntLE(flashBegin, 8 + 4)) // 1025 bytes => 2 ROM blocks
        val dataFrames = autoFrames.filter { (it[1].toInt() and 0xFF) == EspCommand.FLASH_DATA }
        assertEquals(2, dataFrames.size)
        // Final padded block must be 1024 bytes with 0xFF padding at offset 1..1023
        val secondPayloadLen = ByteUtils.getIntLE(dataFrames[1], 8)
        assertEquals(1024, secondPayloadLen)
        assertEquals(payload[1024], dataFrames[1][8 + 16])
        assertEquals(0xFF.toByte(), dataFrames[1][8 + 16 + 1])
    }

    @Test
    fun espFlashManagerWritesStubBlocks16KiBAndFinalizesEachSegmentBeforeMd5() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val seg1 = ByteArray(16_385) { (it * 3 + 1).toByte() } // 16KiB + 1 byte boundary
        val seg2 = ByteArray(4_096) { (it * 7 + 5).toByte() }
        val expectedMd5Map = mapOf(
            0x1000L to ByteUtils.toHex(MessageDigest.getInstance("MD5").digest(seg1)),
            0x10000L to ByteUtils.toHex(MessageDigest.getInstance("MD5").digest(seg2))
        )

        val transport = ScriptedSerialTransport { frame, self ->
            val cmd = frame[1].toInt() and 0xFF
            when (cmd) {
                EspCommand.GET_SECURITY_INFO -> {
                    val sec = ByteArray(20)
                    ByteUtils.putIntLE(sec, 12, 9) // ESP32-S3
                    ByteUtils.putIntLE(sec, 16, 0x0001)
                    self.enqueueResponse(cmd, data = sec, statusBytesLen = 4)
                }
                EspCommand.MEM_END -> {
                    self.enqueueResponse(cmd, statusBytesLen = 4)
                    self.enqueueRawSlipBytes(SlipCodec.encodePacket("OHAI".toByteArray(StandardCharsets.US_ASCII)))
                }
                EspCommand.SPI_FLASH_MD5 -> {
                    val addr = ByteUtils.getIntLE(frame, 8).toLong() and 0xFFFFFFFFL
                    val md5Hex = expectedMd5Map.getValue(addr)
                    val raw16 = ByteArray(16) { i -> md5Hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
                    self.enqueueResponse(cmd, data = raw16, statusBytesLen = 2)
                }
                else -> self.enqueueResponse(cmd, statusBytesLen = 2)
            }
        }

        val device = UsbDeviceInfo(
            vendorId = 0x303A,
            productId = 0x1001,
            deviceName = "/dev/bus/usb/001/020",
            productName = "ESP32-S3",
            bridgeType = BridgeType.ESPRESSIF_CDC,
            permissionGrantedOverride = true
        )

        val manager = EspFlashManager(
            context,
            FlashConfig(
                useStub = true,
                autoBaudSwitch = false,
                useCompression = false,
                verificationMode = FlashConfig.VerificationMode.MD5,
                rebootAfterFlash = true
            )
        ) { _, baud -> transport.apply { open(baud) } }

        val result = runFlashAndExpectComplete(
            manager,
            FlashRequest.Builder()
                .setDevice(device)
                .setLayout(
                    FlashLayout(
                        listOf(
                            FlashSegment(FirmwareSource.fromBytes(seg1, "bootloader.bin"), 0x1000L),
                            FlashSegment(FirmwareSource.fromBytes(seg2, "app.bin"), 0x10000L)
                        ),
                        "ESP32-S3"
                    )
                )
                .setExpectedChipName("ESP32-S3")
                .build()
        )
        manager.close()

        assertEquals(FlashResult.Status.FLASH_SUCCESS, result.status)
        assertEquals(VerificationOutcome.VERIFIED, result.verificationOutcome)
        assertEquals("RAM_STUB", result.executionMode)

        val frames = transport.allDecodedTxFrames()
        val begins = frames.filter { (it[1].toInt() and 0xFF) == EspCommand.FLASH_BEGIN }
        assertEquals(2, begins.size)
        assertEquals(16_384, ByteUtils.getIntLE(begins[0], 8 + 8)) // Stub write block size 0x4000
        assertEquals(2, ByteUtils.getIntLE(begins[0], 8 + 4)) // 16385 => 2 stub blocks
        assertEquals(1, ByteUtils.getIntLE(begins[1], 8 + 4)) // 4096 => 1 stub block

        // Verify exact sequencing per segment: FLASH_BEGIN -> FLASH_DATA* -> FLASH_END(stayInLoader=1) -> SPI_FLASH_MD5
        val seq = frames.map { it[1].toInt() and 0xFF }.filter {
            it == EspCommand.FLASH_BEGIN || it == EspCommand.FLASH_END || it == EspCommand.SPI_FLASH_MD5
        }
        assertEquals(
            listOf(
                EspCommand.FLASH_BEGIN,
                EspCommand.FLASH_END,
                EspCommand.SPI_FLASH_MD5,
                EspCommand.FLASH_BEGIN,
                EspCommand.FLASH_END,
                EspCommand.SPI_FLASH_MD5
            ),
            seq
        )
        // Both per-segment FLASH_END frames before MD5 must pass stayInLoader=1
        val endFrames = frames.filter { (it[1].toInt() and 0xFF) == EspCommand.FLASH_END }
        assertEquals(1, ByteUtils.getIntLE(endFrames[0], 8))
        assertEquals(1, ByteUtils.getIntLE(endFrames[1], 8))
    }

    @Test
    fun changeBaudRateRollsBackHostBaudAndFailsWhenSetBaudThrows() {
        val transport = ScriptedSerialTransport()
        val session = EspProtocolSession(transport, FlashLogger()) { false }
        transport.open(115200)
        transport.enqueueResponse(EspCommand.CHANGE_BAUDRATE, statusBytesLen = 4)
        transport.failNextSetBaud = true

        try {
            session.changeBaudRate(460800)
            fail("Expected USB_CONNECTION_FAILED")
        } catch (e: FlashException) {
            assertEquals(FlashErrorCode.USB_CONNECTION_FAILED, e.errorCode)
            assertEquals(115200, transport.currentBaudRate)
            assertEquals(listOf(115200, 115200), transport.baudHistory)
        }
    }

    @Test
    fun uploadAndEnterStubWithPluginSendsCorrectOrderAndAbortsBeforeMemEndOnBlockFailure() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val loader = StubAssetLoader(context)
        val c2Cap = ChipRegistry.getDefault().findByName("ESP32-C2")!!
        val c2Info = com.esp.flash.chips.ChipInfo(
            chipName = c2Cap.chipName,
            architecture = c2Cap.architecture,
            chipId = c2Cap.imageChipId,
            chipRevision = 100,
            isChipRevisionKnown = true,
            capabilities = c2Cap,
            detectedFlashSizeBytes = 4L * 1024L * 1024L,
            isFlashSizeReliable = true
        )

        val transport = ScriptedSerialTransport { frame, self ->
            val cmd = frame[1].toInt() and 0xFF
            when (cmd) {
                EspCommand.MEM_END -> {
                    self.enqueueResponse(cmd, statusBytesLen = 4)
                    self.enqueueRawSlipBytes(SlipCodec.encodePacket("OHAI".toByteArray(StandardCharsets.US_ASCII)))
                }
                else -> self.enqueueResponse(cmd, statusBytesLen = 4)
            }
        }
        val session = EspProtocolSession(transport, FlashLogger()) { false }
        val loaded = session.uploadAndEnterStub(c2Info, loader, requestedPlugins = listOf("spi"))!!
        assertEquals(ProtocolMode.RAM_STUB, session.mode)

        val memBegins = transport.allDecodedTxFrames()
            .filter { (it[1].toInt() and 0xFF) == EspCommand.MEM_BEGIN }
            .map { ByteUtils.getIntLE(it, 8 + 12).toLong() and 0xFFFFFFFFL }
        val c2Spi = loaded.plugins.getValue("spi")
        // Verify exact upload sequence: base.text -> plugin.spi.text -> base.data+fpt+bss
        assertEquals(listOf(loaded.textStart, c2Spi.textStart, loaded.dataStart), memBegins)

        // Abort before MEM_END if any MEM_DATA block returns failure
        val failTransport = ScriptedSerialTransport { frame, self ->
            val cmd = frame[1].toInt() and 0xFF
            if (cmd == EspCommand.MEM_DATA) {
                self.enqueueResponse(cmd, failed = true, statusError = 0x07, statusBytesLen = 4)
            } else {
                self.enqueueResponse(cmd, statusBytesLen = 4)
            }
        }
        val failSession = EspProtocolSession(failTransport, FlashLogger()) { false }
        try {
            failSession.uploadAndEnterStub(c2Info, loader, requestedPlugins = listOf("spi"))
            fail("Expected abort on MEM_DATA failure")
        } catch (e: FlashException) {
            assertEquals(FlashErrorCode.PACKET_CORRUPTION, e.errorCode)
        }
        val sentCmds = failTransport.allDecodedTxFrames().map { it[1].toInt() and 0xFF }
        assertFalse("MEM_END must NOT run after incomplete stub upload", sentCmds.contains(EspCommand.MEM_END))
    }

    @Test
    fun p4AndC2RevisionDecodeEfuseFirstSmallApiVersionSafeAndSdmGuardsRegisters() {
        val reg = ChipRegistry.getDefault()
        val loader = StubAssetLoader(ApplicationProvider.getApplicationContext())

        // 1. ESP32-P4 with GET_SECURITY_INFO returning small ecoVersion=1 MUST still read eFuse (v1.3 -> esp32p4-rev1.json)
        val p4Rev13Transport = ScriptedSerialTransport { frame, self ->
            val cmd = frame[1].toInt() and 0xFF
            when (cmd) {
                EspCommand.GET_SECURITY_INFO -> {
                    val sec = ByteArray(20)
                    ByteUtils.putIntLE(sec, 12, 18) // ESP32-P4
                    ByteUtils.putIntLE(sec, 16, 1) // small API/eco int should NOT bypass eFuse!
                    self.enqueueResponse(cmd, data = sec, statusBytesLen = 4)
                }
                EspCommand.READ_REG -> {
                    val addr = ByteUtils.getIntLE(frame, 8).toLong() and 0xFFFFFFFFL
                    when (addr) {
                        0x5012D050L -> self.enqueueResponse(cmd, value = (1L shl 22) or (3L shl 18), statusBytesLen = 4) // major lo=1, minor=3
                        0x5012D054L -> self.enqueueResponse(cmd, value = 0L, statusBytesLen = 4)
                        0x5008D058L -> self.enqueueResponse(cmd, value = 0x001840EFL, statusBytesLen = 4) // 16MB JEDEC
                        else -> self.enqueueResponse(cmd, value = 0L, statusBytesLen = 4)
                    }
                }
                else -> self.enqueueResponse(cmd, statusBytesLen = 4)
            }
        }
        val p4Rev13 = EspProtocolSession(p4Rev13Transport, FlashLogger()) { false }.detectChip(reg)
        assertTrue(p4Rev13.isChipRevisionKnown)
        assertEquals(103, p4Rev13.chipRevision)
        assertEquals("esp32p4-rev1.json", loader.resolveStubFileName(p4Rev13.capabilities, p4Rev13.chipRevision, p4Rev13.isChipRevisionKnown))

        // 2. ESP32-P4 v3.2 reads eFuse (302) -> triggers powerOnFlashEsp32P4 & selects esp32p4.json
        val p4Rev32RegReads = mutableListOf<Long>()
        val p4Rev32Transport = ScriptedSerialTransport { frame, self ->
            val cmd = frame[1].toInt() and 0xFF
            when (cmd) {
                EspCommand.GET_SECURITY_INFO -> {
                    val sec = ByteArray(20)
                    ByteUtils.putIntLE(sec, 12, 18)
                    ByteUtils.putIntLE(sec, 16, 1)
                    self.enqueueResponse(cmd, data = sec, statusBytesLen = 4)
                }
                EspCommand.READ_REG -> {
                    val addr = ByteUtils.getIntLE(frame, 8).toLong() and 0xFFFFFFFFL
                    p4Rev32RegReads += addr
                    when (addr) {
                        0x5012D050L -> self.enqueueResponse(cmd, value = (3L shl 22) or (2L shl 18), statusBytesLen = 4) // major=3, minor=2
                        0x5012D054L -> self.enqueueResponse(cmd, value = 0L, statusBytesLen = 4)
                        0x5012D034L -> self.enqueueResponse(cmd, value = 1L shl 16, statusBytesLen = 4) // LDO already latched
                        0x5008D058L -> self.enqueueResponse(cmd, value = 0x001840EFL, statusBytesLen = 4)
                        else -> self.enqueueResponse(cmd, value = 0L, statusBytesLen = 4)
                    }
                }
                else -> self.enqueueResponse(cmd, statusBytesLen = 4)
            }
        }
        val p4Rev32 = EspProtocolSession(p4Rev32Transport, FlashLogger()) { false }.detectChip(reg)
        assertEquals(302, p4Rev32.chipRevision)
        assertEquals("esp32p4.json", loader.resolveStubFileName(p4Rev32.capabilities, p4Rev32.chipRevision, p4Rev32.isChipRevisionKnown))
        assertTrue(p4Rev32RegReads.contains(0x5012D034L))

        // 3. ESP32-P4 in Secure Download Mode (flags=0x04, ecoVersion=3): MUST NOT issue READ_REG or WRITE_REG
        val sdmTransport = ScriptedSerialTransport { frame, self ->
            val cmd = frame[1].toInt() and 0xFF
            if (cmd == EspCommand.GET_SECURITY_INFO) {
                val sec = ByteArray(20)
                ByteUtils.putIntLE(sec, 0, 0x04) // SECURE_DOWNLOAD_MODE
                ByteUtils.putIntLE(sec, 12, 18) // P4
                ByteUtils.putIntLE(sec, 16, 3) // small integer cannot spoof rev3 or <300
                self.enqueueResponse(cmd, data = sec, statusBytesLen = 4)
            } else {
                fail("Unexpected command 0x${cmd.toString(16)} during P4 Secure Download Mode")
            }
        }
        val p4Sdm = EspProtocolSession(sdmTransport, FlashLogger()) { false }.detectChip(reg)
        assertTrue(p4Sdm.isSecureDownloadModeEnabled)
        assertFalse(p4Sdm.isChipRevisionKnown)
        val sdmCmds = sdmTransport.allDecodedTxFrames().map { it[1].toInt() and 0xFF }
        assertEquals(listOf(EspCommand.GET_SECURITY_INFO), sdmCmds)

        // 4. ESP32-C2 reads eFuse word3 at 0x6000884C (efuseBase + 0x40 + 12) -> rev 0 disables stub
        val c2Transport = ScriptedSerialTransport { frame, self ->
            val cmd = frame[1].toInt() and 0xFF
            when (cmd) {
                EspCommand.GET_SECURITY_INFO -> {
                    val sec = ByteArray(20)
                    ByteUtils.putIntLE(sec, 12, 12) // ESP32-C2
                    ByteUtils.putIntLE(sec, 16, 0)
                    self.enqueueResponse(cmd, data = sec, statusBytesLen = 4)
                }
                EspCommand.READ_REG -> {
                    val addr = ByteUtils.getIntLE(frame, 8).toLong() and 0xFFFFFFFFL
                    when (addr) {
                        0x6000884CL -> self.enqueueResponse(cmd, value = 0L, statusBytesLen = 4) // major=0, minor=0
                        0x60002058L -> self.enqueueResponse(cmd, value = 0x001540EFL, statusBytesLen = 4)
                        else -> self.enqueueResponse(cmd, value = 0L, statusBytesLen = 4)
                    }
                }
                else -> self.enqueueResponse(cmd, statusBytesLen = 4)
            }
        }
        val c2Rev0 = EspProtocolSession(c2Transport, FlashLogger()) { false }.detectChip(reg)
        assertTrue(c2Rev0.isChipRevisionKnown)
        assertEquals(0, c2Rev0.chipRevision)
        assertNull(loader.resolveStubFileName(c2Rev0.capabilities, c2Rev0.chipRevision, c2Rev0.isChipRevisionKnown))
    }

    @Test
    fun detectChipRejectsE22AndEnforcesS31SecurityInfoAndReservedNotes() {
        val reg = ChipRegistry.getDefault()
        val transport = ScriptedSerialTransport()
        val secData = ByteArray(20)
        ByteUtils.putIntLE(secData, 12, 31) // ESP32-E22 securityChipId
        transport.enqueueResponse(EspCommand.GET_SECURITY_INFO, data = secData, statusBytesLen = 4)
        val session = EspProtocolSession(transport, FlashLogger()) { false }
        try {
            session.detectChip(reg)
            fail("Expected UNSUPPORTED_CHIP for ESP32-E22")
        } catch (e: FlashException) {
            assertEquals(FlashErrorCode.UNSUPPORTED_CHIP, e.errorCode)
        }

        val s31 = reg.findByName("ESP32-S31")!!
        assertTrue(s31.magicValues.isEmpty())
        assertEquals(0x2000L, s31.reservedLowAddressEnd)
        assertNotNull(s31.unverifiedPreviewNotes)
    }

    @Test
    fun classicEsp32RomMultiSegmentFlashesSafelyAndVerifiesViaReadFlashSlow() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val bootloader = ByteArray(5_000) { (it * 5 + 3).toByte() }
        val partTable = ByteArray(3_072) { (it * 11 + 7).toByte() }
        val app = ByteArray(2_048) { (it * 17 + 9).toByte() }

        // Emulate 128 KB SPI flash array on target
        val flashMem = ByteArray(128 * 1024) { 0xFF.toByte() }
        var currentFlashOffset = 0L
        var activeWrittenBytes = ByteArrayOutputStream()

        val transport = ScriptedSerialTransport { frame, self ->
            val cmd = frame[1].toInt() and 0xFF
            when (cmd) {
                EspCommand.GET_SECURITY_INFO ->
                    self.enqueueResponse(cmd, failed = true, statusError = 0x05, statusBytesLen = 4)
                EspCommand.READ_REG -> {
                    val addr = ByteUtils.getIntLE(frame, 8).toLong() and 0xFFFFFFFFL
                    val value = when (addr) {
                        EspProtocolSession.CHIP_DETECT_MAGIC_REG_ADDR -> 0x00F01D83L // Classic ESP32
                        0x3FF42080L -> 0x001640EFL // JEDEC 4MB
                        else -> 0L
                    }
                    self.enqueueResponse(cmd, value = value, statusBytesLen = 4)
                }
                EspCommand.FLASH_BEGIN -> {
                    val eraseSize = ByteUtils.getIntLE(frame, 8).toLong() and 0xFFFFFFFFL
                    val offset = ByteUtils.getIntLE(frame, 8 + 12).toLong() and 0xFFFFFFFFL
                    // Simulate ROM erasing [offset .. offset + eraseSize)
                    for (i in offset.toInt() until minOf(flashMem.size, (offset + eraseSize).toInt())) {
                        flashMem[i] = 0xFF.toByte()
                    }
                    currentFlashOffset = offset
                    activeWrittenBytes = ByteArrayOutputStream()
                    self.enqueueResponse(cmd, statusBytesLen = 4)
                }
                EspCommand.FLASH_DATA -> {
                    val dataSize = ByteUtils.getIntLE(frame, 8)
                    val seq = ByteUtils.getIntLE(frame, 8 + 4)
                    val chunkStart = 8 + 16
                    val chunk = frame.copyOfRange(chunkStart, chunkStart + dataSize)
                    val writePos = (currentFlashOffset + seq.toLong() * dataSize.toLong()).toInt()
                    System.arraycopy(chunk, 0, flashMem, writePos, dataSize)
                    activeWrittenBytes.write(chunk)
                    self.enqueueResponse(cmd, statusBytesLen = 4)
                }
                EspCommand.READ_FLASH_ROM -> {
                    val addr = ByteUtils.getIntLE(frame, 8)
                    val len = ByteUtils.getIntLE(frame, 8 + 4)
                    val slice = flashMem.copyOfRange(addr, addr + len)
                    self.enqueueResponse(cmd, data = slice, statusBytesLen = 4)
                }
                else -> self.enqueueResponse(cmd, statusBytesLen = 4)
            }
        }

        val device = UsbDeviceInfo(
            vendorId = 0x10C4,
            productId = 0xEA60,
            deviceName = "/dev/bus/usb/001/030",
            productName = "CP2102 Classic ESP32",
            bridgeType = BridgeType.CP210X,
            permissionGrantedOverride = true
        )

        val manager = EspFlashManager(
            context,
            FlashConfig(
                useStub = false,
                autoBaudSwitch = false,
                useCompression = true, // Must fall back cleanly on classic ESP32 ROM
                verificationMode = FlashConfig.VerificationMode.AUTO,
                rebootAfterFlash = true
            )
        ) { _, baud -> transport.apply { open(baud) } }

        val result = runFlashAndExpectComplete(
            manager,
            FlashRequest.Builder()
                .setDevice(device)
                .setLayout(
                    FlashLayout(
                        listOf(
                            FlashSegment(FirmwareSource.fromBytes(bootloader, "bootloader.bin"), 0x1000L),
                            FlashSegment(FirmwareSource.fromBytes(partTable, "partition-table.bin"), 0x8000L),
                            FlashSegment(FirmwareSource.fromBytes(app, "app.bin"), 0x10000L)
                        ),
                        "ESP32"
                    )
                )
                .setExpectedChipName("ESP32")
                .build()
        )
        manager.close()

        assertEquals(FlashResult.Status.FLASH_SUCCESS, result.status)
        assertEquals(VerificationOutcome.VERIFIED, result.verificationOutcome)
        assertEquals("READBACK", result.verificationMethodUsed)
        assertEquals(3, result.segmentSummaries.size)
        assertTrue(result.segmentSummaries.all { it.isVerified })

        // Verify previously written adjacent segments survived subsequent segment erases!
        assertArrayEquals(bootloader, flashMem.copyOfRange(0x1000, 0x1000 + bootloader.size))
        assertArrayEquals(partTable, flashMem.copyOfRange(0x8000, 0x8000 + partTable.size))
        assertArrayEquals(app, flashMem.copyOfRange(0x10000, 0x10000 + app.size))

        val cmds = transport.allDecodedTxFrames().map { it[1].toInt() and 0xFF }
        assertFalse(cmds.contains(EspCommand.FLASH_DEFL_BEGIN))
        assertFalse(cmds.contains(EspCommand.SPI_FLASH_MD5))
        assertTrue(cmds.contains(EspCommand.READ_FLASH_ROM))
    }

    @Test
    fun stubReadFlashProtocolValidatesChunksAckAndMd5() {
        val stub = StubProtocolHandler()
        val expectedData = ByteArray(4096 + 100) { (it * 13 + 5).toByte() }
        val expectedMd5 = MessageDigest.getInstance("MD5").digest(expectedData)
        val receivedAcks = mutableListOf<Int>()

        val transport = ScriptedSerialTransport { frame, self ->
            if (frame.size == 4) {
                val acked = ByteUtils.getIntLE(frame, 0)
                receivedAcks += acked
                if (acked == 4096) {
                    self.enqueueRawSlipBytes(SlipCodec.encodePacket(expectedData.copyOfRange(4096, expectedData.size)))
                } else if (acked == expectedData.size) {
                    self.enqueueRawSlipBytes(SlipCodec.encodePacket(expectedMd5))
                }
            } else if ((frame[1].toInt() and 0xFF) == EspCommand.READ_FLASH_STUB) {
                assertEquals(16, ByteUtils.getShortLE(frame, 2))
                self.enqueueResponse(EspCommand.READ_FLASH_STUB, statusBytesLen = 2)
                self.enqueueRawSlipBytes(SlipCodec.encodePacket(expectedData.copyOfRange(0, 4096)))
            }
        }

        val session = EspProtocolSession(transport, FlashLogger()) { false }
        val out = ByteArrayOutputStream()
        stub.readFlash(session, 0x1000000L, expectedData.size.toLong()) { chunk, len, _, _ ->
            out.write(chunk, 0, len)
        }
        assertArrayEquals(expectedData, out.toByteArray())
        assertEquals(listOf(4096, expectedData.size), receivedAcks)

        // Scaled erase timeouts respect 1MB..32MB bounds
        val t1Mb = EspProtocolHandler.computeFullEraseTimeoutMs(1L * 1024L * 1024L)
        val t4Mb = EspProtocolHandler.computeFullEraseTimeoutMs(4L * 1024L * 1024L)
        val t16Mb = EspProtocolHandler.computeFullEraseTimeoutMs(16L * 1024L * 1024L)
        val t32Mb = EspProtocolHandler.computeFullEraseTimeoutMs(32L * 1024L * 1024L)
        assertTrue(t1Mb < t4Mb && t4Mb < t16Mb && t16Mb < t32Mb)
        assertEquals(240_000, t32Mb)

        // Tampered MD5 fails loudly with FLASH_VERIFY_FAILED
        val badTransport = ScriptedSerialTransport { frame, self ->
            if (frame.size == 4) {
                val acked = ByteUtils.getIntLE(frame, 0)
                if (acked == 4096) {
                    self.enqueueRawSlipBytes(SlipCodec.encodePacket(expectedData.copyOfRange(4096, expectedData.size)))
                } else {
                    val badMd5 = expectedMd5.clone().apply { this[0] = (this[0].toInt() xor 0xFF).toByte() }
                    self.enqueueRawSlipBytes(SlipCodec.encodePacket(badMd5))
                }
            } else if ((frame[1].toInt() and 0xFF) == EspCommand.READ_FLASH_STUB) {
                self.enqueueResponse(EspCommand.READ_FLASH_STUB, statusBytesLen = 2)
                self.enqueueRawSlipBytes(SlipCodec.encodePacket(expectedData.copyOfRange(0, 4096)))
            }
        }
        try {
            stub.readFlash(EspProtocolSession(badTransport, FlashLogger()) { false }, 0x10000L, expectedData.size.toLong()) { _, _, _, _ -> }
            fail("Expected FLASH_VERIFY_FAILED on MD5 mismatch")
        } catch (e: FlashException) {
            assertEquals(FlashErrorCode.FLASH_VERIFY_FAILED, e.errorCode)
        }
    }

    @Test
    fun verifyFlashUsesAutoPatchedHeaderWithoutMutatingFileAndRespectsSdmBoardCapacity() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val originalBytes = ByteArray(256).apply {
            this[0] = 0xE9.toByte()
            this[1] = 0
            this[2] = FirmwareMetadata.FlashMode.QIO.headerByte.toByte()
            this[3] = ((FirmwareMetadata.FlashSize.SIZE_4MB.headerNibble shl 4) or FirmwareMetadata.FlashFreq.FREQ_40M.nibble).toByte()
            this[23] = 0
        }
        val origFile = Files.createTempFile("esp_orig_bl_", ".bin").toFile().apply {
            writeBytes(originalBytes)
            deleteOnExit()
        }
        val origSnapshot = origFile.readBytes()

        // Expected patched bytes have FlashMode.DIO (0x02)
        val expectedPatched = originalBytes.clone().apply {
            this[2] = FirmwareMetadata.FlashMode.DIO.headerByte.toByte()
        }
        val expectedPatchedMd5 = ByteUtils.toHex(MessageDigest.getInstance("MD5").digest(expectedPatched))

        val s3Device = UsbDeviceInfo(
            vendorId = 0x303A,
            productId = 0x1001,
            deviceName = "/dev/bus/usb/001/040",
            productName = "ESP32-S3",
            bridgeType = BridgeType.ESPRESSIF_CDC,
            permissionGrantedOverride = true
        )

        val verifyTransport = ScriptedSerialTransport { frame, self ->
            val cmd = frame[1].toInt() and 0xFF
            when (cmd) {
                EspCommand.GET_SECURITY_INFO -> {
                    val sec = ByteArray(20)
                    ByteUtils.putIntLE(sec, 12, 9) // ESP32-S3
                    ByteUtils.putIntLE(sec, 16, 0x0001)
                    self.enqueueResponse(cmd, data = sec, statusBytesLen = 4)
                }
                EspCommand.MEM_END -> {
                    self.enqueueResponse(cmd, statusBytesLen = 4)
                    self.enqueueRawSlipBytes(SlipCodec.encodePacket("OHAI".toByteArray(StandardCharsets.US_ASCII)))
                }
                EspCommand.SPI_FLASH_MD5 -> {
                    val raw16 = ByteArray(16) { i -> expectedPatchedMd5.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
                    self.enqueueResponse(cmd, data = raw16, statusBytesLen = 2)
                }
                else -> self.enqueueResponse(cmd, statusBytesLen = 2)
            }
        }

        val manager = EspFlashManager(
            context,
            FlashConfig(
                useStub = true,
                autoBaudSwitch = false,
                headerPatchMode = FlashConfig.HeaderPatchMode.AUTO,
                explicitFlashMode = FirmwareMetadata.FlashMode.DIO
            )
        ) { _, baud -> verifyTransport.apply { open(baud) } }

        val latch = CountDownLatch(1)
        var verifyRes: FlashResult? = null
        var verifyErr: FlashException? = null
        manager.verifyFlash(
            FlashRequest.Builder()
                .setDevice(s3Device)
                .setLayout(FlashLayout(listOf(FlashSegment(FirmwareSource.fromFile(origFile), 0x0L, FlashSegment.ImageType.BOOTLOADER)), "ESP32-S3"))
                .setExpectedChipName("ESP32-S3")
                .setExpectedFlashSizeBytes(16L * 1024L * 1024L)
                .build(),
            object : FlashListener {
                override fun onStateChanged(state: FlashState) = Unit
                override fun onProgress(progress: FlashProgress) = Unit
                override fun onError(error: FlashException) {
                    verifyErr = error
                    latch.countDown()
                }
                override fun onComplete(result: FlashResult) {
                    verifyRes = result
                    latch.countDown()
                }
            }
        )
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        manager.close()

        assertNull("Unexpected verify error: ${verifyErr?.description}", verifyErr)
        val checkedVerifyRes = requireNotNull(verifyRes)
        assertEquals(FlashResult.Status.VERIFICATION_COMPLETE, checkedVerifyRes.status)
        assertEquals(VerificationOutcome.VERIFIED, checkedVerifyRes.verificationOutcome)
        // Original .bin file on disk MUST remain completely immutable!
        assertArrayEquals(origSnapshot, origFile.readBytes())
        origFile.delete()

        // Verify SDM SPI_SET_PARAMS uses expectedFlashSizeBytes (16MB) instead of 4MB default!
        val sdmTransport = ScriptedSerialTransport { frame, self ->
            val cmd = frame[1].toInt() and 0xFF
            when (cmd) {
                EspCommand.GET_SECURITY_INFO -> {
                    val sec = ByteArray(20)
                    ByteUtils.putIntLE(sec, 0, 0x04) // Secure Download Mode ON
                    ByteUtils.putIntLE(sec, 12, 9) // ESP32-S3
                    ByteUtils.putIntLE(sec, 16, 0x0001)
                    self.enqueueResponse(cmd, data = sec, statusBytesLen = 4)
                }
                EspCommand.MEM_END -> {
                    self.enqueueResponse(cmd, statusBytesLen = 4)
                    self.enqueueRawSlipBytes(SlipCodec.encodePacket("OHAI".toByteArray(StandardCharsets.US_ASCII)))
                }
                else -> self.enqueueResponse(cmd, statusBytesLen = 2)
            }
        }
        val sdmManager = EspFlashManager(
            context,
            FlashConfig(useStub = true, autoBaudSwitch = false, useCompression = false, verificationMode = FlashConfig.VerificationMode.AUTO)
        ) { _, baud -> sdmTransport.apply { open(baud) } }

        val sdmRes = runFlashAndExpectComplete(
            sdmManager,
            FlashRequest.Builder()
                .setDevice(s3Device)
                .setLayout(FlashLayout(listOf(FlashSegment(FirmwareSource.fromBytes(ByteArray(1024), "app.bin"), 0x10000L)), "ESP32-S3"))
                .setExpectedChipName("ESP32-S3")
                .setExpectedFlashSizeBytes(16L * 1024L * 1024L)
                .build()
        )
        sdmManager.close()

        assertEquals(FlashResult.Status.FLASH_SUCCESS_WITHOUT_VERIFICATION, sdmRes.status)
        assertEquals(VerificationOutcome.VERIFICATION_UNSUPPORTED, sdmRes.verificationOutcome)
        val setParamsFrame = sdmTransport.allDecodedTxFrames().first { (it[1].toInt() and 0xFF) == EspCommand.SPI_SET_PARAMS }
        assertEquals(16 * 1024 * 1024, ByteUtils.getIntLE(setParamsFrame, 8 + 4))
    }

    @Test
    fun failureDisconnectAndLargeRomUnsupportedVerificationNeverClaimSuccess() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val device = UsbDeviceInfo(
            vendorId = 0x10C4,
            productId = 0xEA60,
            deviceName = "/dev/bus/usb/001/050",
            productName = "CP2102",
            bridgeType = BridgeType.CP210X,
            permissionGrantedOverride = true
        )

        // 1. Mid-transfer disconnect (EOF) -> USB_DISCONNECTED error, never success
        val eofTransport = ScriptedSerialTransport(eofWhenEmpty = true)
        val eofManager = EspFlashManager(context, FlashConfig(autoBaudSwitch = false)) { _, baud ->
            eofTransport.apply { open(baud) }
        }
        val eofErr = runFlashAndExpectError(
            eofManager,
            FlashRequest.Builder()
                .setDevice(device)
                .setLayout(FlashLayout(listOf(FlashSegment(FirmwareSource.fromBytes(ByteArray(1024), "app.bin"), 0x10000L)), "ESP32"))
                .build()
        )
        eofManager.close()
        assertEquals(FlashErrorCode.USB_DISCONNECTED, eofErr.errorCode)

        // 2. Classic ESP32 ROM_ONLY with segment > MAX_ROM_READBACK_BYTES (600 KB) under AUTO -> VERIFICATION_UNSUPPORTED
        val largeApp = ByteArray(600 * 1024) { 0x5A.toByte() }
        val romTransport = ScriptedSerialTransport { frame, self ->
            val cmd = frame[1].toInt() and 0xFF
            when (cmd) {
                EspCommand.GET_SECURITY_INFO ->
                    self.enqueueResponse(cmd, failed = true, statusError = 0x05, statusBytesLen = 4)
                EspCommand.READ_REG -> {
                    val addr = ByteUtils.getIntLE(frame, 8).toLong() and 0xFFFFFFFFL
                    val v = if (addr == EspProtocolSession.CHIP_DETECT_MAGIC_REG_ADDR) 0x00F01D83L else 0x001640EFL
                    self.enqueueResponse(cmd, value = v, statusBytesLen = 4)
                }
                else -> self.enqueueResponse(cmd, statusBytesLen = 4)
            }
        }
        val largeRomManager = EspFlashManager(
            context,
            FlashConfig(useStub = false, autoBaudSwitch = false, verificationMode = FlashConfig.VerificationMode.AUTO)
        ) { _, baud -> romTransport.apply { open(baud) } }
        val largeRes = runFlashAndExpectComplete(
            largeRomManager,
            FlashRequest.Builder()
                .setDevice(device)
                .setLayout(FlashLayout(listOf(FlashSegment(FirmwareSource.fromBytes(largeApp, "large.bin"), 0x10000L)), "ESP32"))
                .build()
        )
        largeRomManager.close()
        assertEquals(FlashResult.Status.FLASH_SUCCESS_WITHOUT_VERIFICATION, largeRes.status)
        assertEquals(VerificationOutcome.VERIFICATION_UNSUPPORTED, largeRes.verificationOutcome)
        assertEquals("UNSUPPORTED", largeRes.verificationMethodUsed)
    }

    private fun runFlashAndExpectComplete(manager: EspFlashManager, request: FlashRequest): FlashResult {
        val latch = CountDownLatch(1)
        var capturedResult: FlashResult? = null
        var capturedError: FlashException? = null
        manager.flash(
            request,
            object : FlashListener {
                override fun onStateChanged(state: FlashState) = Unit
                override fun onProgress(progress: FlashProgress) = Unit
                override fun onError(error: FlashException) {
                    capturedError = error
                    latch.countDown()
                }
                override fun onComplete(result: FlashResult) {
                    capturedResult = result
                    latch.countDown()
                }
            }
        )
        assertTrue("Flash timed out", latch.await(10, TimeUnit.SECONDS))
        capturedError?.let { fail("Unexpected flash error: ${it.errorCode} ${it.description}") }
        return capturedResult!!
    }

    private fun runFlashAndExpectError(manager: EspFlashManager, request: FlashRequest): FlashException {
        val latch = CountDownLatch(1)
        var capturedResult: FlashResult? = null
        var capturedError: FlashException? = null
        manager.flash(
            request,
            object : FlashListener {
                override fun onStateChanged(state: FlashState) = Unit
                override fun onProgress(progress: FlashProgress) = Unit
                override fun onError(error: FlashException) {
                    capturedError = error
                    latch.countDown()
                }
                override fun onComplete(result: FlashResult) {
                    capturedResult = result
                    latch.countDown()
                }
            }
        )
        assertTrue("Flash timed out", latch.await(10, TimeUnit.SECONDS))
        assertTrue("Expected error, got complete $capturedResult", capturedError != null)
        return capturedError!!
    }

    @Test
    fun resetProfilesCancelImmediatelyAndMatchCh340AndDirectEnBootOrder() {
        val log = mutableListOf<Pair<Boolean, Boolean>>()
        val ch340Transport = object : SerialTransport {
            override val currentBaudRate = 115200
            override val bridgeType = BridgeType.CH34X
            override val vendorId = 0x1A86
            override val productId = 0x7523
            override fun open(baudRate: Int) {}
            override fun setBaudRate(baudRate: Int) {}
            override fun write(data: ByteArray, timeoutMs: Int) = data.size
            override fun read(buffer: ByteArray, timeoutMs: Int) = 0
            override fun purgeBuffers() {}
            override fun setDtrRts(dtr: Boolean, rts: Boolean) { log += (dtr to rts) }
            override fun close() {}
        }

        com.esp.flash.usb.AndroidUsbManager.enterBootloaderReset(
            transport = ch340Transport,
            profile = FlashConfig.ResetProfile.AUTO,
            logger = FlashLogger()
        )
        // CH340 dual-line pulls EN low (false,true), asserts BOOT+EN (true,true) before releasing EN (true,false)
        assertEquals(
            listOf(false to false, false to true, true to true, true to false, false to false),
            log
        )

        log.clear()
        com.esp.flash.usb.AndroidUsbManager.directRtsEnReset(
            transport = ch340Transport,
            holdBootPin = true,
            logger = FlashLogger()
        )
        assertEquals(listOf(true to true, true to true.not(), false to false), log)

        // Cancellation interrupts cancellable reset timing immediately without blocking
        val cancelFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        val t0 = System.currentTimeMillis()
        try {
            com.esp.flash.usb.AndroidUsbManager.enterBootloaderReset(
                transport = ch340Transport,
                profile = FlashConfig.ResetProfile.CLASSIC_DTR_RTS,
                logger = FlashLogger()
            ) {
                cancelFlag.set(true)
                true
            }
            fail("Expected CANCELLED during reset")
        } catch (e: FlashException) {
            assertEquals(FlashErrorCode.CANCELLED, e.errorCode)
        }
        assertTrue(System.currentTimeMillis() - t0 < 500L)
    }

    @Test
    fun adaptiveBaudDownshiftsOnPacketCorruptionButNeverRetriesVerificationOrDisconnectErrors() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val s3Device = UsbDeviceInfo(
            vendorId = 0x303A,
            productId = 0x1001,
            deviceName = "/dev/bus/usb/001/060",
            productName = "ESP32-S3",
            bridgeType = BridgeType.ESPRESSIF_CDC,
            permissionGrantedOverride = true
        )

        // 1. Corrupt FLASH_DATA at 921600 -> retries segment cleanly at 460800 -> succeeds at effectiveBaudRate=460800
        var injectedCorruptionOnce = false
        val baudShiftTransport = ScriptedSerialTransport { frame, self ->
            val cmd = frame[1].toInt() and 0xFF
            when (cmd) {
                EspCommand.GET_SECURITY_INFO -> {
                    val sec = ByteArray(20)
                    ByteUtils.putIntLE(sec, 12, 9) // ESP32-S3
                    ByteUtils.putIntLE(sec, 16, 0x0001)
                    self.enqueueResponse(cmd, data = sec, statusBytesLen = 4)
                }
                EspCommand.MEM_END -> {
                    self.enqueueResponse(cmd, statusBytesLen = 4)
                    self.enqueueRawSlipBytes(SlipCodec.encodePacket("OHAI".toByteArray(StandardCharsets.US_ASCII)))
                }
                EspCommand.FLASH_DATA -> {
                    if (!injectedCorruptionOnce && self.currentBaudRate == 921600) {
                        injectedCorruptionOnce = true
                        self.enqueueResponse(cmd, failed = true, statusError = 0x07, statusBytesLen = 2)
                    } else {
                        self.enqueueResponse(cmd, statusBytesLen = 2)
                    }
                }
                EspCommand.SPI_FLASH_MD5 -> {
                    val payload = ByteArray(256) { 0x33.toByte() }
                    val md5Hex = ByteUtils.toHex(MessageDigest.getInstance("MD5").digest(payload))
                    val raw16 = ByteArray(16) { i -> md5Hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
                    self.enqueueResponse(cmd, data = raw16, statusBytesLen = 2)
                }
                else -> self.enqueueResponse(cmd, statusBytesLen = 2)
            }
        }
        val adaptiveMgr = EspFlashManager(
            context,
            FlashConfig(
                useStub = true,
                initialBaudRate = 115200,
                targetBaudRate = 921600,
                autoBaudSwitch = true,
                useCompression = false,
                verificationMode = FlashConfig.VerificationMode.MD5
            )
        ) { _, baud -> baudShiftTransport.apply { open(baud) } }

        val payload = ByteArray(256) { 0x33.toByte() }
        val res = runFlashAndExpectComplete(
            adaptiveMgr,
            FlashRequest.Builder()
                .setDevice(s3Device)
                .setLayout(FlashLayout(listOf(FlashSegment(FirmwareSource.fromBytes(payload, "app.bin"), 0x10000L)), "ESP32-S3"))
                .build()
        )
        adaptiveMgr.close()
        assertTrue(injectedCorruptionOnce)
        assertEquals(460800, res.effectiveBaudRate)
        assertTrue(baudShiftTransport.baudHistory.contains(921600))
        assertTrue(baudShiftTransport.baudHistory.contains(460800))

        // 2. Non-retryable FLASH_VERIFY_FAILED at 921600 MUST NOT downshift baud or retry segment!
        var verifyFailCount = 0
        val verifyFailTransport = ScriptedSerialTransport { frame, self ->
            val cmd = frame[1].toInt() and 0xFF
            when (cmd) {
                EspCommand.GET_SECURITY_INFO -> {
                    val sec = ByteArray(20)
                    ByteUtils.putIntLE(sec, 12, 9)
                    ByteUtils.putIntLE(sec, 16, 0x0001)
                    self.enqueueResponse(cmd, data = sec, statusBytesLen = 4)
                }
                EspCommand.MEM_END -> {
                    self.enqueueResponse(cmd, statusBytesLen = 4)
                    self.enqueueRawSlipBytes(SlipCodec.encodePacket("OHAI".toByteArray(StandardCharsets.US_ASCII)))
                }
                EspCommand.SPI_FLASH_MD5 -> {
                    verifyFailCount++
                    self.enqueueResponse(cmd, data = ByteArray(16) { 0x00 }, statusBytesLen = 2)
                }
                else -> self.enqueueResponse(cmd, statusBytesLen = 2)
            }
        }
        val noRetryMgr = EspFlashManager(
            context,
            FlashConfig(
                useStub = true,
                initialBaudRate = 115200,
                targetBaudRate = 921600,
                autoBaudSwitch = true,
                useCompression = false,
                verificationMode = FlashConfig.VerificationMode.MD5
            )
        ) { _, baud -> verifyFailTransport.apply { open(baud) } }

        val err = runFlashAndExpectError(
            noRetryMgr,
            FlashRequest.Builder()
                .setDevice(s3Device)
                .setLayout(FlashLayout(listOf(FlashSegment(FirmwareSource.fromBytes(payload, "app.bin"), 0x10000L)), "ESP32-S3"))
                .build()
        )
        noRetryMgr.close()
        assertEquals(FlashErrorCode.FLASH_VERIFY_FAILED, err.errorCode)
        assertEquals(1, verifyFailCount)
        assertFalse(verifyFailTransport.baudHistory.contains(460800))
    }

    @Test
    fun syncFailureBuildsTargetSpecificRecoveryAdvice() {
        val c3Advice = EspProtocolSession.buildBootloaderSyncRecoveryAdvice(
            chipName = "ESP32-C3",
            bridgeType = BridgeType.CH34X,
            resetProfile = FlashConfig.ResetProfile.AUTO
        )
        assertTrue(c3Advice.summary.contains("GPIO9"))
        assertTrue(c3Advice.steps.any { it.defaultInstruction.contains("GPIO9") })
        assertTrue(c3Advice.steps.any { it.defaultInstruction.contains("CH340", ignoreCase = true) })

        val esp32Advice = EspProtocolSession.buildBootloaderSyncRecoveryAdvice(
            chipName = "ESP32",
            bridgeType = BridgeType.CP210X,
            resetProfile = FlashConfig.ResetProfile.NO_RESET
        )
        assertTrue(esp32Advice.summary.contains("GPIO0"))
        assertTrue(esp32Advice.steps.any { it.defaultInstruction.contains("NO_RESET") })

        val silentTransport = ScriptedSerialTransport()
        val session = EspProtocolSession(silentTransport, FlashLogger()) { false }
        try {
            session.sync(attempts = 1, expectedChipName = "ESP32-C6", resetProfile = FlashConfig.ResetProfile.AUTO)
            fail("Expected BOOTLOADER_SYNC_FAILED")
        } catch (e: FlashException) {
            assertEquals(FlashErrorCode.BOOTLOADER_SYNC_FAILED, e.errorCode)
            assertNotNull(e.recoveryAdvice)
            assertTrue(e.recoveryAdvice!!.summary.contains("GPIO9"))
        }
    }
}
