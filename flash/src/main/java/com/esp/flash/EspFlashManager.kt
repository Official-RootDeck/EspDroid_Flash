package com.esp.flash

import android.content.Context
import android.hardware.usb.UsbManager
import com.esp.flash.callbacks.DeviceListener
import com.esp.flash.callbacks.FlashListener
import com.esp.flash.callbacks.LogListener
import com.esp.flash.chips.ChipInfo
import com.esp.flash.chips.ChipRegistry
import com.esp.flash.flash.FlashImageParser
import com.esp.flash.flash.FlashLayout
import com.esp.flash.flash.FlashSegment
import com.esp.flash.image.FirmwareMetadata
import com.esp.flash.image.FirmwareSource
import com.esp.flash.protocol.EspProtocolHandler
import com.esp.flash.protocol.EspProtocolSession
import com.esp.flash.protocol.ProtocolMode
import com.esp.flash.protocol.RomProtocolHandler
import com.esp.flash.protocol.StubProtocolHandler
import com.esp.flash.stubs.StubAssetLoader
import com.esp.flash.usb.AndroidUsbManager
import com.esp.flash.usb.SerialTransport
import com.esp.flash.usb.UsbDeviceInfo
import com.esp.flash.util.ByteUtils
import com.esp.flash.util.FlashLogger
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

