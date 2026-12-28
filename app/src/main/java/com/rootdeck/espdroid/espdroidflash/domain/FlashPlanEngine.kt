package com.rootdeck.espdroid.espdroidflash.domain

import android.content.Context
import androidx.core.net.toUri
import com.esp.flash.FlashConfig
import com.esp.flash.FlashException
import com.esp.flash.FlashRequest
import com.esp.flash.chips.ChipCapabilities
import com.esp.flash.chips.ChipInfo
import com.esp.flash.chips.ChipRegistry
import com.esp.flash.flash.FlashImageParser
import com.esp.flash.flash.FlashLayout
import com.esp.flash.flash.FlashSegment
import com.esp.flash.image.FirmwareMetadata
import com.esp.flash.image.FirmwareSource
import com.esp.flash.partition.PartitionCsvParser
import com.esp.flash.partition.PartitionEntry
import com.esp.flash.partition.PartitionTable
import com.esp.flash.partition.PartitionTableCompiler
import com.rootdeck.espdroid.espdroidflash.data.TempFileManager
import java.io.File
import java.util.Locale

/**
 * Evaluates preflight safety checks and constructs a validated [FlashLayout] + [FlashRequest].
 *
 * Three supported firmware configuration paths:
 * 1. **Path 1 — CSV-Assigned Partition & Optional Compiled Partition Table:**
 *    User assigns a `.bin` row to a partition parsed from the board's CSV (`offset`, `size`), or
 *    explicitly enables compiling `partition-table.bin` into its own read-only segment at the
 *    configured partition table offset (default `0x8000`, 4 KiB aligned). All partition names,
 *    types, subtypes, alignments, flash capacity bounds, and overlaps are validated first.
 * 2. **Path 2 — Manual Start / End Ceiling:**
 *    User specifies a 4-byte aligned Start address and an exclusive End capacity ceiling
 *    (`End > Start`, `End <= flashCapacity`, and `file.byteSize <= End - Start`). Actual bytes
 *    programmed equal `file.byteSize` (`[Start .. Start + file.byteSize)`), never unused ceiling slack.
 * 3. **Path 3 — Merged-Image & Bootloader Signature Detection:**
 *    Inspects binary payloads at stream offsets for ESP image magic (`0xE9` at chip-specific
 *    `bootloaderFlashOffset`, e.g., `0x0`, `0x1000`, or `0x2000` for P4/S31) and partition-table
 *    magic (`0x50AA` at the partition-table offset), keeping stream offsets distinct from target
 *    flash offsets and distinguishing merged images at `0x0` from standalone app images.
 */
