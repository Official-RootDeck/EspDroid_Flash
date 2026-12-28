package com.esp.flash

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbInterface
import androidx.test.core.app.ApplicationProvider
import com.esp.flash.chips.ChipRegistry
import com.esp.flash.flash.FlashImageParser
import com.esp.flash.flash.FlashLayout
import com.esp.flash.flash.FlashSegment
import com.esp.flash.image.FirmwareMetadata
import com.esp.flash.image.FirmwareSource
import com.esp.flash.partition.PartitionCsvParser
import com.esp.flash.partition.PartitionTable
import com.esp.flash.partition.PartitionTableCompiler
import com.esp.flash.stubs.StubAssetLoader
import com.esp.flash.usb.AndroidUsbManager
import com.esp.flash.util.ByteUtils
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
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StubAndPartitionAndStreamingTest {

    @Test
    fun allBundledStubManifestAssetsLoadAndPassSha256() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val loader = StubAssetLoader(context)
        val manifestJson = context.assets.open("stubs/stub_manifest.json").bufferedReader().use { it.readText() }
        val manifest = StubAssetLoader.parseManifestJson(manifestJson)
        assertEquals(15, manifest.size)

        for (fileName in manifest.keys) {
            val stub = loader.loadStub(fileName)
            assertTrue("$fileName text payload empty", stub.textBytes.isNotEmpty())
            assertTrue("$fileName entry invalid", stub.entryAddress > 0L)
        }
    }

    @Test
    fun esp32c2SpiPluginFixtureAndMultiPluginStubsBuildFptAndBssUploadPlans() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val loader = StubAssetLoader(context)

        // Empirical fixture check against bundled esp32c2.json (T083)
        val c2Stub = loader.loadStub("esp32c2.json")
        assertEquals(116, c2Stub.pluginStartOffset)
        assertEquals(2, c2Stub.pluginStartSlots)
        assertEquals(setOf("spi"), c2Stub.plugins.keys)
        val c2Spi = c2Stub.plugins.getValue("spi")
        assertEquals(0x40381b48L, c2Spi.entryAddress)
        assertEquals(0x40381720L, c2Spi.textStart)
        assertEquals(0x3fcb6eb0L, c2Spi.dataStart)
        assertEquals(16, c2Spi.dataBytes.size)
        assertTrue(c2Spi.textBytes.isNotEmpty())

        val c2Plan = c2Stub.prepareUploadPlan(listOf("spi"))
        assertEquals(listOf("spi"), c2Plan.appliedPlugins)
        assertEquals(listOf("base.text", "plugin.spi.text", "base.data+fpt+bss"), c2Plan.segments.map { it.label })
        val mergedData = c2Plan.segments[2].bytes
        // FPT slot 0 patched with SPI plugin entry address (LE)
        assertEquals(c2Spi.entryAddress.toInt(), ByteUtils.getIntLE(mergedData, 116))
        // Slot 1 stays 0
        assertEquals(0, ByteUtils.getIntLE(mergedData, 120))
        // BSS gap between base.data end (216 -> 0x3fcb6e54) and plugin.spi.data_start (0x3fcb6eb0) = 92 zero bytes
        val bssGapStart = c2Stub.dataBytes.size
        val expectedGap = (c2Spi.dataStart - (c2Stub.dataStart + c2Stub.dataBytes.size)).toInt()
        assertEquals(92, expectedGap)
        for (i in bssGapStart until (bssGapStart + expectedGap)) {
            assertEquals("Expected BSS zero at $i", 0.toByte(), mergedData[i])
        }
        assertTrue(c2Spi.dataBytes.contentEquals(mergedData.copyOfRange(bssGapStart + expectedGap, mergedData.size)))

        // Multi-plugin check on esp32s3.json ("nand" has no data section; "spi" does)
        val s3Stub = loader.loadStub("esp32s3.json")
        assertEquals(setOf("nand", "spi"), s3Stub.plugins.keys)
        val s3Plan = s3Stub.prepareUploadPlan(listOf("nand", "spi"))
        assertEquals(listOf("base.text", "plugin.nand.text", "plugin.spi.text", "base.data+fpt+bss"), s3Plan.segments.map { it.label })
        val s3Data = s3Plan.segments[3].bytes
        assertEquals(s3Stub.plugins.getValue("nand").entryAddress.toInt(), ByteUtils.getIntLE(s3Data, 168))
        assertEquals(s3Stub.plugins.getValue("spi").entryAddress.toInt(), ByteUtils.getIntLE(s3Data, 172))
    }

    @Test
    fun stubResolutionHonorsC2Rev0AndValidatedP4RevisionsOnly() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val loader = StubAssetLoader(context)
        val reg = ChipRegistry.getDefault()

        val c2 = reg.findByName("ESP32-C2")!!
        assertNull(loader.resolveStubFileName(c2, chipRevision = 0, isRevisionKnown = true))
        assertEquals("esp32c2.json", loader.resolveStubFileName(c2, chipRevision = 100, isRevisionKnown = true))

        val p4 = reg.findByName("ESP32-P4")!!
        assertEquals("esp32p4-rev1.json", loader.resolveStubFileName(p4, chipRevision = 100, isRevisionKnown = true))
        assertEquals("esp32p4-rev1.json", loader.resolveStubFileName(p4, chipRevision = 299, isRevisionKnown = true))
        assertEquals("esp32p4.json", loader.resolveStubFileName(p4, chipRevision = 300, isRevisionKnown = true))
        assertEquals("esp32p4.json", loader.resolveStubFileName(p4, chipRevision = 301, isRevisionKnown = true))
        // Unvalidated revision on P4 must safely stay in ROM_ONLY mode instead of guessing SRAM stub
        assertNull(loader.resolveStubFileName(p4, chipRevision = 0, isRevisionKnown = false))
    }

    @Test
    fun malformedStubAndPluginJsonRejectedWithoutSilentlyDroppingExtraFields() {
        try {
            StubAssetLoader.parseAndValidateStubJson("bad.json", """{"text":"AAAA","text_start":1074266112}""", "00")
            fail("Expected STUB_UPLOAD_FAILED")
        } catch (e: FlashException) {
            assertEquals(FlashErrorCode.STUB_UPLOAD_FAILED, e.errorCode)
        }

        // Malformed plugin missing entry fails cleanly
        val missingPluginEntry = """
            {
              "entry": 1077415162,
              "text": "AAAA",
              "text_start": 1077411840,
              "data": "AAAAAAAAAAAAAAAA",
              "data_start": 1070296444,
              "plugin_start_offset": 0,
              "plugin_start_slots": 2,
              "plugins": { "spi": { "text": "AAAA", "text_start": 1077417760 } }
            }
        """.trimIndent()
        try {
            StubAssetLoader.parseAndValidateStubJson("bad_plugin.json", missingPluginEntry, "00")
            fail("Expected STUB_UPLOAD_FAILED for malformed plugin")
        } catch (e: FlashException) {
            assertEquals(FlashErrorCode.STUB_UPLOAD_FAILED, e.errorCode)
        }

        // Valid plugin preserves extra unknown metadata fields without dropping them
        val extraFieldStub = """
            {
              "entry": 1077415162,
              "text": "AAAA",
              "text_start": 1077411840,
              "data": "AAAAAAAAAAAAAAAA",
              "data_start": 1070296444,
              "plugin_start_offset": 0,
              "plugin_start_slots": 2,
              "plugins": {
                "spi": {
                  "entry": 1077418824,
                  "text": "AAAA",
                  "text_start": 1077417760,
                  "abi_tag": "v2-custom"
                }
              }
            }
        """.trimIndent()
        val parsed = StubAssetLoader.parseAndValidateStubJson("extra.json", extraFieldStub, "00")
        assertEquals("v2-custom", parsed.plugins.getValue("spi").extraFields["abi_tag"])
    }

    @Test
    fun partitionCsvParserAndGenEsp32PartBinaryMd5Compatible() {
        val csv = """
            # Name,   Type, SubType, Offset,  Size, Flags
            nvs,      data, nvs,     0x9000,  0x5000,
            otadata,  data, ota,     0xe000,  0x2000,
            app0,     app,  ota_0,   0x10000, 1M,
            spiffs,   data, spiffs,  ,        512K,
        """.trimIndent()
        val table = PartitionCsvParser.parse(csv)
        assertEquals(4, table.entries.size)
        assertEquals(0x110000L, table.entries[3].offset)

        val compiled = PartitionTableCompiler.compile(table)
        assertEquals(PartitionTable.TABLE_BINARY_SIZE, compiled.sizeBytes)
        val bin = compiled.binaryData

        // Entry 0 magic: 0xAA 0x50
        assertEquals(0xAA.toByte(), bin[0])
        assertEquals(0x50.toByte(), bin[1])
        // MD5 entry sits right after 4 * 32 = 128 bytes
        val md5Offset = 4 * 32
        assertEquals(0xEB.toByte(), bin[md5Offset])
        assertEquals(0xEB.toByte(), bin[md5Offset + 1])

        // Recompute MD5 of entries [0 until 128) and verify match
        val digest = MessageDigest.getInstance("MD5").digest(bin.copyOfRange(0, md5Offset))
        assertEquals(ByteUtils.toHex(digest), compiled.md5Hex)
        assertEquals(ByteUtils.toHex(digest), ByteUtils.toHex(bin.copyOfRange(md5Offset + 16, md5Offset + 32)))

        // Reject overlapping entries
        try {
            PartitionCsvParser.parse("a,data,nvs,0x9000,0x4000,\nb,data,phy,0xA000,0x2000,")
            fail("Expected PARTITION_PARSE_ERROR")
        } catch (e: FlashException) {
            assertEquals(FlashErrorCode.PARTITION_PARSE_ERROR, e.errorCode)
        }
    }

    @Test
    fun flashLayoutEnforcesAlignmentOverlapS31AndE22Guards() {
        val reg = ChipRegistry.getDefault()
        val srcA = FirmwareSource.fromBytes(ByteArray(4096) { 0x11 }, "a.bin")
        val srcB = FirmwareSource.fromBytes(ByteArray(4096) { 0x22 }, "b.bin")

        // Overlap
        try {
            FlashLayout(listOf(FlashSegment(srcA, 0x1000L), FlashSegment(srcB, 0x1800L)), "ESP32")
                .validate(FlashConfig.DEFAULT_MAX_FIRMWARE_SIZE_BYTES)
            fail("Expected overlap rejection")
        } catch (e: FlashException) {
            assertEquals(FlashErrorCode.INVALID_ARGUMENT, e.errorCode)
        }

        // ESP32-S31 reserved low region 0x0..0x1FFF
        try {
            FlashLayout(listOf(FlashSegment(srcA, 0x1000L)), "ESP32-S31")
                .validate(FlashConfig.DEFAULT_MAX_FIRMWARE_SIZE_BYTES, targetCap = reg.findByName("ESP32-S31"))
            fail("Expected ESP32-S31 < 0x2000 rejection")
        } catch (e: FlashException) {
            assertTrue(e.description.contains("0x2000"))
        }

        // ESP32-E22 unsupported
        try {
            FlashLayout(listOf(FlashSegment(srcA, 0x10000L)), "ESP32-E22")
                .validate(FlashConfig.DEFAULT_MAX_FIRMWARE_SIZE_BYTES, targetCap = reg.findByName("ESP32-E22"))
            fail("Expected UNSUPPORTED_CHIP for ESP32-E22")
        } catch (e: FlashException) {
            assertEquals(FlashErrorCode.UNSUPPORTED_CHIP, e.errorCode)
        }
    }

    @Test
    fun streaming20MiBFirmwarePatchAndValidationStaysBoundedInMemory() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cacheDir = context.cacheDir
        val twentyMbFile = File(cacheDir, "test_20mb_merged.bin")
        val totalSize = 20L * 1024L * 1024L
        try {
            // Create valid minimal ESP image header at stream offset 0x1000 with hash_appended=1 & 0-seg
            val chunk = ByteArray(64 * 1024) { 0xFF.toByte() }
            FileOutputStream(twentyMbFile).use { fos ->
                var written = 0L
                while (written < totalSize) {
                    val toWrite = minOf(chunk.size.toLong(), totalSize - written).toInt()
                    if (written == 0L) {
                        val hdr = ByteArray(24)
                        hdr[0] = 0xE9.toByte()
                        hdr[1] = 0x00 // 0 segments -> checksum boundary at +16 bytes, SHA-256 right after
                        hdr[2] = FirmwareMetadata.FlashMode.DIO.headerByte.toByte()
                        hdr[3] = ((FirmwareMetadata.FlashSize.SIZE_4MB.headerNibble shl 4) or FirmwareMetadata.FlashFreq.FREQ_40M.nibble).toByte()
                        hdr[23] = 0x01 // hash appended
                        System.arraycopy(hdr, 0, chunk, 0x1000, 24)
                    } else if (written == 64L * 1024L) {
                        chunk.fill(0xFF.toByte())
                    }
                    fos.write(chunk, 0, toWrite)
                    written += toWrite
                }
            }

            System.gc()
            val runtime = Runtime.getRuntime()
            val beforeUsed = runtime.totalMemory() - runtime.freeMemory()

            val source = FirmwareSource.fromFile(twentyMbFile)
            val layout = FlashLayout(listOf(FlashSegment(source, 0x0L, FlashSegment.ImageType.MERGED)), "ESP32")
            layout.validate(FlashConfig.DEFAULT_MAX_FIRMWARE_SIZE_BYTES)

            val patched = FlashImageParser.createPatchedTempFile(
                source = source,
                bootloaderOffsetInStream = 0x1000L,
                targetMode = FirmwareMetadata.FlashMode.QIO,
                targetFreq = FirmwareMetadata.FlashFreq.FREQ_80M,
                targetSize = FirmwareMetadata.FlashSize.SIZE_16MB,
                cacheDir = cacheDir
            )!!

            val afterUsed = runtime.totalMemory() - runtime.freeMemory()
            val heapGrowthBytes = afterUsed - beforeUsed
            // Proves streaming buffer never materialized a 20 MiB byte array on heap
            assertTrue("Heap delta unexpectedly high: $heapGrowthBytes", heapGrowthBytes < 12L * 1024L * 1024L)

            val patchedSource = FirmwareSource.fromFile(patched.first)
            val patchedMeta = FlashImageParser.parseHeaderAt(patchedSource, 0x1000L)
            assertEquals(FirmwareMetadata.FlashMode.QIO, patchedMeta.flashMode)
            assertEquals(FirmwareMetadata.FlashFreq.FREQ_80M, patchedMeta.flashFreq)
            assertEquals(FirmwareMetadata.FlashSize.SIZE_16MB, patchedMeta.flashSize)
            patched.first.delete()
        } finally {
            twentyMbFile.delete()
        }
    }

    @Test
    fun usbProberAndCompositeFilterExcludePureHidAndAcceptEspressifCdc() {
        val probeTable = AndroidUsbManager.createEspProbeTable()
        val cp2102 = createTestUsbDevice(0x10C4, 0xEA60, listOf(UsbConstants.USB_CLASS_VENDOR_SPEC))
        val ch340 = createTestUsbDevice(0x1A86, 0x7523, listOf(UsbConstants.USB_CLASS_VENDOR_SPEC))
        val ftdi = createTestUsbDevice(0x0403, 0x6001, listOf(UsbConstants.USB_CLASS_VENDOR_SPEC))
        val pl2303 = createTestUsbDevice(0x067B, 0x2303, listOf(UsbConstants.USB_CLASS_VENDOR_SPEC))
        val espComposite = createTestUsbDevice(
            0x303A,
            0x1001,
            listOf(UsbConstants.USB_CLASS_COMM, UsbConstants.USB_CLASS_CDC_DATA, UsbConstants.USB_CLASS_VENDOR_SPEC)
        )
        val espHidOnly = createTestUsbDevice(0x303A, 0x4001, listOf(UsbConstants.USB_CLASS_HID))

        assertNotNull(probeTable.findDriver(cp2102))
        assertNotNull(probeTable.findDriver(ch340))
        assertNotNull(probeTable.findDriver(ftdi))
        assertNotNull(probeTable.findDriver(pl2303))
        assertNotNull(probeTable.findDriver(espComposite))

        assertTrue(AndroidUsbManager.hasCdcSerialInterface(espComposite))
        assertFalse(AndroidUsbManager.isPureHidDevice(espComposite))
        assertFalse(AndroidUsbManager.hasCdcSerialInterface(espHidOnly))
        assertTrue(AndroidUsbManager.isPureHidDevice(espHidOnly))
    }

    private fun createTestUsbDevice(vid: Int, pid: Int, interfaceClasses: List<Int>): UsbDevice {
        val intfs = interfaceClasses.mapIndexed { idx, cls ->
            val intfCtor = UsbInterface::class.java.declaredConstructors.maxBy { it.parameterCount }.apply {
                isAccessible = true
            }
            val args = arrayOf<Any?>(idx, 0, "IF$idx", cls, 0, 0)
            val intf = intfCtor.newInstance(*args) as UsbInterface
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Any>(
                intf,
                "setEndpoints",
                org.robolectric.util.ReflectionHelpers.ClassParameter(
                    Array<android.os.Parcelable>::class.java,
                    emptyArray<android.os.Parcelable>()
                )
            )
            intf
        }.toTypedArray<android.os.Parcelable>()

        val cfgCtor = android.hardware.usb.UsbConfiguration::class.java.declaredConstructors.maxBy { it.parameterCount }.apply {
            isAccessible = true
        }
        val cfg = cfgCtor.newInstance(1, "Cfg1", 0x80, 250) as android.hardware.usb.UsbConfiguration
        org.robolectric.util.ReflectionHelpers.callInstanceMethod<Any>(
            cfg,
            "setInterfaces",
            org.robolectric.util.ReflectionHelpers.ClassParameter(
                Array<android.os.Parcelable>::class.java,
                intfs
            )
        )

        val devCtor = UsbDevice::class.java.declaredConstructors
            .filter { c -> c.parameterTypes.none { it == android.os.Parcel::class.java } }
            .maxBy { it.parameterCount }
            .apply { isAccessible = true }
        val pTypes = devCtor.parameterTypes
        var intIdx = 0
        var strIdx = 0
        val devArgs = Array<Any?>(pTypes.size) { i ->
            val pType = pTypes[i]
            when {
                pType == String::class.java -> when (strIdx++) {
                    0 -> "/dev/bus/usb/001/002"
                    1 -> "Espressif"
                    2 -> "USB JTAG/serial"
                    3 -> "1.0"
                    else -> "SERIAL01"
                }
                pType == Int::class.javaPrimitiveType -> when (intIdx++) {
                    0 -> vid
                    1 -> pid
                    2 -> UsbConstants.USB_CLASS_MISC
                    3 -> 0x02
                    else -> 0x01
                }
                pType == Boolean::class.javaPrimitiveType -> false
                pType == Array<android.hardware.usb.UsbConfiguration>::class.java ||
                    pType == Array<android.os.Parcelable>::class.java -> arrayOf(cfg)
                pType.isInterface -> java.lang.reflect.Proxy.newProxyInstance(
                    pType.classLoader,
                    arrayOf(pType)
                ) { _, method, _ ->
                    when (method.returnType) {
                        String::class.java -> "SERIAL01"
                        android.os.IBinder::class.java -> null
                        else -> null
                    }
                }
                else -> null
            }
        }
        val device = devCtor.newInstance(*devArgs) as UsbDevice
        try {
            if (device.configurationCount == 0) {
                org.robolectric.util.ReflectionHelpers.callInstanceMethod<Any>(
                    device,
                    "setConfigurations",
                    org.robolectric.util.ReflectionHelpers.ClassParameter(
                        Array<android.os.Parcelable>::class.java,
                        arrayOf(cfg)
                    )
                )
            }
        } catch (_: Throwable) {
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Any>(
                device,
                "setConfigurations",
                org.robolectric.util.ReflectionHelpers.ClassParameter(
                    Array<android.os.Parcelable>::class.java,
                    arrayOf(cfg)
                )
            )
        }
        return device
    }

    @Test
    fun headerPatchingRecomputesSha256PreservesXorAndRefusesSignedOrMalformedImages() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cacheDir = context.cacheDir

        // 1. Valid image with 1 segment, XOR checksum byte, and appended SHA-256
        val segPayload = ByteArray(16) { (it + 1).toByte() }
        val xorChecksum = ByteUtils.espChecksum(segPayload).toByte()
        // Total before SHA-256 = 24 + 8 + 16 = 48 bytes; padded to 64 bytes with checksum at index 63
        val imageWithHash = ByteArray(64 + 32)
        imageWithHash[0] = 0xE9.toByte()
        imageWithHash[1] = 0x01 // 1 segment
        imageWithHash[2] = FirmwareMetadata.FlashMode.DIO.headerByte.toByte()
        imageWithHash[3] = ((FirmwareMetadata.FlashSize.SIZE_4MB.headerNibble shl 4) or FirmwareMetadata.FlashFreq.FREQ_40M.nibble).toByte()
        imageWithHash[23] = 0x01 // hash appended
        ByteUtils.putIntLE(imageWithHash, 24, 0x3FC00000)
        ByteUtils.putIntLE(imageWithHash, 28, segPayload.size)
        System.arraycopy(segPayload, 0, imageWithHash, 32, segPayload.size)
        imageWithHash[63] = xorChecksum
        val origDigest = MessageDigest.getInstance("SHA-256").digest(imageWithHash.copyOfRange(0, 64))
        System.arraycopy(origDigest, 0, imageWithHash, 64, 32)

        val patched = FlashImageParser.createPatchedTempFile(
            source = FirmwareSource.fromBytes(imageWithHash, "signed_none.bin"),
            bootloaderOffsetInStream = 0L,
            targetMode = FirmwareMetadata.FlashMode.QIO,
            targetFreq = FirmwareMetadata.FlashFreq.FREQ_80M,
            targetSize = FirmwareMetadata.FlashSize.SIZE_8MB,
            cacheDir = cacheDir
        )!!
        val outBytes = patched.first.readBytes()
        patched.first.delete()
        assertEquals(imageWithHash.size, outBytes.size)
        assertEquals(xorChecksum, outBytes[63]) // Header bytes 2&3 excluded from XOR checksum
        val expectedPatchedHash = MessageDigest.getInstance("SHA-256").digest(outBytes.copyOfRange(0, 64))
        assertTrue(expectedPatchedHash.contentEquals(outBytes.copyOfRange(64, 96)))
        assertTrue(patched.second.any { it.startsWith("Source SHA-256:") })
        assertTrue(patched.second.any { it.startsWith("Patched SHA-256:") })

        // 2. Secure Boot v2 signed image (0xE7 0x02 at 4096-byte boundary):
        // Matching header returns null (unmodified); differing override MUST fail explicitly!
        val signedImage = ByteArray(4096 + 64)
        System.arraycopy(imageWithHash, 0, signedImage, 0, imageWithHash.size)
        signedImage[4096] = 0xE7.toByte()
        signedImage[4097] = 0x02

        val noChange = FlashImageParser.createPatchedTempFile(
            source = FirmwareSource.fromBytes(signedImage, "sbv2.bin"),
            bootloaderOffsetInStream = 0L,
            targetMode = FirmwareMetadata.FlashMode.DIO,
            targetFreq = FirmwareMetadata.FlashFreq.FREQ_40M,
            targetSize = FirmwareMetadata.FlashSize.SIZE_4MB,
            cacheDir = cacheDir
        )
        assertNull(noChange)

        try {
            FlashImageParser.createPatchedTempFile(
                source = FirmwareSource.fromBytes(signedImage, "sbv2.bin"),
                bootloaderOffsetInStream = 0L,
                targetMode = FirmwareMetadata.FlashMode.QIO,
                targetFreq = FirmwareMetadata.FlashFreq.FREQ_80M,
                targetSize = FirmwareMetadata.FlashSize.SIZE_8MB,
                cacheDir = cacheDir
            )
            fail("Expected SECURE_DOWNLOAD_RESTRICTED when attempting to patch Secure Boot v2 image")
        } catch (e: FlashException) {
            assertEquals(FlashErrorCode.SECURE_DOWNLOAD_RESTRICTED, e.errorCode)
        }

        // 3. Malformed segment count > 16 fails cleanly instead of clamping silently
        val badSegImage = imageWithHash.copyOf()
        badSegImage[1] = 25
        try {
            FlashImageParser.createPatchedTempFile(
                source = FirmwareSource.fromBytes(badSegImage, "bad_seg.bin"),
                bootloaderOffsetInStream = 0L,
                targetMode = FirmwareMetadata.FlashMode.QIO,
                targetFreq = null,
                targetSize = null,
                cacheDir = cacheDir
            )
            fail("Expected IMAGE_PARSE_ERROR for >16 segments")
        } catch (e: FlashException) {
            assertEquals(FlashErrorCode.IMAGE_PARSE_ERROR, e.errorCode)
        }
    }

    @Test
    fun partitionCsvAndFlashLayoutRejectIntegerOverflowsSafely() {
        val overflowCsv = "nvs,data,nvs,0x9000,0x7fffffffffffffffM,"
        try {
            PartitionCsvParser.parse(overflowCsv)
            fail("Expected PARTITION_PARSE_ERROR on 64-bit size overflow")
        } catch (e: FlashException) {
            assertEquals(FlashErrorCode.PARTITION_PARSE_ERROR, e.errorCode)
        }

        val src = FirmwareSource.fromBytes(ByteArray(4096) { 0x11 }, "ovf.bin")
        try {
            FlashLayout(listOf(FlashSegment(src, Long.MAX_VALUE - 4)), "ESP32")
                .validate(FlashConfig.DEFAULT_MAX_FIRMWARE_SIZE_BYTES)
            fail("Expected INVALID_ARGUMENT on 64-bit offset+size overflow")
        } catch (e: FlashException) {
            assertEquals(FlashErrorCode.INVALID_ARGUMENT, e.errorCode)
        }
    }

    @Test
    fun usbCompositeFilteringReenumerationAndPartialSerialWriteResumption() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val probeTable = AndroidUsbManager.createEspProbeTable()

        // 1. Espressif composite PIDs 0x4002 & 0x8000 (T126-T128): require paired COMM/ACM + CDC_DATA
        val esp4002Valid = createTestUsbDevice(
            0x303A,
            0x4002,
            listOf(UsbConstants.USB_CLASS_COMM, UsbConstants.USB_CLASS_CDC_DATA, UsbConstants.USB_CLASS_VENDOR_SPEC)
        )
        val esp8000Valid = createTestUsbDevice(
            0x303A,
            0x8000,
            listOf(UsbConstants.USB_CLASS_COMM, UsbConstants.USB_CLASS_CDC_DATA)
        )
        val esp4002JtagOnly = createTestUsbDevice(0x303A, 0x4002, listOf(UsbConstants.USB_CLASS_VENDOR_SPEC))
        val esp8000NoData = createTestUsbDevice(0x303A, 0x8000, listOf(UsbConstants.USB_CLASS_COMM))

        assertNotNull(probeTable.findDriver(esp4002Valid))
        assertNotNull(probeTable.findDriver(esp8000Valid))
        assertTrue(AndroidUsbManager.hasCdcSerialInterface(esp4002Valid))
        assertTrue(AndroidUsbManager.hasCdcSerialInterface(esp8000Valid))
        assertFalse(AndroidUsbManager.hasCdcSerialInterface(esp4002JtagOnly))
        assertFalse(AndroidUsbManager.hasCdcSerialInterface(esp8000NoData))

        // 2. Re-enumeration matching across PID transition 0x4001 -> 0x1001 preserving serial/VID (T129)
        val initialDev = com.esp.flash.usb.UsbDeviceInfo(
            vendorId = 0x303A,
            productId = 0x4001,
            deviceName = "/dev/bus/usb/001/005",
            serialNumber = "ESP32S3-JTAG-42",
            bridgeType = com.esp.flash.usb.BridgeType.ESPRESSIF_CDC,
            isPermissionGranted = true
        )
        val reenumDev = com.esp.flash.usb.UsbDeviceInfo(
            vendorId = 0x303A,
            productId = 0x1001,
            deviceName = "/dev/bus/usb/001/006",
            serialNumber = "ESP32S3-JTAG-42",
            bridgeType = com.esp.flash.usb.BridgeType.ESPRESSIF_CDC,
            isPermissionGranted = true
        )
        val wrongDev = com.esp.flash.usb.UsbDeviceInfo(
            vendorId = 0x10C4,
            productId = 0xEA60,
            deviceName = "/dev/bus/usb/001/007",
            serialNumber = "CP2102-OTHER",
            bridgeType = com.esp.flash.usb.BridgeType.CP210X,
            isPermissionGranted = true
        )
        var pollCount = 0
        val found = AndroidUsbManager.waitForReenumerationInternal(
            previousDevice = initialDev,
            expectedProductIds = setOf(0x1001, 0x0002),
            timeoutMs = 1_000L,
            pollIntervalMs = 10L,
            isCancelled = { false },
            deviceSupplier = {
                pollCount++
                when (pollCount) {
                    1 -> emptyList()
                    else -> listOf(wrongDev, reenumDev)
                }
            },
            sleeper = {}
        )
        assertEquals(0x1001, found.productId)
        assertEquals("/dev/bus/usb/001/006", found.deviceName)

        // 3. Partial serial write resume after SerialTimeoutException(bytesTransferred) & zero-progress/negative failures (T121-T124)
        val fakeUsbMgr = context.getSystemService(Context.USB_SERVICE) as android.hardware.usb.UsbManager
        val fakePort = java.lang.reflect.Proxy.newProxyInstance(
            com.hoho.android.usbserial.driver.UsbSerialPort::class.java.classLoader,
            arrayOf(com.hoho.android.usbserial.driver.UsbSerialPort::class.java)
        ) { _, method, _ ->
            when (method.returnType) {
                Boolean::class.javaPrimitiveType -> false
                Int::class.javaPrimitiveType -> 0
                else -> null
            }
        } as com.hoho.android.usbserial.driver.UsbSerialPort

        val writesObserved = mutableListOf<ByteArray>()
        var callIdx = 0
        val partialResumeTransport = com.esp.flash.usb.UsbSerialTransport(
            usbManager = fakeUsbMgr,
            usbDevice = esp4002Valid,
            serialPort = fakePort,
            bridgeType = com.esp.flash.usb.BridgeType.ESPRESSIF_CDC,
            logger = com.esp.flash.util.FlashLogger()
        ) { _, chunk, _ ->
            writesObserved += chunk.copyOf()
            callIdx++
            if (callIdx == 1) {
                throw com.hoho.android.usbserial.driver.SerialTimeoutException("partial write", 3)
            }
        }
        val payload = byteArrayOf(10, 20, 30, 40, 50, 60, 70)
        val totalWritten = partialResumeTransport.write(payload, 2000) { false }
        assertEquals(7, totalWritten)
        assertEquals(2, writesObserved.size)
        assertTrue(writesObserved[0].contentEquals(payload))
        assertTrue(writesObserved[1].contentEquals(byteArrayOf(40, 50, 60, 70)))

        // Zero progress throws TRANSFER_TIMEOUT without infinite retry
        val zeroProgressTransport = com.esp.flash.usb.UsbSerialTransport(
            usbManager = fakeUsbMgr,
            usbDevice = esp4002Valid,
            serialPort = fakePort,
            bridgeType = com.esp.flash.usb.BridgeType.ESPRESSIF_CDC,
            logger = com.esp.flash.util.FlashLogger()
        ) { _, _, _ ->
            throw com.hoho.android.usbserial.driver.SerialTimeoutException("zero bytes", 0)
        }
        try {
            zeroProgressTransport.write(payload, 1000) { false }
            fail("Expected TRANSFER_TIMEOUT on zero bytesTransferred")
        } catch (e: com.esp.flash.usb.SerialTransportFailureException) {
            assertEquals(FlashErrorCode.TRANSFER_TIMEOUT, e.errorCode)
        }

        // Negative bytesTransferred throws PACKET_CORRUPTION
        val corruptCountTransport = com.esp.flash.usb.UsbSerialTransport(
            usbManager = fakeUsbMgr,
            usbDevice = esp4002Valid,
            serialPort = fakePort,
            bridgeType = com.esp.flash.usb.BridgeType.ESPRESSIF_CDC,
            logger = com.esp.flash.util.FlashLogger()
        ) { _, _, _ ->
            throw com.hoho.android.usbserial.driver.SerialTimeoutException("bogus", -1)
        }
        try {
            corruptCountTransport.write(payload, 1000) { false }
            fail("Expected PACKET_CORRUPTION on negative bytesTransferred")
        } catch (e: com.esp.flash.usb.SerialTransportFailureException) {
            assertEquals(FlashErrorCode.PACKET_CORRUPTION, e.errorCode)
        }

        // Detach aborts active write with USB_DISCONNECTED
        partialResumeTransport.markDetachedAndClose()
        try {
            partialResumeTransport.write(payload, 1000) { false }
            fail("Expected USB_DISCONNECTED after markDetachedAndClose")
        } catch (e: com.esp.flash.usb.SerialTransportFailureException) {
            assertEquals(FlashErrorCode.USB_DISCONNECTED, e.errorCode)
        }
    }
}