class EspFlashManager private constructor(
    context: Context,
    @Volatile var config: FlashConfig = FlashConfig.defaults(),
    usbManagerOverride: UsbManager? = null,
    private val transportOpenerOverride: ((UsbDeviceInfo, Int) -> SerialTransport)? = null
) : Closeable {

    @JvmOverloads
    constructor(
        context: Context,
        config: FlashConfig = FlashConfig.defaults(),
        usbManagerOverride: UsbManager? = null
    ) : this(context, config, usbManagerOverride, null)

    internal constructor(
        context: Context,
        config: FlashConfig = FlashConfig.defaults(),
        transportOpener: (UsbDeviceInfo, Int) -> SerialTransport
    ) : this(context, config, null, transportOpener)

    interface Callback<T> {
        fun onSuccess(result: T?)
        fun onError(error: FlashException)
    }

    private val appContext = context.applicationContext
    private val logger = FlashLogger().apply {
        verboseEnabled = config.verboseProtocolLogging
    }
    val chipRegistry: ChipRegistry = ChipRegistry.getDefault()
    private val usbManager = AndroidUsbManager(appContext, usbManagerOverride, logger)
    private val stubAssetLoader = StubAssetLoader(appContext)
    private val workerExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "esp-flash-worker").apply { isDaemon = true }
    }

    private val busyFlag = AtomicBoolean(false)

    @Volatile
    private var activeCancelFlag = AtomicBoolean(false)

    val connectedDevicesSync: List<UsbDeviceInfo>
        get() = usbManager.listConnectedDevices()

    val logs: List<FlashLogger.LogEntry>
        get() = logger.snapshot()

    val isBusy: Boolean
        get() = busyFlag.get()

    fun hasUsbPermission(device: UsbDeviceInfo): Boolean = usbManager.hasPermission(device)

    fun requestUsbPermission(device: UsbDeviceInfo, callback: (Boolean) -> Unit) {
        usbManager.requestPermission(device, callback)
    }

    fun addDeviceListener(listener: DeviceListener) = usbManager.addDeviceListener(listener)
    fun removeDeviceListener(listener: DeviceListener) = usbManager.removeDeviceListener(listener)
    fun addLogListener(listener: LogListener) = logger.addListener(listener)
    fun removeLogListener(listener: LogListener) = logger.removeListener(listener)
    fun clearLogs() = logger.clear()

    fun cancelActiveSession() {
        activeCancelFlag.set(true)
    }

    fun identifyChip(device: UsbDeviceInfo, callback: Callback<ChipInfo>) {
        if (!busyFlag.compareAndSet(false, true)) {
            callback.onError(FlashException(FlashErrorCode.INTERNAL_ERROR, "Another flash operation is active."))
            return
        }
        val cancelFlag = AtomicBoolean(false)
        activeCancelFlag = cancelFlag
        logger.verboseEnabled = config.verboseProtocolLogging

        workerExecutor.execute {
            try {
                if (transportOpenerOverride == null && !usbManager.hasPermission(device)) {
                    val granted = usbManager.requestPermissionBlocking(device)
                    if (!granted) {
                        throw FlashException(
                            FlashErrorCode.USB_PERMISSION_DENIED,
                            "USB permission denied for ${device.displayLabel}."
                        )
                    }
                }
                openAndEnterBootloader(
                    device = device,
                    baudRate = config.initialBaudRate,
                    resetProfile = config.resetProfile,
                    expectedChipName = null,
                    isCancelled = { cancelFlag.get() }
                ).use { transport ->
                    val session = EspProtocolSession(transport, logger) { cancelFlag.get() }
                    session.sync(resetProfile = config.resetProfile)
                    val baseChipInfo = session.detectChip(chipRegistry, config.explicitFlashSize?.bytes)
                    val ptErased = session.probePartitionTableErasedSafe(baseChipInfo)
                    callback.onSuccess(baseChipInfo.copy(isPartitionTableErased = ptErased))
                }
            } catch (e: FlashException) {
                logger.error("IDENTIFY", e.description, e.errorCode.name)
                callback.onError(e)
            } catch (e: Exception) {
                val fe = FlashException(FlashErrorCode.INTERNAL_ERROR, e.message ?: "Identify failed", e)
                logger.error("IDENTIFY", fe.description, fe.errorCode.name)
                callback.onError(fe)
            } finally {
                busyFlag.set(false)
            }
        }
    }

    fun eraseFlash(
        device: UsbDeviceInfo,
        explicitSize: FirmwareMetadata.FlashSize?,
        callback: Callback<Void>
    ) {
        if (!busyFlag.compareAndSet(false, true)) {
            callback.onError(FlashException(FlashErrorCode.INTERNAL_ERROR, "Another flash operation is active."))
            return
        }
        val cancelFlag = AtomicBoolean(false)
        activeCancelFlag = cancelFlag
        logger.verboseEnabled = config.verboseProtocolLogging

        workerExecutor.execute {
            try {
                if (transportOpenerOverride == null && !usbManager.hasPermission(device)) {
                    val granted = usbManager.requestPermissionBlocking(device)
                    if (!granted) {
                        throw FlashException(FlashErrorCode.USB_PERMISSION_DENIED, "USB permission denied.")
                    }
                }
                openAndEnterBootloader(
                    device = device,
                    baudRate = config.initialBaudRate,
                    resetProfile = config.resetProfile,
                    expectedChipName = null,
                    isCancelled = { cancelFlag.get() }
                ).use { transport ->
                    val chipInfo = prepareOpenedSession(
                        transport = transport,
                        cfg = config,
                        explicitFlashSizeBytes = explicitSize?.bytes ?: config.explicitFlashSize?.bytes
                    ) { cancelFlag.get() }
                    val session = chipInfo.first
                    val info = chipInfo.second
                    if (info.isSecureDownloadModeEnabled) {
                        throw FlashException(
                            FlashErrorCode.SECURE_DOWNLOAD_RESTRICTED,
                            "ERASE_FLASH is blocked in Secure Download Mode."
                        )
                    }
                    val flashBytes = explicitSize?.bytes
                        ?: config.explicitFlashSize?.bytes
                        ?: info.takeIf { it.isFlashSizeReliable }?.detectedFlashSizeBytes
                        ?: EspProtocolHandler.DEFAULT_ERASE_FLASH_SIZE_BYTES
                    session.handler.eraseFlash(session, flashBytes)
                    logger.info("ERASE", "Full-chip ERASE_FLASH command completed cleanly.")
                    callback.onSuccess(null)
                }
            } catch (e: FlashException) {
                logger.error("ERASE", e.description, e.errorCode.name)
                callback.onError(e)
            } catch (e: Exception) {
                val fe = FlashException(FlashErrorCode.INTERNAL_ERROR, e.message ?: "Erase failed", e)
                logger.error("ERASE", fe.description, fe.errorCode.name)
                callback.onError(fe)
            } finally {
                busyFlag.set(false)
            }
        }
    }

    fun eraseRegion(
        device: UsbDeviceInfo,
        offset: Long,
        size: Long,
        explicitSize: FirmwareMetadata.FlashSize?,
        callback: Callback<Void>
    ) {
        if (!busyFlag.compareAndSet(false, true)) {
            callback.onError(FlashException(FlashErrorCode.INTERNAL_ERROR, "Another flash operation is active."))
            return
        }
        val cancelFlag = AtomicBoolean(false)
        activeCancelFlag = cancelFlag
        logger.verboseEnabled = config.verboseProtocolLogging

        workerExecutor.execute {
            try {
                if (transportOpenerOverride == null && !usbManager.hasPermission(device)) {
                    val granted = usbManager.requestPermissionBlocking(device)
                    if (!granted) {
                        throw FlashException(FlashErrorCode.USB_PERMISSION_DENIED, "USB permission denied.")
                    }
                }
                openAndEnterBootloader(
                    device = device,
                    baudRate = config.initialBaudRate,
                    resetProfile = config.resetProfile,
                    expectedChipName = null,
                    isCancelled = { cancelFlag.get() }
                ).use { transport ->
                    val (session, info) = prepareOpenedSession(
                        transport = transport,
                        cfg = config,
                        explicitFlashSizeBytes = explicitSize?.bytes ?: config.explicitFlashSize?.bytes
                    ) { cancelFlag.get() }
                    if (info.isSecureDownloadModeEnabled) {
                        throw FlashException(
                            FlashErrorCode.SECURE_DOWNLOAD_RESTRICTED,
                            "ERASE_REGION is blocked in Secure Download Mode."
                        )
                    }
                    session.handler.eraseRegion(session, offset, size)
                    logger.info("ERASE", "ERASE_REGION [0x${offset.toString(16)} + $size B] completed cleanly.")
                    callback.onSuccess(null)
                }
            } catch (e: FlashException) {
                logger.error("ERASE", e.description, e.errorCode.name)
                callback.onError(e)
            } catch (e: Exception) {
                val fe = FlashException(FlashErrorCode.INTERNAL_ERROR, e.message ?: "Erase region failed", e)
                callback.onError(fe)
            } finally {
                busyFlag.set(false)
            }
        }
    }

    fun pulseManualReset(
        device: UsbDeviceInfo,
        holdBootPin: Boolean,
        callback: Callback<Void>
    ) {
        if (!busyFlag.compareAndSet(false, true)) {
            callback.onError(FlashException(FlashErrorCode.INTERNAL_ERROR, "Another flash operation is active."))
            return
        }
        val cancelFlag = AtomicBoolean(false)
        activeCancelFlag = cancelFlag
        logger.verboseEnabled = config.verboseProtocolLogging

        workerExecutor.execute {
            try {
                if (transportOpenerOverride == null && !usbManager.hasPermission(device)) {
                    val granted = usbManager.requestPermissionBlocking(device)
                    if (!granted) {
                        throw FlashException(FlashErrorCode.USB_PERMISSION_DENIED, "USB permission denied.")
                    }
                }
                openTransport(device, config.initialBaudRate).use { transport ->
                    AndroidUsbManager.directRtsEnReset(
                        transport = transport,
                        holdBootPin = holdBootPin,
                        logger = logger,
                        isCancelled = { cancelFlag.get() }
                    )
                    callback.onSuccess(null)
                }
            } catch (e: FlashException) {
                logger.error("RESET", e.description, e.errorCode.name)
                callback.onError(e)
            } catch (e: Exception) {
                val fe = FlashException(FlashErrorCode.INTERNAL_ERROR, e.message ?: "Manual reset failed", e)
                logger.error("RESET", fe.description, fe.errorCode.name)
                callback.onError(fe)
            } finally {
                busyFlag.set(false)
            }
        }
    }

    fun flash(request: FlashRequest, listener: FlashListener): CancelToken {
        val cancelFlag = AtomicBoolean(false)
        val token = object : CancelToken {
            override fun cancel() {
                cancelFlag.set(true)
                activeCancelFlag.set(true)
            }
            override fun isCancelled(): Boolean = cancelFlag.get()
        }

        if (!busyFlag.compareAndSet(false, true)) {
            listener.onError(FlashException(FlashErrorCode.INTERNAL_ERROR, "Another flash operation is already active."))
            return token
        }
        activeCancelFlag = cancelFlag
        val cfg = config
        logger.verboseEnabled = cfg.verboseProtocolLogging

        workerExecutor.execute {
            val startMs = System.currentTimeMillis()
            val tempFiles = mutableListOf<File>()
            try {
                request.layout.validate(cfg.maxFirmwareSizeBytes)

                listener.onStateChanged(FlashState.USB_PERMISSION)
                if (transportOpenerOverride == null && !usbManager.hasPermission(request.device)) {
                    val granted = usbManager.requestPermissionBlocking(request.device)
                    if (!granted) {
                        throw FlashException(
                            FlashErrorCode.USB_PERMISSION_DENIED,
                            "USB Host permission denied for ${request.device.displayLabel}."
                        )
                    }
                }

                listener.onStateChanged(FlashState.SYNCING)
                openAndEnterBootloader(
                    device = request.device,
                    baudRate = cfg.initialBaudRate,
                    resetProfile = cfg.resetProfile,
                    expectedChipName = request.expectedChipName,
                    isCancelled = { cancelFlag.get() }
                ).use { transport ->
                    val session = EspProtocolSession(transport, logger) { cancelFlag.get() }
                    session.sync(
                        expectedChipName = request.expectedChipName,
                        resetProfile = cfg.resetProfile
                    )

                    listener.onStateChanged(FlashState.CHIP_DETECTION)
                    val explicitCapBytes = request.flashSizeOverride?.bytes ?: cfg.explicitFlashSize?.bytes
                    val chipInfo = session.detectChip(chipRegistry, explicitCapBytes)

                    // Enforce strict chip mismatch guard if expectedChipName set
                    val expected = request.expectedChipName
                    if (!expected.isNullOrBlank() &&
                        ChipRegistry.normalizeName(expected) != ChipRegistry.normalizeName(chipInfo.chipName)
                    ) {
                        throw FlashException(
                            FlashErrorCode.CHIP_MISMATCH,
                            "Selected board expects $expected, but connected silicon is ${chipInfo.chipName}."
                        )
                    }

                    val resolvedSpiSize = explicitCapBytes
                        ?: chipInfo.takeIf { it.isFlashSizeReliable }?.detectedFlashSizeBytes
                        ?: request.expectedFlashSizeBytes.takeIf { it > 0L }
                        ?: request.layout.flashSize?.bytes
                        ?: EspProtocolHandler.DEFAULT_ERASE_FLASH_SIZE_BYTES
                    // Validate layout against hardware silicon & detected flash size
                    val ceilingBytes = explicitCapBytes
                        ?: chipInfo.takeIf { it.isFlashSizeReliable }?.detectedFlashSizeBytes
                        ?: -1L
                    request.layout.validate(cfg.maxFirmwareSizeBytes, ceilingBytes, chipInfo.capabilities)

                    if (cfg.useStub) {
                        listener.onStateChanged(FlashState.STUB_LOADING)
                        try {
                            session.uploadAndEnterStub(chipInfo, stubAssetLoader)
                        } catch (e: FlashException) {
                            if (cfg.allowRomFallback &&
                                e.errorCode != FlashErrorCode.CANCELLED &&
                                e.errorCode != FlashErrorCode.USB_DISCONNECTED
                            ) {
                                logger.warn("STUB", "Stub upload failed (${e.description}); falling back to ROM_ONLY.")
                                session.sync()
                            } else {
                                throw e
                            }
                        }
                    }

                    // Re-attach SPI / set params once stub or ROM is active
                    if (session.mode == ProtocolMode.ROM_ONLY) {
                        session.handler.attachSpiFlash(session, 0)
                    }
                    session.setSpiFlashParams(resolvedSpiSize)

                    val segments = request.layout.segments.sortedBy { it.flashOffset }
                    // Resolve per-segment verification & block size BEFORE erasing/writing so unsupported explicit modes fail cleanly early
                    val segmentVerificationPlan = segments.associateWith { seg ->
                        resolveSegmentVerification(
                            verificationMode = cfg.verificationMode,
                            chipInfo = chipInfo,
                            session = session,
                            flashOffset = seg.flashOffset,
                            sizeBytes = seg.resolveSizeBytes().coerceAtLeast(1L)
                        )
                    }
                    val blockSize = resolveWriteBlockSize(session.mode, chipInfo.capabilities)

                    // Baud rate switch with bounded adaptive fallback 921600 -> 460800 -> 230400 -> 115200
                    if (cfg.autoBaudSwitch &&
                        cfg.targetBaudRate > cfg.initialBaudRate &&
                        chipInfo.capabilities.supportsChangeBaud
                    ) {
                        negotiateAdaptiveBaud(
                            session = session,
                            transport = transport,
                            cfg = cfg,
                            resolvedSpiSize = resolvedSpiSize
                        )
                    }

                    listener.onStateChanged(FlashState.FLASH_PREPARATION)
                    if (request.eraseAllBeforeFlash) {
                        if (chipInfo.isSecureDownloadModeEnabled) {
                            throw FlashException(
                                FlashErrorCode.SECURE_DOWNLOAD_RESTRICTED,
                                "Full-chip erase is blocked in Secure Download Mode."
                            )
                        }
                        session.handler.eraseFlash(session, resolvedSpiSize)
                    }

                    val patchNotes = mutableListOf<String>()
                    val totalRawBytes = segments.sumOf { it.resolveSizeBytes() }.coerceAtLeast(1L)
                    var processedRawBytes = 0L
                    val summaries = mutableListOf<FlashResult.SegmentSummary>()
                    val methodsUsed = linkedSetOf<String>()
                    var firstUnsupportedReason: String? = null

                    segments.forEachIndexed { idx, segment ->
                        if (cancelFlag.get()) {
                            throw FlashException(FlashErrorCode.CANCELLED, "Flash session cancelled.")
                        }

                        val activeSource = prepareSegmentSource(
                            segment = segment,
                            cfg = cfg,
                            flashSizeOverride = request.flashSizeOverride,
                            layout = request.layout,
                            chipInfo = chipInfo,
                            tempFiles = tempFiles,
                            patchNotes = patchNotes
                        )

                        // Stream MD5 of final content written to flash + pre-compress to cache temp file if enabled
                        val expectedMd5Hex: String
                        val wantCompress = cfg.useCompression && session.handler.supportsCompression(chipInfo.capabilities)
                        val uncompressedSize = activeSource.sizeBytes()

                        val uploadFile: File?
                        if (wantCompress) {
                            val compressedFile = File.createTempFile("esp_defl_", ".zz", appContext.cacheDir)
                            tempFiles += compressedFile
                            expectedMd5Hex = streamHashAndDeflate(activeSource, compressedFile)
                            uploadFile = compressedFile
                        } else {
                            expectedMd5Hex = streamMd5Only(activeSource)
                            uploadFile = null
                        }

                        listener.onStateChanged(FlashState.FLASHING)
                        val totalTransferLen = uploadFile?.length() ?: uncompressedSize
                        val numBlocks = ((totalTransferLen + blockSize - 1L) / blockSize).toInt().coerceAtLeast(1)

                        val segVerification = segmentVerificationPlan.getValue(segment)
                        val isLastSegment = idx == segments.lastIndex
                        val needsPostWriteVerify = segVerification is VerificationResolution.VerifyWithMd5 ||
                            segVerification is VerificationResolution.VerifyWithReadback
                        val stayInLoader = !isLastSegment || needsPostWriteVerify || !cfg.rebootAfterFlash

                        var segmentAttemptsRemaining = ADAPTIVE_BAUD_STEPS.size
                        var didCompress = false
                        while (true) {
                            try {
                                didCompress = session.handler.flashBegin(
                                    session = session,
                                    capabilities = chipInfo.capabilities,
                                    offset = segment.flashOffset,
                                    uncompressedSize = uncompressedSize,
                                    blockSize = blockSize,
                                    blockCount = numBlocks,
                                    useCompression = wantCompress
                                )

                                val blockBuf = ByteArray(blockSize)
                                val streamInput = if (didCompress && uploadFile != null) {
                                    FileInputStream(uploadFile)
                                } else {
                                    activeSource.openStream()
                                }

                                var seq = 0
                                var writtenRawForSeg = 0L
                                streamInput.use { input ->
                                    while (true) {
                                        if (cancelFlag.get()) {
                                            throw FlashException(FlashErrorCode.CANCELLED, "Flash cancelled during block transfer.")
                                        }
                                        val readLen = readChunkUpTo(input, blockBuf)
                                        if (readLen <= 0) break

                                        val payload = if (readLen == blockSize || didCompress) {
                                            if (readLen == blockSize) blockBuf else blockBuf.copyOf(readLen)
                                        } else {
                                            // Uncompressed ROM/stub block padded with 0xFF
                                            ByteArray(blockSize) { 0xFF.toByte() }.also { padded ->
                                                System.arraycopy(blockBuf, 0, padded, 0, readLen)
                                            }
                                        }

                                        session.handler.flashBlock(session, seq, payload, didCompress)
                                        seq++

                                        val rawDelta = if (didCompress) {
                                            val fraction = readLen.toDouble() / totalTransferLen.coerceAtLeast(1L).toDouble()
                                            (uncompressedSize * fraction).toLong().coerceAtLeast(1L)
                                        } else {
                                            readLen.toLong()
                                        }
                                        writtenRawForSeg = minOf(uncompressedSize, writtenRawForSeg + rawDelta)
                                        val curProcessed = processedRawBytes + writtenRawForSeg
                                        val elapsedSec = ((System.currentTimeMillis() - startMs).coerceAtLeast(1L)) / 1000.0
                                        val rate = (curProcessed / elapsedSec).toLong()

                                        listener.onProgress(
                                            FlashProgress(
                                                state = FlashState.FLASHING,
                                                currentSegmentIndex = idx,
                                                totalSegments = segments.size,
                                                segmentName = segment.source.description,
                                                segmentOffset = segment.flashOffset,
                                                segmentPercent = ((writtenRawForSeg * 100L) / uncompressedSize.coerceAtLeast(1L)).toInt().coerceIn(0, 100),
                                                overallPercent = ((curProcessed * 100L) / totalRawBytes).toInt().coerceIn(0, 100),
                                                totalBytesProcessed = curProcessed,
                                                totalBytes = totalRawBytes,
                                                currentBaudRate = transport.currentBaudRate,
                                                bytesPerSecond = rate,
                                                message = "Writing ${segment.source.description}"
                                            )
                                        )
                                    }
                                }
                                session.handler.flashEnd(
                                    session = session,
                                    stayInLoader = stayInLoader,
                                    compressed = didCompress
                                )
                                break
                            } catch (e: FlashException) {
                                val nextDownBaud = nextAdaptiveLowerBaud(
                                    currentBaud = transport.currentBaudRate,
                                    floorBaud = cfg.initialBaudRate
                                )
                                val canDownshift = cfg.autoBaudSwitch &&
                                    chipInfo.capabilities.supportsChangeBaud &&
                                    segmentAttemptsRemaining > 1 &&
                                    nextDownBaud != null &&
                                    isAdaptiveBaudRetryableError(e.errorCode)
                                if (!canDownshift) {
                                    throw e
                                }
                                segmentAttemptsRemaining--
                                logger.warn(
                                    "BAUD",
                                    "Transfer failed at ${transport.currentBaudRate} bps (${e.errorCode.name}); downshifting to $nextDownBaud bps and retrying segment '${segment.source.description}'."
                                )
                                downshiftSessionBaud(
                                    session = session,
                                    transport = transport,
                                    nextBaud = nextDownBaud,
                                    resolvedSpiSize = resolvedSpiSize
                                )
                            }
                        }
                        processedRawBytes += uncompressedSize

                        var isSegVerified = false
                        when (segVerification) {
                            is VerificationResolution.VerifyWithMd5 -> {
                                listener.onStateChanged(FlashState.VERIFYING)
                                val deviceMd5 = session.handler.computeFlashMd5(session, segment.flashOffset, uncompressedSize)
                                if (!deviceMd5.equals(expectedMd5Hex, ignoreCase = true)) {
                                    throw FlashException(
                                        FlashErrorCode.FLASH_VERIFY_FAILED,
                                        "MD5 mismatch on '${segment.source.description}' at 0x${segment.flashOffset.toString(16)}: expected $expectedMd5Hex, device $deviceMd5."
                                    )
                                }
                                isSegVerified = true
                                methodsUsed += "MD5"
                                logger.info("VERIFY", "MD5 verified for ${segment.source.description}: $deviceMd5")
                            }
                            is VerificationResolution.VerifyWithReadback -> {
                                listener.onStateChanged(FlashState.VERIFYING)
                                verifyReadbackStreaming(
                                    session = session,
                                    flashOffset = segment.flashOffset,
                                    expectedSize = uncompressedSize,
                                    expectedSource = activeSource,
                                    segmentLabel = segment.source.description
                                )
                                isSegVerified = true
                                methodsUsed += "READBACK"
                                logger.info("VERIFY", "Readback verified for ${segment.source.description} ($uncompressedSize B)")
                            }
                            is VerificationResolution.UnsupportedInMode -> {
                                if (firstUnsupportedReason == null) {
                                    firstUnsupportedReason = segVerification.reason
                                }
                            }
                            VerificationResolution.DisabledByUser -> Unit
                        }

                        summaries += FlashResult.SegmentSummary(
                            name = segment.source.description,
                            flashOffset = segment.flashOffset,
                            sizeBytes = uncompressedSize,
                            isVerified = isSegVerified,
                            md5Hex = expectedMd5Hex
                        )
                    }

                    if (cfg.rebootAfterFlash) {
                        AndroidUsbManager.hardResetChip(transport, cfg.resetProfile, logger) { cancelFlag.get() }
                    }

                    val allVerified = summaries.isNotEmpty() && summaries.all { it.isVerified }
                    val (resultStatus, outcome, methodLabel, notice) = when {
                        allVerified -> Tuple4(
                            FlashResult.Status.FLASH_SUCCESS,
                            VerificationOutcome.VERIFIED,
                            methodsUsed.joinToString("+").ifEmpty { "MD5" },
                            null
                        )
                        firstUnsupportedReason != null -> Tuple4(
                            FlashResult.Status.FLASH_SUCCESS_WITHOUT_VERIFICATION,
                            VerificationOutcome.VERIFICATION_UNSUPPORTED,
                            "UNSUPPORTED",
                            firstUnsupportedReason
                        )
                        else -> Tuple4(
                            FlashResult.Status.FLASH_SUCCESS_WITHOUT_VERIFICATION,
                            VerificationOutcome.NOT_VERIFIED,
                            "NONE",
                            "Verification was disabled by configuration (NONE)."
                        )
                    }

                    val result = FlashResult(
                        status = resultStatus,
                        chipInfo = chipInfo,
                        executionMode = session.mode.name,
                        verificationMethodUsed = methodLabel,
                        effectiveBaudRate = transport.currentBaudRate,
                        durationMs = System.currentTimeMillis() - startMs,
                        segmentSummaries = summaries,
                        headerPatchNotes = patchNotes,
                        verificationOutcome = outcome,
                        verificationNotice = notice
                    )
                    listener.onStateChanged(FlashState.COMPLETED)
                    listener.onComplete(result)
                }
            } catch (e: FlashException) {
                logger.error("FLASH", e.description, e.errorCode.name)
                listener.onError(e)
            } catch (e: Exception) {
                val fe = FlashException(FlashErrorCode.INTERNAL_ERROR, e.message ?: "Flash failed unexpectedly", e)
                logger.error("FLASH", fe.description, fe.errorCode.name)
                listener.onError(fe)
            } finally {
                tempFiles.forEach { file ->
                    try {
                        file.delete()
                    } catch (_: Exception) {
                    }
                }
                busyFlag.set(false)
            }
        }
        return token
    }

    fun verifyFlash(request: FlashRequest, listener: FlashListener): CancelToken {
        val cancelFlag = AtomicBoolean(false)
        val token = object : CancelToken {
            override fun cancel() {
                cancelFlag.set(true)
                activeCancelFlag.set(true)
            }
            override fun isCancelled(): Boolean = cancelFlag.get()
        }

        if (!busyFlag.compareAndSet(false, true)) {
            listener.onError(FlashException(FlashErrorCode.INTERNAL_ERROR, "Another flash operation is already active."))
            return token
        }
        activeCancelFlag = cancelFlag
        val cfg = config
        logger.verboseEnabled = cfg.verboseProtocolLogging

        workerExecutor.execute {
            val startMs = System.currentTimeMillis()
            val tempFiles = mutableListOf<File>()
            try {
                request.layout.validate(cfg.maxFirmwareSizeBytes)
                listener.onStateChanged(FlashState.USB_PERMISSION)
                if (transportOpenerOverride == null && !usbManager.hasPermission(request.device)) {
                    if (!usbManager.requestPermissionBlocking(request.device)) {
                        throw FlashException(FlashErrorCode.USB_PERMISSION_DENIED, "USB permission denied.")
                    }
                }

                openAndEnterBootloader(
                    device = request.device,
                    baudRate = cfg.initialBaudRate,
                    resetProfile = cfg.resetProfile,
                    expectedChipName = request.expectedChipName,
                    isCancelled = { cancelFlag.get() }
                ).use { transport ->
                    val spiOverride = request.flashSizeOverride?.bytes
                        ?: cfg.explicitFlashSize?.bytes
                        ?: request.expectedFlashSizeBytes.takeIf { it > 0L }
                        ?: request.layout.flashSize?.bytes
                    val (session, chipInfo) = prepareOpenedSession(
                        transport = transport,
                        cfg = cfg,
                        explicitFlashSizeBytes = request.flashSizeOverride?.bytes ?: cfg.explicitFlashSize?.bytes,
                        fallbackFlashSizeBytes = spiOverride,
                        expectedChipName = request.expectedChipName
                    ) { cancelFlag.get() }

                    val segments = request.layout.segments.sortedBy { it.flashOffset }
                    val plan = segments.associateWith { seg ->
                        resolveSegmentVerification(
                            verificationMode = FlashConfig.VerificationMode.MD5,
                            chipInfo = chipInfo,
                            session = session,
                            flashOffset = seg.flashOffset,
                            sizeBytes = seg.resolveSizeBytes().coerceAtLeast(1L)
                        )
                    }

                    listener.onStateChanged(FlashState.VERIFYING)
                    val totalBytes = segments.sumOf { it.resolveSizeBytes() }.coerceAtLeast(1L)
                    var processed = 0L
                    val summaries = mutableListOf<FlashResult.SegmentSummary>()
                    val patchNotes = mutableListOf<String>()
                    val methodsUsed = linkedSetOf<String>()

                    segments.forEachIndexed { idx, seg ->
                        if (cancelFlag.get()) throw FlashException(FlashErrorCode.CANCELLED, "Verification cancelled.")
                        val activeSource = prepareSegmentSource(
                            segment = seg,
                            cfg = cfg,
                            flashSizeOverride = request.flashSizeOverride,
                            layout = request.layout,
                            chipInfo = chipInfo,
                            tempFiles = tempFiles,
                            patchNotes = patchNotes
                        )
                        val size = activeSource.sizeBytes()
                        val expectedMd5 = streamMd5Only(activeSource)

                        when (plan.getValue(seg)) {
                            VerificationResolution.VerifyWithMd5 -> {
                                val actualMd5 = session.handler.computeFlashMd5(session, seg.flashOffset, size)
                                if (!actualMd5.equals(expectedMd5, ignoreCase = true)) {
                                    throw FlashException(
                                        FlashErrorCode.FLASH_VERIFY_FAILED,
                                        "Verification mismatch on '${seg.source.description}': expected $expectedMd5, device $actualMd5."
                                    )
                                }
                                methodsUsed += "MD5"
                            }
                            VerificationResolution.VerifyWithReadback -> {
                                verifyReadbackStreaming(
                                    session = session,
                                    flashOffset = seg.flashOffset,
                                    expectedSize = size,
                                    expectedSource = activeSource,
                                    segmentLabel = seg.source.description
                                )
                                methodsUsed += "READBACK"
                            }
                            is VerificationResolution.UnsupportedInMode -> {
                                val unsup = plan.getValue(seg) as VerificationResolution.UnsupportedInMode
                                throw FlashException(unsup.errorCode, unsup.reason)
                            }
                            VerificationResolution.DisabledByUser -> {
                                throw FlashException(FlashErrorCode.UNSUPPORTED_CAPABILITY, "Verification is disabled.")
                            }
                        }

                        processed += size
                        listener.onProgress(
                            FlashProgress(
                                state = FlashState.VERIFYING,
                                currentSegmentIndex = idx,
                                totalSegments = segments.size,
                                segmentName = seg.source.description,
                                segmentOffset = seg.flashOffset,
                                segmentPercent = 100,
                                overallPercent = ((processed * 100L) / totalBytes).toInt().coerceIn(0, 100),
                                totalBytesProcessed = processed,
                                totalBytes = totalBytes,
                                currentBaudRate = transport.currentBaudRate,
                                message = "Verified ${seg.source.description}"
                            )
                        )
                        summaries += FlashResult.SegmentSummary(
                            name = seg.source.description,
                            flashOffset = seg.flashOffset,
                            sizeBytes = size,
                            isVerified = true,
                            md5Hex = expectedMd5
                        )
                    }

                    val result = FlashResult(
                        status = FlashResult.Status.VERIFICATION_COMPLETE,
                        chipInfo = chipInfo,
                        executionMode = session.mode.name,
                        verificationMethodUsed = methodsUsed.joinToString("+").ifEmpty { "MD5" },
                        effectiveBaudRate = transport.currentBaudRate,
                        durationMs = System.currentTimeMillis() - startMs,
                        segmentSummaries = summaries,
                        headerPatchNotes = patchNotes,
                        verificationOutcome = VerificationOutcome.VERIFIED
                    )
                    listener.onStateChanged(FlashState.COMPLETED)
                    listener.onComplete(result)
                }
            } catch (e: FlashException) {
                logger.error("VERIFY", e.description, e.errorCode.name)
                listener.onError(e)
            } catch (e: Exception) {
                val fe = FlashException(FlashErrorCode.INTERNAL_ERROR, e.message ?: "Verify failed", e)
                listener.onError(fe)
            } finally {
                tempFiles.forEach { file ->
                    try {
                        file.delete()
                    } catch (_: Exception) {
                    }
                }
                busyFlag.set(false)
            }
        }
        return token
    }

    override fun close() {
        cancelActiveSession()
        usbManager.close()
        workerExecutor.shutdownNow()
    }

    private fun openAndEnterBootloader(
        device: UsbDeviceInfo,
        baudRate: Int,
        resetProfile: FlashConfig.ResetProfile,
        expectedChipName: String?,
        isCancelled: () -> Boolean
    ): SerialTransport {
        val transport = openTransport(device, baudRate)
        val shouldWatchReenum = transportOpenerOverride == null &&
            resetProfile != FlashConfig.ResetProfile.NO_RESET &&
            device.vendorId == AndroidUsbManager.ESPRESSIF_VID &&
            device.productId in NATIVE_USB_REENUM_SOURCE_PIDS
        try {
            AndroidUsbManager.enterBootloaderReset(transport, resetProfile, logger, isCancelled)
        } catch (e: FlashException) {
            try {
                transport.close()
            } catch (_: Exception) {
            }
            if (shouldWatchReenum && e.errorCode == FlashErrorCode.USB_DISCONNECTED) {
                return reopenAfterReenumeration(device, baudRate, expectedChipName, resetProfile, isCancelled)
            }
            throw e
        }
        if (shouldWatchReenum) {
            val live = usbManager.listConnectedDevices()
            val stillPresentSamePid = live.any {
                it.vendorId == device.vendorId &&
                    it.productId == device.productId &&
                    (device.serialNumber.isNullOrBlank() || it.serialNumber == device.serialNumber)
            }
            if (!stillPresentSamePid) {
                try {
                    transport.close()
                } catch (_: Exception) {
                }
                return reopenAfterReenumeration(device, baudRate, expectedChipName, resetProfile, isCancelled)
            }
        }
        return transport
    }

    private fun reopenAfterReenumeration(
        previousDevice: UsbDeviceInfo,
        baudRate: Int,
        expectedChipName: String?,
        resetProfile: FlashConfig.ResetProfile,
        isCancelled: () -> Boolean
    ): SerialTransport {
        logger.info("USB", "Waiting for native USB re-enumeration from ${previousDevice.vidPidHex}…")
        val reenumerated = try {
            usbManager.waitForReenumeration(
                previousDevice = previousDevice,
                isCancelled = isCancelled
            )
        } catch (e: FlashException) {
            if (e.errorCode == FlashErrorCode.USB_DISCONNECTED) {
                val advice = EspProtocolSession.buildBootloaderSyncRecoveryAdvice(
                    chipName = expectedChipName,
                    bridgeType = previousDevice.bridgeType,
                    resetProfile = resetProfile
                )
                throw FlashException(
                    errorCode = FlashErrorCode.BOOTLOADER_SYNC_FAILED,
                    description = e.description,
                    cause = e,
                    recommendedAction = advice.summary,
                    recoveryAdvice = advice
                )
            }
            throw e
        }
        if (!usbManager.hasPermission(reenumerated)) {
            if (!usbManager.requestPermissionBlocking(reenumerated)) {
                throw FlashException(
                    FlashErrorCode.USB_PERMISSION_DENIED,
                    "USB Host permission denied for re-enumerated device ${reenumerated.displayLabel}."
                )
            }
        }
        return openTransport(reenumerated, baudRate)
    }

    private fun negotiateAdaptiveBaud(
        session: EspProtocolSession,
        transport: SerialTransport,
        cfg: FlashConfig,
        resolvedSpiSize: Long
    ) {
        val candidates = buildBaudCandidates(cfg.targetBaudRate, cfg.initialBaudRate)
        if (candidates.isEmpty()) return
        for (baud in candidates) {
            if (baud == transport.currentBaudRate) return
            try {
                session.changeBaudRate(baud)
                // Lightweight idempotent link stability check at candidate baud
                session.setSpiFlashParams(resolvedSpiSize)
                logger.info("BAUD", "Adaptive baud handshake verified at $baud bps")
                return
            } catch (e: FlashException) {
                if (!isAdaptiveBaudRetryableError(e.errorCode) && e.errorCode != FlashErrorCode.UNSUPPORTED_CAPABILITY) {
                    throw e
                }
                logger.warn("BAUD", "Baud $baud unstable (${e.errorCode.name}); trying next lower baud rate.")
                // Ensure host returns to a known lower speed before attempting the next step
                val fallbackBaud = nextAdaptiveLowerBaud(baud, cfg.initialBaudRate) ?: cfg.initialBaudRate
                if (transport.currentBaudRate != fallbackBaud) {
                    try {
                        transport.setBaudRate(fallbackBaud)
                        transport.purgeBuffers()
                        session.resetParser()
                    } catch (_: Exception) {
                    }
                }
            }
        }
        logger.warn("BAUD", "Continuing at safe fallback baud ${transport.currentBaudRate} bps.")
    }

    private fun downshiftSessionBaud(
        session: EspProtocolSession,
        transport: SerialTransport,
        nextBaud: Int,
        resolvedSpiSize: Long
    ) {
        try {
            session.changeBaudRate(nextBaud)
            session.setSpiFlashParams(resolvedSpiSize)
        } catch (e: FlashException) {
            if (!isAdaptiveBaudRetryableError(e.errorCode)) {
                throw e
            }
            // If high-speed baud became out of sync, reset host baud to nextBaud and verify sync
            try {
                transport.setBaudRate(nextBaud)
                transport.purgeBuffers()
                session.resetParser()
                session.sync(attempts = 3)
                session.setSpiFlashParams(resolvedSpiSize)
            } catch (recoverErr: FlashException) {
                if (recoverErr.errorCode == FlashErrorCode.CANCELLED ||
                    recoverErr.errorCode == FlashErrorCode.USB_DISCONNECTED
                ) {
                    throw recoverErr
                }
                throw e
            }
        }
    }

    private fun prepareOpenedSession(
        transport: SerialTransport,
        cfg: FlashConfig,
        explicitFlashSizeBytes: Long?,
        fallbackFlashSizeBytes: Long? = null,
        expectedChipName: String? = null,
        isCancelled: () -> Boolean
    ): Pair<EspProtocolSession, ChipInfo> {
        val session = EspProtocolSession(transport, logger, isCancelled)
        session.sync(expectedChipName = expectedChipName, resetProfile = cfg.resetProfile)
        val chipInfo = session.detectChip(chipRegistry, explicitFlashSizeBytes)
        if (cfg.useStub) {
            try {
                session.uploadAndEnterStub(chipInfo, stubAssetLoader)
            } catch (e: FlashException) {
                if (cfg.allowRomFallback &&
                    e.errorCode != FlashErrorCode.CANCELLED &&
                    e.errorCode != FlashErrorCode.USB_DISCONNECTED
                ) {
                    logger.warn("STUB", "Stub upload failed (${e.description}); continuing in ROM_ONLY mode.")
                    session.sync(expectedChipName = chipInfo.chipName, resetProfile = cfg.resetProfile)
                } else {
                    throw e
                }
            }
        }
        if (session.mode == ProtocolMode.ROM_ONLY) {
            session.handler.attachSpiFlash(session, 0)
        }
        val spiSize = explicitFlashSizeBytes
            ?: chipInfo.takeIf { it.isFlashSizeReliable }?.detectedFlashSizeBytes
            ?: fallbackFlashSizeBytes?.takeIf { it > 0L }
            ?: EspProtocolHandler.DEFAULT_ERASE_FLASH_SIZE_BYTES
        session.setSpiFlashParams(spiSize)
        return session to chipInfo
    }

    private fun prepareSegmentSource(
        segment: FlashSegment,
        cfg: FlashConfig,
        flashSizeOverride: FirmwareMetadata.FlashSize?,
        layout: FlashLayout,
        chipInfo: ChipInfo,
        tempFiles: MutableList<File>,
        patchNotes: MutableList<String>
    ): FirmwareSource {
        if (cfg.headerPatchMode != FlashConfig.HeaderPatchMode.AUTO ||
            (segment.imageType != FlashSegment.ImageType.BOOTLOADER &&
                segment.imageType != FlashSegment.ImageType.MERGED)
        ) {
            return segment.source
        }
        val blStreamOffset = if (segment.imageType == FlashSegment.ImageType.BOOTLOADER) {
            0L
        } else {
            chipInfo.capabilities.bootloaderFlashOffset.toLong()
        }
        val targetMode = cfg.explicitFlashMode ?: layout.flashMode
        val targetFreq = cfg.explicitFlashFreq ?: layout.flashFreq
        val targetSize = cfg.explicitFlashSize ?: flashSizeOverride
        val tempWorkspace = File(appContext.cacheDir, "esp_flash_temp").apply { mkdirs() }
        val patched = FlashImageParser.createPatchedTempFile(
            source = segment.source,
            bootloaderOffsetInStream = blStreamOffset,
            targetMode = targetMode,
            targetFreq = targetFreq,
            targetSize = targetSize,
            cacheDir = tempWorkspace,
            forceRejectHeaderMutation = chipInfo.isSecureBootEnabled || chipInfo.isFlashEncryptionEnabled
        )
        if (patched != null) {
            tempFiles += patched.first
            patchNotes += patched.second
            patched.second.forEach { note -> logger.info("IMAGE", note) }
            return FirmwareSource.fromFile(patched.first)
        }
        return segment.source
    }

    private fun verifyReadbackStreaming(
        session: EspProtocolSession,
        flashOffset: Long,
        expectedSize: Long,
        expectedSource: FirmwareSource,
        segmentLabel: String
    ) {
        expectedSource.openStream().use { input ->
            val expectedChunk = ByteArray(StubProtocolHandler.STUB_READ_BLOCK_BYTES)
            var compared = 0L
            session.handler.readFlash(
                session = session,
                address = flashOffset,
                size = expectedSize
            ) { actualChunk, chunkLen, _, _ ->
                var posInChunk = 0
                while (posInChunk < chunkLen) {
                    val toRead = minOf(expectedChunk.size, chunkLen - posInChunk)
                    val got = readExactUpTo(input, expectedChunk, toRead)
                    if (got < toRead) {
                        throw FlashException(
                            FlashErrorCode.FLASH_VERIFY_FAILED,
                            "Local image stream ended early at +$compared B while verifying '$segmentLabel'."
                        )
                    }
                    for (i in 0 until toRead) {
                        if (actualChunk[posInChunk + i] != expectedChunk[i]) {
                            val absAddr = flashOffset + compared + i
                            throw FlashException(
                                FlashErrorCode.FLASH_VERIFY_FAILED,
                                "Readback byte mismatch on '$segmentLabel' at 0x${absAddr.toString(16)}: expected 0x${(expectedChunk[i].toInt() and 0xFF).toString(16)}, flash 0x${(actualChunk[posInChunk + i].toInt() and 0xFF).toString(16)}."
                            )
                        }
                    }
                    compared += toRead
                    posInChunk += toRead
                }
            }
            if (compared != expectedSize || input.read() >= 0) {
                throw FlashException(
                    FlashErrorCode.FLASH_VERIFY_FAILED,
                    "Readback byte count mismatch on '$segmentLabel': compared $compared of $expectedSize bytes."
                )
            }
        }
    }

    private fun readExactUpTo(input: java.io.InputStream, buf: ByteArray, targetLen: Int): Int {
        var total = 0
        while (total < targetLen) {
            val n = input.read(buf, total, targetLen - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun openTransport(device: UsbDeviceInfo, baudRate: Int): SerialTransport {
        val override = transportOpenerOverride
        if (override != null) {
            return override(device, baudRate)
        }
        return usbManager.openTransport(device, baudRate)
    }

    private fun resolveSegmentVerification(
        verificationMode: FlashConfig.VerificationMode,
        chipInfo: ChipInfo,
        session: EspProtocolSession,
        flashOffset: Long,
        sizeBytes: Long
    ): VerificationResolution {
        if (verificationMode == FlashConfig.VerificationMode.NONE) {
            return VerificationResolution.DisabledByUser
        }

        if (chipInfo.isSecureDownloadModeEnabled) {
            val reason = "Secure Download Mode disables SPI_FLASH_MD5 and flash readback verification."
            if (verificationMode == FlashConfig.VerificationMode.MD5) {
                throw FlashException(FlashErrorCode.SECURE_DOWNLOAD_RESTRICTED, reason)
            }
            logger.warn("VERIFY", reason)
            return VerificationResolution.UnsupportedInMode(reason, FlashErrorCode.SECURE_DOWNLOAD_RESTRICTED)
        }

        val isRom = session.mode == ProtocolMode.ROM_ONLY
        val maxAddress = if (isRom) RomProtocolHandler.ROM_MAX_ADDRESS_BYTES else 0x1_0000_0000L
        val inAddressRange = flashOffset >= 0L && sizeBytes > 0L && flashOffset <= maxAddress - sizeBytes

        val canUseMd5 = session.handler.supportsFlashMd5(chipInfo.capabilities) &&
            inAddressRange &&
            sizeBytes <= session.handler.maxMd5SizeBytes(chipInfo.capabilities)
        if (canUseMd5) {
            return VerificationResolution.VerifyWithMd5
        }

        val withinReadbackLimit = !isRom || sizeBytes <= MAX_ROM_READBACK_BYTES
        val canUseReadback = session.handler.supportsReadFlash(chipInfo.capabilities) &&
            inAddressRange &&
            withinReadbackLimit
        if (canUseReadback) {
            logger.info(
                "VERIFY",
                "Routing verification at 0x${flashOffset.toString(16)} (${sizeBytes}B) to streaming READ_FLASH readback."
            )
            return VerificationResolution.VerifyWithReadback
        }

        val reason = when {
            !inAddressRange ->
                "Segment range exceeds 24-bit (< 16 MB) ROM verification limit; enable RAM stub."
            !session.handler.supportsFlashMd5(chipInfo.capabilities) && !session.handler.supportsReadFlash(chipInfo.capabilities) ->
                "${chipInfo.chipName} in ${session.mode.name} mode does not support SPI_FLASH_MD5 or readback; enable RAM stub to verify or use NONE/AUTO."
            else ->
                "${chipInfo.chipName} in ROM_ONLY mode exceeds safe 64B ROM readback limit (${MAX_ROM_READBACK_BYTES / 1024} KB); enable RAM stub to verify."
        }
        if (verificationMode == FlashConfig.VerificationMode.MD5) {
            throw FlashException(FlashErrorCode.UNSUPPORTED_CAPABILITY, reason)
        }
        logger.warn("VERIFY", reason)
        return VerificationResolution.UnsupportedInMode(reason, FlashErrorCode.UNSUPPORTED_CAPABILITY)
    }

    private sealed interface VerificationResolution {
        data object VerifyWithMd5 : VerificationResolution
        data object VerifyWithReadback : VerificationResolution
        data object DisabledByUser : VerificationResolution
        data class UnsupportedInMode(val reason: String, val errorCode: FlashErrorCode) : VerificationResolution
    }

    private data class Tuple4<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    companion object {
        const val ROM_WRITE_BLOCK_BYTES = 0x400 // 1024 bytes (upstream esptool FLASH_WRITE_SIZE for ROM)
        const val STUB_WRITE_BLOCK_BYTES = 16 * 1024 // 0x4000 (upstream esptool stub block size)
        const val STREAM_IO_BUFFER_BYTES = 16 * 1024
        const val MAX_ROM_READBACK_BYTES = 512L * 1024L
        const val WRITE_BLOCK_BYTES = STUB_WRITE_BLOCK_BYTES
        val ADAPTIVE_BAUD_STEPS = listOf(921600, 460800, 230400, 115200)
        private val NATIVE_USB_REENUM_SOURCE_PIDS = setOf(0x4001, 0x4002, 0x8000)

        @JvmStatic
        fun buildBaudCandidates(targetBaudRate: Int, floorBaudRate: Int): List<Int> {
            val result = mutableListOf<Int>()
            if (targetBaudRate > floorBaudRate) {
                result += targetBaudRate
            }
            for (step in ADAPTIVE_BAUD_STEPS) {
                if (step < targetBaudRate && step >= floorBaudRate && step !in result) {
                    result += step
                }
            }
            if (floorBaudRate > 0 && floorBaudRate !in result) {
                result += floorBaudRate
            }
            return result
        }

        @JvmStatic
        fun nextAdaptiveLowerBaud(currentBaud: Int, floorBaud: Int): Int? {
            return ADAPTIVE_BAUD_STEPS.firstOrNull { it < currentBaud && it >= floorBaud }
                ?: floorBaud.takeIf { it in 1 until currentBaud }
        }

        @JvmStatic
        fun isAdaptiveBaudRetryableError(code: FlashErrorCode): Boolean =
            code == FlashErrorCode.PACKET_CORRUPTION || code == FlashErrorCode.TRANSFER_TIMEOUT

        @JvmStatic
        fun resolveWriteBlockSize(
            mode: ProtocolMode,
            @Suppress("UNUSED_PARAMETER") capabilities: com.esp.flash.chips.ChipCapabilities
        ): Int {
            return when (mode) {
                ProtocolMode.ROM_ONLY -> ROM_WRITE_BLOCK_BYTES
                ProtocolMode.RAM_STUB -> STUB_WRITE_BLOCK_BYTES
            }
        }

        internal fun streamMd5Only(source: FirmwareSource): String {
            val md5 = MessageDigest.getInstance("MD5")
            val buf = ByteArray(STREAM_IO_BUFFER_BYTES)
            source.openStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md5.update(buf, 0, n)
                }
            }
            return ByteUtils.toHex(md5.digest())
        }

        internal fun streamHashAndDeflate(source: FirmwareSource, outFile: File): String {
            val md5 = MessageDigest.getInstance("MD5")
            val buf = ByteArray(STREAM_IO_BUFFER_BYTES)
            val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
            try {
                source.openStream().use { input ->
                    DeflaterOutputStream(FileOutputStream(outFile), deflater, STREAM_IO_BUFFER_BYTES).use { zos ->
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            md5.update(buf, 0, n)
                            zos.write(buf, 0, n)
                        }
                        zos.finish()
                    }
                }
            } finally {
                deflater.end()
            }
            return ByteUtils.toHex(md5.digest())
        }

        private fun readChunkUpTo(input: java.io.InputStream, buf: ByteArray): Int {
            var total = 0
            while (total < buf.size) {
                val n = input.read(buf, total, buf.size - total)
                if (n <= 0) break
                total += n
            }
            return total
        }
    }
}
