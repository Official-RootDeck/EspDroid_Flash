package com.rootdeck.espdroid.espdroidflash.domain

import com.esp.flash.FlashConfig
import com.esp.flash.FlashException
import com.esp.flash.FlashProgress
import com.esp.flash.FlashResult
import com.esp.flash.FlashState
import com.esp.flash.chips.ChipInfo
import com.esp.flash.flash.FlashLayout
import com.esp.flash.flash.FlashSegment
import com.esp.flash.image.FirmwareMetadata
import com.esp.flash.partition.PartitionTable
import com.esp.flash.usb.UsbDeviceInfo
import com.esp.flash.util.FlashLogger
import com.rootdeck.espdroid.espdroidflash.BuildConfig
import com.rootdeck.espdroid.espdroidflash.ui.theme.ThemeModePreference

enum class WorkflowStage {
    LAUNCH_LOADING,
    OTG_UNAVAILABLE,
    PRIVACY_CONSENT,
    CHIP_SELECTION,
    BIN_SELECTION,
    FLASH_CONFIGURATION,
    FLASHING,
    RESULT
}

enum class OtgProbeStatus {
    CHECKING,
    AVAILABLE,
    UNAVAILABLE
}

enum class ConsentGateStatus {
    UNCHECKED,
    AWAITING_ACTION,
    REJECTED_OR_DECLINED,
    ACCEPTED,
    POLICY_URL_UNCONFIGURED
}

data class ConsentUiState(
    val status: ConsentGateStatus = ConsentGateStatus.UNCHECKED,
    val isPolicyUrlConfigured: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null
)

enum class CatalogSourceKind(val label: String) {
    REMOTE("Synced from GitHub raw JSON"),
    CACHED_FRESH("Saved catalog (fresh 30-day cache)"),
    CACHE_NOT_MODIFIED("Verified cached catalog (HTTP 304 Not Modified)"),
    CACHE_FALLBACK("Offline fallback · cached catalog"),
    BUNDLED_FALLBACK("Offline fallback · bundled catalog")
}

data class BoardProfile(
    val id: String,
    val boardName: String,
    val chip: String,
    val flashSizeMb: Int,
    val fileLink: String,
    val expectedFlashSizeBytes: Long = flashSizeMb.toLong() * 1024L * 1024L,
    val hasSizeVariants: Boolean = false
)

data class CatalogUiState(
    val isLoading: Boolean = true,
    val statusSubtitle: String = "Checking board list…",
    val errorMessage: String? = null,
    val sourceKind: CatalogSourceKind? = null,
    val sourceUrl: String = BuildConfig.BOARD_CATALOG_URL,
    val lastFetchedEpochMs: Long? = null,
    val profiles: List<BoardProfile> = emptyList()
)

data class PartitionCsvUiState(
    val forBoardId: String? = null,
    val isLoading: Boolean = false,
    val fileName: String? = null,
    val sourceUrl: String? = null,
    val csvText: String? = null,
    val parsedTable: PartitionTable? = null,
    val compiledBinarySize: Int? = null,
    val compiledMd5Hex: String? = null,
    val isCached: Boolean = false,
    val isBundledFallback: Boolean = false,
    val loadedAtEpochMs: Long? = null,
    val errorMessage: String? = null,
    val compiledPartitionError: String? = null
)

data class InspectedFile(
    val uriString: String,
    val displayName: String,
    val byteSize: Long,
    val sha256ShortHex: String?,
    val metadata: FirmwareMetadata?,
    val hasPartitionTableMagicAt0: Boolean,
    val hasMergedPartitionMagicAt8000: Boolean,
    val suggestedChipName: String?,
    val inspectionError: String? = null
)

data class BinEntryRow(
    val id: String,
    val enabled: Boolean = true,
    val file: InspectedFile,
    val startOffsetHex: String = "",
    val endOffsetExclusiveHex: String = "",
    val userEditedEnd: Boolean = false,
    val assignedPartitionName: String? = null,
    val parsedStartOffset: Long? = null,
    val parsedEndExclusive: Long? = null,
    val expectedEndHex: String? = null,
    val rowValidationError: String? = null
)

data class PlannedSegmentUi(
    val id: String,
    val displayName: String,
    val roleLabel: String,
    val offsetBytes: Long,
    val sizeBytes: Long,
    val endExclusiveBytes: Long,
    val imageType: FlashSegment.ImageType,
    val isAutoCompiledPartitionTable: Boolean = false,
    val headerSummary: String? = null
)

enum class PreflightStatus {
    PASS,
    WARNING,
    BLOCK
}

data class PreflightCheckItem(
    val title: String,
    val detail: String,
    val status: PreflightStatus
)

data class PreflightReport(
    val checks: List<PreflightCheckItem>,
    val canFlash: Boolean,
    val requiresUnverifiedConfirmation: Boolean,
    val blockingReasons: List<String>,
    val warnings: List<String>,
    val recommendIncludePartitionTable: Boolean = false
)