class FlashPlanEngine(
    private val context: Context,
    private val chipRegistry: ChipRegistry = ChipRegistry.getDefault()
) {

    data class EvaluationResult(
        val evaluatedRows: List<BinEntryRow>,
        val compiledBinarySize: Int?,
        val compiledMd5Hex: String?,
        val compiledPartitionError: String?,
        val layout: FlashLayout?,
        val plannedSegments: List<PlannedSegmentUi>,
        val preflightReport: PreflightReport,
        val flashRequest: FlashRequest?
    )

    fun evaluate(state: FlashCoordinatorUiState, availableCacheBytes: Long): EvaluationResult {
        val checks = mutableListOf<PreflightCheckItem>()
        val boardProfile = state.selectedBoardProfile
        val settings = state.settings
        val config = settings.toFlashConfig()

        // 1. Selected Board Profile & Silicon Capability Resolution
        val profileCap: ChipCapabilities? = boardProfile?.let { chipRegistry.findByName(it.chip) }
        val detectedChip = state.detectedChipInfo
        val targetCap = detectedChip?.capabilities ?: profileCap

        if (boardProfile == null) {
            checks += PreflightCheckItem(
                title = "Board Profile",
                detail = "No board profile selected from catalog.",
                status = PreflightStatus.BLOCK
            )
        } else if (profileCap == null) {
            checks += PreflightCheckItem(
                title = "Board Profile",
                detail = "Unsupported chip family '${boardProfile.chip}' for '${boardProfile.boardName}'.",
                status = PreflightStatus.BLOCK
            )
        } else if (detectedChip != null &&
            ChipRegistry.normalizeName(detectedChip.chipName) != ChipRegistry.normalizeName(boardProfile.chip)
        ) {
            checks += PreflightCheckItem(
                title = "Target Silicon Mismatch",
                detail = "Board profile expects ${boardProfile.chip}, but connected hardware detected ${detectedChip.chipName}.",
                status = PreflightStatus.BLOCK
            )
        } else if (detectedChip != null) {
            val revText = if (detectedChip.isChipRevisionKnown) " rev ${detectedChip.chipRevision}" else ""
            checks += PreflightCheckItem(
                title = "Board & Target Silicon",
                detail = "${boardProfile.boardName} (${boardProfile.chip}) matched ${detectedChip.chipName}$revText (${detectedChip.architecture}).",
                status = if (detectedChip.capabilities.isPreviewTarget) PreflightStatus.WARNING else PreflightStatus.PASS
            )
        } else {
            checks += PreflightCheckItem(
                title = "Board Profile",
                detail = "${boardProfile.boardName} (${boardProfile.chip}, expects ${boardProfile.flashSizeMb} MB). Chip ID will be verified on connect.",
                status = if (profileCap.isPreviewTarget) PreflightStatus.WARNING else PreflightStatus.PASS
            )
        }

        // 2. USB Device & Permission check
        val device = state.selectedDevice
        if (device == null) {
            checks += PreflightCheckItem(
                title = "USB OTG Device",
                detail = "Connect an ESP32 board or USB-UART bridge via USB OTG.",
                status = PreflightStatus.BLOCK
            )
        } else if (!device.hasPermission()) {
            checks += PreflightCheckItem(
                title = "USB Host Permission",
                detail = "Android USB permission for ${device.displayLabel} will be requested before flashing.",
                status = PreflightStatus.WARNING
            )
        } else {
            checks += PreflightCheckItem(
                title = "USB OTG Device",
                detail = "${device.displayLabel} (${device.bridgeType.name})",
                status = PreflightStatus.PASS
            )
        }

        // 3. Flash Capacity comparison (JEDEC physical vs override vs board profile expectation)
        val detectedCapBytes = detectedChip?.takeIf { it.isFlashSizeReliable }?.detectedFlashSizeBytes
        val confirmedCapBytes = settings.explicitFlashSize?.bytes ?: detectedCapBytes ?: -1L
        val ceilingCapBytes = if (confirmedCapBytes > 0L) {
            confirmedCapBytes
        } else {
            boardProfile?.expectedFlashSizeBytes ?: -1L
        }
        val effectiveFlashSizeEnum = settings.explicitFlashSize
            ?: detectedCapBytes?.let { FirmwareMetadata.FlashSize.fromBytes(it) }
            ?: boardProfile?.let { FirmwareMetadata.FlashSize.fromBytes(it.expectedFlashSizeBytes) }

        if (confirmedCapBytes > 0L) {
            val label = FirmwareMetadata.FlashSize.fromBytes(confirmedCapBytes)?.label ?: formatHex(confirmedCapBytes)
            val source = if (settings.explicitFlashSize != null) "explicit setting" else "JEDEC SPI probe"
            val mismatchNote = if (boardProfile != null && confirmedCapBytes < boardProfile.expectedFlashSizeBytes) {
                " (Warning: smaller than profile's ${boardProfile.flashSizeMb} MB expectation)"
            } else {
                ""
            }
            checks += PreflightCheckItem(
                title = "SPI Flash Size",
                detail = "$label ($source)$mismatchNote",
                status = if (mismatchNote.isNotEmpty()) PreflightStatus.WARNING else PreflightStatus.PASS
            )
        } else if (state.eraseAllBeforeFlash) {
            checks += PreflightCheckItem(
                title = "SPI Flash Size",
                detail = "Full-chip erase requires physical JEDEC detection or explicit Flash Size selection.",
                status = PreflightStatus.BLOCK
            )
        } else {
            checks += PreflightCheckItem(
                title = "SPI Flash Size",
                detail = "Detect on connect (${boardProfile?.let { "${it.flashSizeMb} MB expected by profile" } ?: "size unknown"}).",
                status = PreflightStatus.WARNING
            )
        }

        // 4. Path 1 — Optional compiled partition table (isolated from CSV download/parse errors)
        val rawTableOffsetText = state.partitionTableOffsetHex
        val tableOffsetCandidate = parseHexAddress(rawTableOffsetText)
        val defaultTableOffset = targetCap?.defaultPartitionTableOffset?.toLong()
            ?: PartitionTable.DEFAULT_PARTITION_TABLE_OFFSET.toLong()
        val tableOffsetParsed = tableOffsetCandidate ?: defaultTableOffset

        var compiledBinary: PartitionTableCompiler.CompiledPartitionTable? = null
        var compiledError: String? = null
        val loadedCsv = state.partitionCsv
        val parsedTable: PartitionTable? = loadedCsv.parsedTable

        val tableOffsetFormatError = when {
            rawTableOffsetText.isNotBlank() && tableOffsetCandidate == null ->
                "Invalid partition table hex offset '$rawTableOffsetText'."
            (tableOffsetParsed % 0x1000L) != 0L ->
                "Partition table offset ${formatHex(tableOffsetParsed)} must be 4 KiB aligned."
            targetCap != null && targetCap.reservedLowAddressEnd > 0L && tableOffsetParsed < targetCap.reservedLowAddressEnd ->
                "Partition table offset ${formatHex(tableOffsetParsed)} falls inside ${targetCap.chipName} reserved region."
            else -> null
        }

        if (parsedTable != null) {
            val validationCapacity = if (confirmedCapBytes > 0L) confirmedCapBytes else ceilingCapBytes
            if (validationCapacity > 0L) {
                try {
                    parsedTable.validateAgainstFlashCapacity(validationCapacity)
                } catch (e: FlashException) {
                    compiledError = e.message ?: e.description
                }
            }
        }

        if (settings.includeCompiledPartitionTable) {
            if (tableOffsetFormatError != null) {
                compiledError = tableOffsetFormatError
            } else if (parsedTable == null) {
                compiledError = "Load default partition CSV before including a compiled partition table."
            } else {
                try {
                    val reparsed = if (!loadedCsv.csvText.isNullOrBlank()) {
                        PartitionCsvParser.parse(loadedCsv.csvText, tableOffsetParsed)
                    } else {
                        parsedTable
                    }
                    if (ceilingCapBytes > 0L) {
                        reparsed.validateAgainstFlashCapacity(ceilingCapBytes)
                    }
                    compiledBinary = PartitionTableCompiler.compile(reparsed)
                } catch (e: FlashException) {
                    compiledError = e.message ?: e.description
                }
            }
        }

        if (compiledError != null && settings.includeCompiledPartitionTable) {
            checks += PreflightCheckItem(
                title = "Compiled Partition Table",
                detail = compiledError,
                status = PreflightStatus.BLOCK
            )
        }

        // 5. Evaluate every BIN entry row independently (Start / End ceiling / actual file write length / bounds)
        val evaluatedRows = mutableListOf<BinEntryRow>()
        val enabledSegments = mutableListOf<FlashSegment>()
        val plannedUi = mutableListOf<PlannedSegmentUi>()

        if (compiledBinary != null && compiledError == null) {
            val tableSeg = compiledBinary.toFlashSegment("partition-table.bin")
            val tableEndExclusive = runCatching {
                Math.addExact(tableSeg.flashOffset, compiledBinary.sizeBytes.toLong())
            }.getOrNull()
            if (tableEndExclusive == null || tableEndExclusive > 0xFFFFFFFFL) {
                compiledError = "Compiled partition table segment overflows 32-bit flash bounds."
            } else {
                enabledSegments += tableSeg
                plannedUi += PlannedSegmentUi(
                    id = "compiled_partition_table",
                    displayName = "partition-table.bin (${loadedCsv.fileName ?: "csv"})",
                    roleLabel = "Compiled Partition Table",
                    offsetBytes = tableSeg.flashOffset,
                    sizeBytes = compiledBinary.sizeBytes.toLong(),
                    endExclusiveBytes = tableEndExclusive,
                    imageType = FlashSegment.ImageType.PARTITION_TABLE,
                    isAutoCompiledPartitionTable = true,
                    headerSummary = "${compiledBinary.table.entries.size} partitions · MD5 ${compiledBinary.md5Hex.take(10)}"
                )
            }
        }

        val activeRanges = mutableListOf<ValidatedRange>()
        if (compiledBinary != null && compiledError == null) {
            val tableEnd = Math.addExact(tableOffsetParsed, compiledBinary.sizeBytes.toLong())
            activeRanges += ValidatedRange(
                rowId = "compiled_partition_table",
                fileName = "partition-table.bin",
                start = tableOffsetParsed,
                end = tableEnd
            )
        }

        var rowBlockingCount = 0
        for (row in state.binRows) {
            val evaluated = evaluateSingleRow(
                row = row,
                parsedTable = parsedTable,
                ceilingCapBytes = ceilingCapBytes,
                targetCap = targetCap,
                partitionTableOffset = tableOffsetParsed
            )
            evaluatedRows += evaluated

            if (row.enabled) {
                if (evaluated.rowValidationError != null) {
                    rowBlockingCount++
                } else if (evaluated.parsedStartOffset != null && evaluated.parsedEndExclusive != null) {
                    // Use the actual firmware byte length for write range and overlap calculations,
                    // never treating unused headroom between writeEnd and user End ceiling as programmed bytes.
                    val actualWriteEnd = Math.addExact(evaluated.parsedStartOffset, evaluated.file.byteSize)
                    activeRanges += ValidatedRange(
                        rowId = evaluated.id,
                        fileName = evaluated.file.displayName,
                        start = evaluated.parsedStartOffset,
                        end = actualWriteEnd
                    )
                    val imgType = resolveImageType(evaluated.file, evaluated.parsedStartOffset, targetCap, tableOffsetParsed)
                    enabledSegments += buildSegment(evaluated.file, evaluated.parsedStartOffset, imgType)
                    plannedUi += PlannedSegmentUi(
                        id = evaluated.id,
                        displayName = evaluated.file.displayName,
                        roleLabel = evaluated.assignedPartitionName?.let { "Partition: $it" } ?: imageTypeLabel(imgType),
                        offsetBytes = evaluated.parsedStartOffset,
                        sizeBytes = evaluated.file.byteSize,
                        endExclusiveBytes = actualWriteEnd,
                        imageType = imgType,
                        headerSummary = formatHeaderSummary(evaluated.file.metadata)
                    )
                }
            }
        }

        // Check range overlaps across enabled rows & optional compiled partition table
        val overlapError = checkRangeOverlap(activeRanges)

        val enabledRowCount = state.binRows.count { it.enabled }
        val finalRowBlocking = when {
            enabledRowCount == 0 && compiledBinary == null ->
                "Add and enable at least one .bin firmware file with valid Start and End addresses."
            rowBlockingCount > 0 -> {
                val firstErr = evaluatedRows.firstOrNull { it.enabled && it.rowValidationError != null }
                "${firstErr?.file?.displayName ?: "Entry"}: ${firstErr?.rowValidationError}"
            }
            overlapError != null -> overlapError
            else -> null
        }

        var builtLayout: FlashLayout? = null
        var engineValidationError: String? = null
        if (enabledSegments.isNotEmpty() && finalRowBlocking == null) {
            try {
                val candidate = FlashLayout(
                    enabledSegments,
                    boardProfile?.chip ?: targetCap?.chipName,
                    settings.explicitFlashMode,
                    settings.explicitFlashFreq,
                    effectiveFlashSizeEnum,
                    tableOffsetParsed
                )
                candidate.validate(config.maxFirmwareSizeBytes, ceilingCapBytes, targetCap)
                builtLayout = candidate
            } catch (e: FlashException) {
                engineValidationError = e.description
            }
        }

        val layoutBlocking = finalRowBlocking ?: engineValidationError
        if (layoutBlocking != null) {
            checks += PreflightCheckItem(
                title = "Firmware Entries & Address Map",
                detail = layoutBlocking,
                status = PreflightStatus.BLOCK
            )
        } else {
            val totalSizeKb = (builtLayout?.totalByteSize ?: 0L) / 1024L
            checks += PreflightCheckItem(
                title = "Firmware Entries & Address Map",
                detail = "${enabledSegments.size} non-overlapping segment(s) validated ($totalSizeKb KB total).",
                status = PreflightStatus.PASS
            )
        }

        // Erased partition-table (0xFFFFFFFF) recommendation check (T075)
        val hasTableInPlan = (compiledBinary != null && compiledError == null) ||
            enabledSegments.any {
                it.imageType == FlashSegment.ImageType.PARTITION_TABLE ||
                    it.imageType == FlashSegment.ImageType.MERGED
            }
        val recommendIncludePt = detectedChip?.isPartitionTableErased == true &&
            !settings.includeCompiledPartitionTable &&
            !hasTableInPlan &&
            targetCap?.chipName != "ESP8266"
        if (recommendIncludePt) {
            checks += PreflightCheckItem(
                title = "Erased Partition Table Detected",
                detail = "Connected ${detectedChip.chipName} has erased bytes (0xFFFFFFFF) at ${formatHex(tableOffsetParsed)}. Include the compiled partition table or flash a merged binary.",
                status = PreflightStatus.WARNING
            )
        }

        // 6. Bootloader / Merged Header Patch & Secure Boot Check
        evaluateHeaderPatchSafety(
            detectedChip = detectedChip,
            targetCap = targetCap,
            segments = enabledSegments,
            config = config,
            checks = checks
        )

        // 7. Post-Flash Verification Disclosure & Capability Guard
        val isEsp8266RomOnly = targetCap?.chipName == "ESP8266" && !settings.useStub
        val isEsp32RomOnly = targetCap?.chipName == "ESP32" && !settings.useStub
        val requiresUnverifiedConfirm = settings.verificationMode == FlashConfig.VerificationMode.NONE
        when {
            settings.verificationMode == FlashConfig.VerificationMode.MD5 && isEsp8266RomOnly -> {
                checks += PreflightCheckItem(
                    title = "Post-Flash Verification",
                    detail = "ESP8266 ROM bootloader does not support SPI_FLASH_MD5. Enable Stub loader or switch Verification to AUTO / NONE.",
                    status = PreflightStatus.BLOCK
                )
            }
            requiresUnverifiedConfirm -> {
                checks += PreflightCheckItem(
                    title = "Post-Flash Verification",
                    detail = "Verification is disabled (NONE). Result will report NOT VERIFIED.",
                    status = PreflightStatus.WARNING
                )
            }
            isEsp8266RomOnly -> {
                checks += PreflightCheckItem(
                    title = "Post-Flash Verification",
                    detail = "ESP8266 ROM mode selected without stub — hardware MD5 verification is unavailable and result will report VERIFICATION UNSUPPORTED.",
                    status = PreflightStatus.WARNING
                )
            }
            isEsp32RomOnly -> {
                checks += PreflightCheckItem(
                    title = "Post-Flash Verification",
                    detail = "Classic ESP32 ROM mode selected without stub — SPI_FLASH_MD5 is unsupported in ROM; AUTO will use slow readback verification.",
                    status = PreflightStatus.PASS
                )
            }
            else -> {
                checks += PreflightCheckItem(
                    title = "Post-Flash Verification",
                    detail = "Enabled (${settings.verificationMode.name}).",
                    status = PreflightStatus.PASS
                )
            }
        }

        // 8. Cache storage headroom (peak simultaneous patched + compressed buffers: 2 * size + 512 KB)
        val totalTransferBytes = builtLayout?.totalByteSize ?: 0L
        val requiredCacheBytes = TempFileManager.requiredBufferBytes(
            totalTransferBytes = totalTransferBytes,
            headerPatchEnabled = config.headerPatchMode == FlashConfig.HeaderPatchMode.AUTO,
            compressionEnabled = config.useCompression
        )
        when {
            requiredCacheBytes == null -> {
                checks += PreflightCheckItem(
                    title = "Cache Storage Headroom",
                    detail = "Transfer buffer requirement overflows 64-bit size bounds.",
                    status = PreflightStatus.BLOCK
                )
            }
            availableCacheBytes <= 0L -> {
                checks += PreflightCheckItem(
                    title = "Cache Storage Headroom",
                    detail = "Available device cache storage could not be verified (StatFs reported 0).",
                    status = PreflightStatus.WARNING
                )
            }
            availableCacheBytes < requiredCacheBytes -> {
                checks += PreflightCheckItem(
                    title = "Cache Storage Headroom",
                    detail = "Low device cache storage: need ${requiredCacheBytes / 1024L} KB (including patch/compression headroom), available ${availableCacheBytes / 1024L} KB.",
                    status = PreflightStatus.BLOCK
                )
            }
        }

        var flashRequest: FlashRequest? = null
        var requestBuildError: String? = null
        val readyLayout = builtLayout
        val readyDevice = device
        val readyProfile = boardProfile
        val prechecksClear = checks.none { it.status == PreflightStatus.BLOCK } &&
            readyLayout != null && readyDevice != null && readyProfile != null
        if (prechecksClear) {
            try {
                flashRequest = FlashRequest.Builder()
                    .setDevice(readyDevice)
                    .setLayout(readyLayout)
                    .setEraseAllBeforeFlash(state.eraseAllBeforeFlash)
                    .setFlashSizeOverride(settings.explicitFlashSize)
                    .setExpectedChipName(readyProfile.chip)
                    .setExpectedFlashSizeBytes(readyProfile.expectedFlashSizeBytes)
                    .build()
            } catch (e: FlashException) {
                flashRequest = null
                requestBuildError = e.description
            }
        }
        if (requestBuildError != null) {
            checks += PreflightCheckItem(
                title = "Flash Request Validation",
                detail = requestBuildError,
                status = PreflightStatus.BLOCK
            )
        }

        val blocking = checks.filter { it.status == PreflightStatus.BLOCK }.map { "${it.title}: ${it.detail}" }
        val warnings = checks.filter { it.status == PreflightStatus.WARNING }.map { "${it.title}: ${it.detail}" }
        val canFlash = blocking.isEmpty() && flashRequest != null

        return EvaluationResult(
            evaluatedRows = evaluatedRows,
            compiledBinarySize = compiledBinary?.sizeBytes,
            compiledMd5Hex = compiledBinary?.md5Hex,
            compiledPartitionError = compiledError,
            layout = builtLayout,
            plannedSegments = plannedUi.sortedBy { it.offsetBytes },
            preflightReport = PreflightReport(
                checks = checks,
                canFlash = canFlash,
                requiresUnverifiedConfirmation = requiresUnverifiedConfirm,
                blockingReasons = blocking,
                warnings = warnings,
                recommendIncludePartitionTable = recommendIncludePt
            ),
            flashRequest = flashRequest
        )
    }

    private fun evaluateSingleRow(
        row: BinEntryRow,
        parsedTable: PartitionTable?,
        ceilingCapBytes: Long,
        targetCap: ChipCapabilities?,
        partitionTableOffset: Long
    ): BinEntryRow {
        if (row.file.inspectionError != null) {
            return row.copy(
                parsedStartOffset = null,
                parsedEndExclusive = null,
                expectedEndHex = null,
                rowValidationError = row.file.inspectionError
            )
        }
        if (row.file.byteSize <= 0L) {
            return row.copy(
                parsedStartOffset = null,
                parsedEndExclusive = null,
                expectedEndHex = null,
                rowValidationError = "Empty (0-byte) .bin file."
            )
        }

        val parsedStart = parseHexAddress(row.startOffsetHex)
        val parsedEnd = parseHexAddress(row.endOffsetExclusiveHex)

        if (row.startOffsetHex.isBlank()) {
            return row.copy(
                parsedStartOffset = null,
                parsedEndExclusive = parsedEnd,
                expectedEndHex = null,
                rowValidationError = "Enter a Start address (e.g. 0x10000) or select a CSV partition."
            )
        }
        if (parsedStart == null) {
            return row.copy(
                parsedStartOffset = null,
                parsedEndExclusive = parsedEnd,
                expectedEndHex = null,
                rowValidationError = "Invalid Start hex address '${row.startOffsetHex}'."
            )
        }
        val writeEnd = runCatching { Math.addExact(parsedStart, row.file.byteSize) }.getOrNull()
        if (writeEnd == null || writeEnd > 0xFFFFFFFFL) {
            return row.copy(
                parsedStartOffset = parsedStart,
                parsedEndExclusive = parsedEnd,
                expectedEndHex = null,
                rowValidationError = "Range exceeds 32-bit flash address limit."
            )
        }
        val expectedEndFormatted = formatHex(writeEnd)

        if ((parsedStart % 4L) != 0L) {
            return row.copy(
                parsedStartOffset = parsedStart,
                parsedEndExclusive = parsedEnd,
                expectedEndHex = expectedEndFormatted,
                rowValidationError = "Start address ${formatHex(parsedStart)} must be 4-byte aligned."
            )
        }

        if (targetCap != null && targetCap.reservedLowAddressEnd > 0L && parsedStart < targetCap.reservedLowAddressEnd) {
            return row.copy(
                parsedStartOffset = parsedStart,
                parsedEndExclusive = parsedEnd,
                expectedEndHex = expectedEndFormatted,
                rowValidationError = "${targetCap.chipName} reserves 0x0..${formatHex(targetCap.reservedLowAddressEnd - 1L)}; start at ${formatHex(targetCap.reservedLowAddressEnd)} or higher."
            )
        }

        if (row.endOffsetExclusiveHex.isBlank()) {
            return row.copy(
                parsedStartOffset = parsedStart,
                parsedEndExclusive = null,
                expectedEndHex = expectedEndFormatted,
                rowValidationError = "Enter End ceiling address (minimum $expectedEndFormatted)."
            )
        }
        if (parsedEnd == null) {
            return row.copy(
                parsedStartOffset = parsedStart,
                parsedEndExclusive = null,
                expectedEndHex = expectedEndFormatted,
                rowValidationError = "Invalid End hex address '${row.endOffsetExclusiveHex}'."
            )
        }
        if (parsedEnd <= parsedStart) {
            return row.copy(
                parsedStartOffset = parsedStart,
                parsedEndExclusive = parsedEnd,
                expectedEndHex = expectedEndFormatted,
                rowValidationError = "End ceiling (${formatHex(parsedEnd)}) must be strictly greater than Start (${formatHex(parsedStart)})."
            )
        }

        val ceilingSpan = runCatching { Math.subtractExact(parsedEnd, parsedStart) }.getOrNull()
        if (ceilingSpan == null || row.file.byteSize > ceilingSpan) {
            return row.copy(
                parsedStartOffset = parsedStart,
                parsedEndExclusive = parsedEnd,
                expectedEndHex = expectedEndFormatted,
                rowValidationError = "File (${row.file.byteSize} B) exceeds selected ceiling [${formatHex(parsedStart)}..${formatHex(parsedEnd)}) ($ceilingSpan B)."
            )
        }

        if (ceilingCapBytes > 0L && parsedEnd > ceilingCapBytes) {
            return row.copy(
                parsedStartOffset = parsedStart,
                parsedEndExclusive = parsedEnd,
                expectedEndHex = expectedEndFormatted,
                rowValidationError = "End ceiling ${formatHex(parsedEnd)} exceeds flash capacity (${formatHex(ceilingCapBytes)})."
            )
        }

        if (row.assignedPartitionName != null && parsedTable != null) {
            val part: PartitionEntry? = parsedTable.entries.firstOrNull {
                it.name.equals(row.assignedPartitionName, ignoreCase = true)
            }
            if (part == null) {
                return row.copy(
                    parsedStartOffset = parsedStart,
                    parsedEndExclusive = parsedEnd,
                    expectedEndHex = expectedEndFormatted,
                    rowValidationError = "Assigned partition '${row.assignedPartitionName}' not found in loaded CSV."
                )
            }
            if (row.file.byteSize > part.size) {
                return row.copy(
                    parsedStartOffset = parsedStart,
                    parsedEndExclusive = parsedEnd,
                    expectedEndHex = expectedEndFormatted,
                    rowValidationError = "File (${row.file.byteSize} B) exceeds partition '${part.name}' size (${part.size} B)."
                )
            }
            if (parsedStart < part.offset || writeEnd > part.endOffsetExclusive || parsedEnd > part.endOffsetExclusive) {
                return row.copy(
                    parsedStartOffset = parsedStart,
                    parsedEndExclusive = parsedEnd,
                    expectedEndHex = expectedEndFormatted,
                    rowValidationError = "Range [${formatHex(parsedStart)}..${formatHex(parsedEnd)}) falls outside '${part.name}' [${formatHex(part.offset)}..${formatHex(part.endOffsetExclusive)})."
                )
            }
        }

        // Path 3: Distinguish merged images (0xE9 bootloader + 0x50AA partition table),
        // standalone bootloaders, and standalone app images strictly by parsed signatures/layout.
        val hasMergedPartitionMagic = hasPartitionMagicAtOffset(row.file, partitionTableOffset)
        val imgType = resolveImageType(row.file, parsedStart, targetCap, partitionTableOffset, hasMergedPartitionMagic)

        if (imgType == FlashSegment.ImageType.APPLICATION || imgType == FlashSegment.ImageType.BOOTLOADER) {
            val chipId = row.file.metadata?.chipId ?: -1
            if (targetCap != null && chipId >= 0 && targetCap.imageChipId >= 0 && chipId != targetCap.imageChipId) {
                val imgChip = chipRegistry.findByImageChipId(chipId)?.chipName ?: "chip_id=$chipId"
                return row.copy(
                    parsedStartOffset = parsedStart,
                    parsedEndExclusive = parsedEnd,
                    expectedEndHex = expectedEndFormatted,
                    rowValidationError = "Binary targets $imgChip, incompatible with ${targetCap.chipName}."
                )
            }
        }

        if (parsedStart == 0x0L && targetCap?.chipName != "ESP8266") {
            val ptCheckMinSize = runCatching { Math.addExact(partitionTableOffset, 32L) }.getOrDefault(Long.MAX_VALUE)
            if (imgType == FlashSegment.ImageType.MERGED) {
                val blOffset = targetCap?.bootloaderFlashOffset?.toLong() ?: 0L
                val metaAtBootloader = if (blOffset == 0L) {
                    row.file.metadata
                } else if (row.file.byteSize >= blOffset + FlashImageParser.ESP_IMAGE_HEADER_BYTES) {
                    try {
                        FlashImageParser.parseHeaderAt(uriToSource(row.file), blOffset)
                    } catch (e: Exception) {
                        return row.copy(
                            parsedStartOffset = parsedStart,
                            parsedEndExclusive = parsedEnd,
                            expectedEndHex = expectedEndFormatted,
                            rowValidationError = "Unable to inspect merged bootloader header: ${e.message ?: "I/O error"}."
                        )
                    }
                } else {
                    null
                }
                if (metaAtBootloader == null || !metaAtBootloader.isValidEspImageHeader) {
                    return row.copy(
                        parsedStartOffset = parsedStart,
                        parsedEndExclusive = parsedEnd,
                        expectedEndHex = expectedEndFormatted,
                        rowValidationError = "Merged image at 0x0 lacks a valid ESP 0xE9 bootloader header at ${formatHex(blOffset)}."
                    )
                }
                if (targetCap != null && metaAtBootloader.chipId >= 0 && targetCap.imageChipId >= 0 &&
                    metaAtBootloader.chipId != targetCap.imageChipId
                ) {
                    val imgChip = chipRegistry.findByImageChipId(metaAtBootloader.chipId)?.chipName
                        ?: "chip_id=${metaAtBootloader.chipId}"
                    return row.copy(
                        parsedStartOffset = parsedStart,
                        parsedEndExclusive = parsedEnd,
                        expectedEndHex = expectedEndFormatted,
                        rowValidationError = "Merged binary targets $imgChip, incompatible with ${targetCap.chipName}."
                    )
                }
            } else if (row.file.byteSize >= ptCheckMinSize && !hasMergedPartitionMagic) {
                val isNonZeroBootloaderChip = targetCap != null && targetCap.bootloaderFlashOffset != 0
                val isUnmergedEspAppAtZero = row.file.metadata?.isValidEspImageHeader == true
                if (isNonZeroBootloaderChip || isUnmergedEspAppAtZero) {
                    return row.copy(
                        parsedStartOffset = parsedStart,
                        parsedEndExclusive = parsedEnd,
                        expectedEndHex = expectedEndFormatted,
                        rowValidationError = "Binary at 0x0 lacks partition magic (0x50AA) at ${formatHex(partitionTableOffset)}; flash standalone app images at their app partition offset (e.g. 0x10000) or use a merged image."
                    )
                }
            }
        }

        return row.copy(
            parsedStartOffset = parsedStart,
            parsedEndExclusive = parsedEnd,
            expectedEndHex = expectedEndFormatted,
            rowValidationError = null
        )
    }

    private fun hasPartitionMagicAtOffset(file: InspectedFile, partitionTableOffset: Long): Boolean {
        if (file.byteSize < partitionTableOffset + 2L) return false
        if (partitionTableOffset == 0x8000L) return file.hasMergedPartitionMagicAt8000
        return runCatching {
            FlashImageParser.hasPartitionTableMagicAt(uriToSource(file), partitionTableOffset)
        }.getOrDefault(false)
    }

    private fun evaluateHeaderPatchSafety(
        detectedChip: ChipInfo?,
        targetCap: ChipCapabilities?,
        segments: List<FlashSegment>,
        config: FlashConfig,
        checks: MutableList<PreflightCheckItem>
    ) {
        val patchTarget = segments.firstOrNull {
            it.imageType == FlashSegment.ImageType.BOOTLOADER || it.imageType == FlashSegment.ImageType.MERGED
        } ?: return

        if (config.headerPatchMode == FlashConfig.HeaderPatchMode.DISABLED) {
            checks += PreflightCheckItem(
                title = "Bootloader Header Patch",
                detail = "Disabled — bootloader headers will be written unmodified.",
                status = PreflightStatus.PASS
            )
            return
        }

        // Stream offset is 0x0 for standalone bootloaders and target bootloaderFlashOffset (0x0/0x1000/0x2000) for merged images.
        val streamOffset = if (patchTarget.imageType == FlashSegment.ImageType.BOOTLOADER) {
            0x0L
        } else {
            targetCap?.bootloaderFlashOffset?.toLong() ?: 0x1000L
        }

        val region = try {
            FlashImageParser.inspectBootloaderRegion(patchTarget.source, streamOffset)
        } catch (e: Exception) {
            checks += PreflightCheckItem(
                title = "Bootloader Header Inspection",
                detail = "Could not inspect bootloader region: ${e.message ?: "read error"}.",
                status = PreflightStatus.WARNING
            )
            return
        }

        val targetSecurityRestricted = detectedChip != null &&
            (detectedChip.isSecureBootEnabled || detectedChip.isFlashEncryptionEnabled)
        val imageSigned = region?.isSecureBootSignaturePresent == true
        val meta = region?.metadata
        val requestedHeaderDiffers = meta != null && (
            (config.explicitFlashMode != null && config.explicitFlashMode != meta.flashMode) ||
                (config.explicitFlashFreq != null && config.explicitFlashFreq != meta.flashFreq) ||
                (config.explicitFlashSize != null && config.explicitFlashSize != meta.flashSize)
            )
        val unsafePatchRequested = (targetSecurityRestricted || imageSigned) && requestedHeaderDiffers

        when {
            unsafePatchRequested -> {
                checks += PreflightCheckItem(
                    title = "Signed / Encrypted Image Protection",
                    detail = "Header patching would invalidate Secure Boot / Flash Encryption. Set Header Patch Mode to DISABLED and Flash Mode/Speed/Size to Keep existing, or supply a properly signed image.",
                    status = PreflightStatus.BLOCK
                )
            }
            targetSecurityRestricted -> {
                checks += PreflightCheckItem(
                    title = "Security eFuse Safety",
                    detail = "Secure Boot or Flash Encryption active — bootloader header will be left untouched.",
                    status = PreflightStatus.WARNING
                )
            }
            imageSigned -> {
                checks += PreflightCheckItem(
                    title = "Secure Boot V2 Signature",
                    detail = "Signature sector (0xE7 0x02) detected — header mutation will be skipped/refused.",
                    status = PreflightStatus.WARNING
                )
            }
            region != null -> {
                checks += PreflightCheckItem(
                    title = "Bootloader Header",
                    detail = "Inspected stream offset ${formatHex(streamOffset)} -> flash ${formatHex(Math.addExact(patchTarget.flashOffset, streamOffset))} (${if (region.metadata.isHashAppended) "SHA-256 appended" else "XOR checksum"}).",
                    status = PreflightStatus.PASS
                )
            }
        }
    }

    private fun resolveImageType(
        file: InspectedFile,
        offset: Long,
        targetCap: ChipCapabilities?,
        partitionTableOffset: Long,
        hasMergedMagic: Boolean = hasPartitionMagicAtOffset(file, partitionTableOffset)
    ): FlashSegment.ImageType {
        if (offset == 0x0L && hasMergedMagic) {
            return FlashSegment.ImageType.MERGED
        }
        val blOffset = targetCap?.bootloaderFlashOffset?.toLong()
        if (blOffset != null && offset == blOffset && file.metadata?.isValidEspImageHeader == true) {
            val isUnmergedAppAtZero = offset == 0x0L &&
                targetCap.chipName != "ESP8266" &&
                file.byteSize >= partitionTableOffset + 32L
            if (!isUnmergedAppAtZero) {
                return FlashSegment.ImageType.BOOTLOADER
            }
        }
        if (offset == partitionTableOffset && file.hasPartitionTableMagicAt0) {
            return FlashSegment.ImageType.PARTITION_TABLE
        }
        if (file.metadata?.isValidEspImageHeader == true) {
            return FlashSegment.ImageType.APPLICATION
        }
        return FlashSegment.ImageType.RAW
    }

    private fun imageTypeLabel(type: FlashSegment.ImageType): String = when (type) {
        FlashSegment.ImageType.MERGED -> "Merged Image"
        FlashSegment.ImageType.BOOTLOADER -> "Bootloader"
        FlashSegment.ImageType.PARTITION_TABLE -> "Partition Table"
        FlashSegment.ImageType.BOOT_APP0 -> "OTA Data (boot_app0)"
        FlashSegment.ImageType.APPLICATION -> "Application BIN"
        FlashSegment.ImageType.DATA -> "Data / Filesystem BIN"
        FlashSegment.ImageType.RAW -> "Raw Binary"
    }

    private fun buildSegment(
        file: InspectedFile,
        offset: Long,
        type: FlashSegment.ImageType
    ): FlashSegment {
        val seg = FlashSegment(uriToSource(file), offset, type)
        if (file.byteSize > 0L) {
            seg.setMeasuredSize(file.byteSize)
        }
        return seg
    }

    private fun uriToSource(file: InspectedFile): FirmwareSource {
        val uri = file.uriString.toUri()
        if ("file".equals(uri.scheme, ignoreCase = true) && !uri.path.isNullOrBlank()) {
            val candidateFile = File(uri.path!!).canonicalFile
            if (TempFileManager.isInsideDirectory(candidateFile, context.cacheDir) ||
                TempFileManager.isInsideDirectory(candidateFile, context.filesDir)
            ) {
                return FirmwareSource.fromFile(candidateFile)
            }
        }
        return FirmwareSource.fromUri(context.contentResolver, uri, file.displayName)
    }

    private fun formatHeaderSummary(meta: FirmwareMetadata?): String? {
        if (meta == null || !meta.isValidEspImageHeader) return "Raw / non-ESP header"
        val mode = meta.flashMode?.name ?: "?"
        val freq = meta.flashFreq?.label ?: "?"
        val size = meta.flashSize?.label ?: "?"
        return "0xE9 · chipId=${meta.chipId} · $mode/$freq/$size"
    }

    companion object {
        fun parseHexAddress(raw: String): Long? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("-") || trimmed.startsWith("+")) return null
            val hexDigits = if (trimmed.startsWith("0x", ignoreCase = true)) {
                trimmed.substring(2)
            } else {
                trimmed
            }
            if (hexDigits.isEmpty() || hexDigits.length > 16) return null
            if (!hexDigits.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
            return try {
                val parsed = hexDigits.toLong(16)
                if (parsed in 0L..0xFFFFFFFFL) parsed else null
            } catch (_: NumberFormatException) {
                null
            }
        }

        fun formatHex(value: Long): String = "0x${value.toString(16).uppercase(Locale.US)}"

        fun normalizeHexInput(raw: String): String {
            val parsed = parseHexAddress(raw) ?: return raw.trim()
            return formatHex(parsed)
        }

        private data class ValidatedRange(
            val rowId: String,
            val fileName: String,
            val start: Long,
            val end: Long
        )

        private fun checkRangeOverlap(ranges: List<ValidatedRange>): String? {
            if (ranges.size < 2) return null
            val sorted = ranges.sortedBy { it.start }
            for (i in 0 until sorted.size - 1) {
                val cur = sorted[i]
                val next = sorted[i + 1]
                if (cur.end > next.start) {
                    return "Address range overlap: '${cur.fileName}' [${formatHex(cur.start)}..${formatHex(cur.end)}) overlaps '${next.fileName}' at ${formatHex(next.start)}."
                }
            }
            return null
        }
    }
}