data class AppSettings(
    val themeMode: ThemeModePreference = ThemeModePreference.DARK,
    val initialBaudRate: Int = 115200,
    val targetBaudRate: Int = 460800,
    val autoBaudSwitch: Boolean = true,
    val verificationMode: FlashConfig.VerificationMode = FlashConfig.VerificationMode.AUTO,
    val resetProfile: FlashConfig.ResetProfile = FlashConfig.ResetProfile.AUTO,
    val useStub: Boolean = true,
    val allowRomFallback: Boolean = true,
    val useCompression: Boolean = true,
    val headerPatchMode: FlashConfig.HeaderPatchMode = FlashConfig.HeaderPatchMode.AUTO,
    val rebootAfterFlash: Boolean = true,
    val verboseProtocolLogging: Boolean = false,
    val explicitFlashMode: FirmwareMetadata.FlashMode? = null,
    val explicitFlashFreq: FirmwareMetadata.FlashFreq? = null,
    val explicitFlashSize: FirmwareMetadata.FlashSize? = null,
    val includeCompiledPartitionTable: Boolean = false,
    val termsAccepted: Boolean = false,
    val termsAcceptedAtEpochMs: Long? = null
) {
    fun toFlashConfig(): FlashConfig = FlashConfig.Builder()
        .setInitialBaudRate(initialBaudRate)
        .setTargetBaudRate(targetBaudRate)
        .setAutoBaudSwitch(autoBaudSwitch)
        .setVerificationMode(verificationMode)
        .setResetProfile(resetProfile)
        .setUseStub(useStub)
        .setAllowRomFallback(allowRomFallback)
        .setUseCompression(useCompression)
        .setHeaderPatchMode(headerPatchMode)
        .setExplicitFlashMode(explicitFlashMode)
        .setExplicitFlashFreq(explicitFlashFreq)
        .setExplicitFlashSize(explicitFlashSize)
        .setRebootAfterFlash(rebootAfterFlash)
        .setVerboseProtocolLogging(verboseProtocolLogging)
        .build()

    companion object {
        val SUPPORTED_TARGET_BAUD_RATES = listOf(115200, 230400, 460800, 921600)
        val SETTINGS_VISIBLE_FLASH_SIZES = listOf(
            FirmwareMetadata.FlashSize.SIZE_1MB,
            FirmwareMetadata.FlashSize.SIZE_2MB,
            FirmwareMetadata.FlashSize.SIZE_4MB,
            FirmwareMetadata.FlashSize.SIZE_8MB,
            FirmwareMetadata.FlashSize.SIZE_16MB,
            FirmwareMetadata.FlashSize.SIZE_32MB
        )
    }
}

enum class ActiveOperationKind {
    NONE,
    IDENTIFYING,
    FLASHING,
    VERIFYING,
    ERASING_ALL,
    ERASING_REGION
}

enum class LogFilter {
    ALL,
    INFO,
    WARN,
    ERROR,
    PROTOCOL
}

data class ActiveSessionUi(
    val operation: ActiveOperationKind = ActiveOperationKind.NONE,
    val flashState: FlashState = FlashState.IDLE,
    val progress: FlashProgress? = null,
    val isRunning: Boolean = false,
    val result: FlashResult? = null,
    val error: FlashException? = null,
    val eraseMessage: String? = null
)

data class FlashCoordinatorUiState(
    val stage: WorkflowStage = WorkflowStage.LAUNCH_LOADING,
    val otgProbeStatus: OtgProbeStatus = OtgProbeStatus.CHECKING,
    val launchStatusMessage: String = "Checking USB OTG access…",
    val deviceInfoWritten: Boolean = false,
    val deviceInfoWriteError: String? = null,
    val consent: ConsentUiState = ConsentUiState(),
    val catalog: CatalogUiState = CatalogUiState(),
    val boardSearchQuery: String = "",
    val selectedBoardProfile: BoardProfile? = null,
    val usbHostSupported: Boolean = true,
    val connectedDevices: List<UsbDeviceInfo> = emptyList(),
    val selectedDevice: UsbDeviceInfo? = null,
    val detectedChipInfo: ChipInfo? = null,
    val binRows: List<BinEntryRow> = emptyList(),
    val partitionCsv: PartitionCsvUiState = PartitionCsvUiState(),
    val partitionTableOffsetHex: String = "0x8000",
    val eraseAllBeforeFlash: Boolean = false,
    val plannedLayout: FlashLayout? = null,
    val plannedSegments: List<PlannedSegmentUi> = emptyList(),
    val preflightReport: PreflightReport = PreflightReport(
        checks = emptyList(),
        canFlash = false,
        requiresUnverifiedConfirmation = false,
        blockingReasons = listOf("Select a board profile and add a .bin firmware file."),
        warnings = emptyList()
    ),
    val session: ActiveSessionUi = ActiveSessionUi(),
    val logs: List<FlashLogger.LogEntry> = emptyList(),
    val logFilter: LogFilter = LogFilter.ALL,
    val logSearchQuery: String = "",
    val settings: AppSettings = AppSettings(),
    val cacheBytesUsed: Long = 0L,
    val availableCacheBytes: Long = 0L,
    val bannerMessage: String? = null
)
