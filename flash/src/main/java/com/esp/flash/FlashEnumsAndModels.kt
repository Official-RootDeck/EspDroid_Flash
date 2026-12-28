package com.esp.flash

import com.esp.flash.chips.ChipInfo
import com.esp.flash.flash.FlashLayout
import com.esp.flash.image.FirmwareMetadata
import com.esp.flash.usb.UsbDeviceInfo

enum class FlashErrorCode {
    INVALID_ARGUMENT,
    USB_PERMISSION_DENIED,
    USB_CONNECTION_FAILED,
    USB_DISCONNECTED,
    BOOTLOADER_SYNC_FAILED,
    CHIP_DETECTION_FAILED,
    UNSUPPORTED_CHIP,
    CHIP_MISMATCH,
    STUB_UPLOAD_FAILED,
    FLASH_ID_FAILED,
    FLASH_WRITE_FAILED,
    FLASH_VERIFY_FAILED,
    TRANSFER_TIMEOUT,
    PACKET_CORRUPTION,
    UNSUPPORTED_CAPABILITY,
    SECURE_DOWNLOAD_RESTRICTED,
    PARTITION_PARSE_ERROR,
    IMAGE_PARSE_ERROR,
    CANCELLED,
    INTERNAL_ERROR
}

data class RecoveryStep(
    val defaultInstruction: String
)

data class RecoveryAdvice(
    val summary: String,
    val steps: List<RecoveryStep>
)

class FlashException(
    val errorCode: FlashErrorCode,
    val description: String,
    cause: Throwable? = null,
    val technicalDetails: String? = cause?.message,
    val recommendedAction: String? = null,
    val recoveryAdvice: RecoveryAdvice? = null
) : Exception(description, cause)

enum class FlashState {
    IDLE,
    USB_PERMISSION,
    SYNCING,
    CHIP_DETECTION,
    STUB_LOADING,
    FLASH_PREPARATION,
    FLASHING,
    VERIFYING,
    COMPLETED,
    CANCELLING,
    CANCELLED,
    DISCONNECTED,
    RECOVERY_REQUIRED,
    FAILED
}

data class FlashConfig(
    val initialBaudRate: Int = 115200,
    val targetBaudRate: Int = 460800,
    val autoBaudSwitch: Boolean = true,
    val verificationMode: VerificationMode = VerificationMode.AUTO,
    val resetProfile: ResetProfile = ResetProfile.AUTO,
    val useStub: Boolean = true,
    val allowRomFallback: Boolean = true,
    val useCompression: Boolean = true,
    val headerPatchMode: HeaderPatchMode = HeaderPatchMode.AUTO,
    val explicitFlashMode: FirmwareMetadata.FlashMode? = null,
    val explicitFlashFreq: FirmwareMetadata.FlashFreq? = null,
    val explicitFlashSize: FirmwareMetadata.FlashSize? = null,
    val rebootAfterFlash: Boolean = true,
    val verboseProtocolLogging: Boolean = false,
    val maxFirmwareSizeBytes: Long = DEFAULT_MAX_FIRMWARE_SIZE_BYTES
) {
    enum class VerificationMode {
        AUTO,
        MD5,
        NONE
    }

    enum class ResetProfile {
        AUTO,
        CLASSIC_DTR_RTS,
        USB_SERIAL_JTAG,
        NO_RESET
    }

    enum class HeaderPatchMode {
        AUTO,
        DISABLED
    }

    class Builder {
        private var config = FlashConfig()

        fun setInitialBaudRate(baud: Int) = apply { config = config.copy(initialBaudRate = baud) }
        fun setTargetBaudRate(baud: Int) = apply { config = config.copy(targetBaudRate = baud) }
        fun setAutoBaudSwitch(enabled: Boolean) = apply { config = config.copy(autoBaudSwitch = enabled) }
        fun setVerificationMode(mode: VerificationMode) = apply { config = config.copy(verificationMode = mode) }
        fun setResetProfile(profile: ResetProfile) = apply { config = config.copy(resetProfile = profile) }
        fun setUseStub(enabled: Boolean) = apply { config = config.copy(useStub = enabled) }
        fun setAllowRomFallback(enabled: Boolean) = apply { config = config.copy(allowRomFallback = enabled) }
        fun setUseCompression(enabled: Boolean) = apply { config = config.copy(useCompression = enabled) }
        fun setHeaderPatchMode(mode: HeaderPatchMode) = apply { config = config.copy(headerPatchMode = mode) }
        fun setExplicitFlashMode(mode: FirmwareMetadata.FlashMode?) = apply { config = config.copy(explicitFlashMode = mode) }
        fun setExplicitFlashFreq(freq: FirmwareMetadata.FlashFreq?) = apply { config = config.copy(explicitFlashFreq = freq) }
        fun setExplicitFlashSize(size: FirmwareMetadata.FlashSize?) = apply { config = config.copy(explicitFlashSize = size) }
        fun setRebootAfterFlash(enabled: Boolean) = apply { config = config.copy(rebootAfterFlash = enabled) }
        fun setVerboseProtocolLogging(enabled: Boolean) = apply { config = config.copy(verboseProtocolLogging = enabled) }
        fun setMaxFirmwareSizeBytes(bytes: Long) = apply { config = config.copy(maxFirmwareSizeBytes = bytes) }

        fun build(): FlashConfig = config
    }

    companion object {
        const val DEFAULT_MAX_FIRMWARE_SIZE_BYTES = 20L * 1024L * 1024L
        fun defaults(): FlashConfig = FlashConfig()
    }
}

data class FlashProgress(
    val state: FlashState,
    val currentSegmentIndex: Int,
    val totalSegments: Int,
    val segmentName: String,
    val segmentOffset: Long,
    val segmentPercent: Int,
    val overallPercent: Int,
    val totalBytesProcessed: Long,
    val totalBytes: Long,
    val currentBaudRate: Int,
    val bytesPerSecond: Long = 0L,
    val message: String = ""
)

enum class VerificationOutcome {
    VERIFIED,
    NOT_VERIFIED,
    VERIFICATION_UNSUPPORTED,
    FAILED
}

data class FlashResult(
    val status: Status,
    val chipInfo: ChipInfo?,
    val executionMode: String,
    val verificationMethodUsed: String,
    val effectiveBaudRate: Int,
    val durationMs: Long,
    val segmentSummaries: List<SegmentSummary>,
    val headerPatchNotes: List<String> = emptyList(),
    val verificationOutcome: VerificationOutcome = when (status) {
        Status.FLASH_SUCCESS, Status.VERIFICATION_COMPLETE -> VerificationOutcome.VERIFIED
        Status.FLASH_SUCCESS_WITHOUT_VERIFICATION -> VerificationOutcome.NOT_VERIFIED
        Status.CANCELLED, Status.FLASH_FAILED -> VerificationOutcome.FAILED
    },
    val verificationNotice: String? = null
) {
    enum class Status {
        FLASH_SUCCESS,
        FLASH_SUCCESS_WITHOUT_VERIFICATION,
        VERIFICATION_COMPLETE,
        CANCELLED,
        FLASH_FAILED
    }

    data class SegmentSummary(
        val name: String,
        val flashOffset: Long,
        val sizeBytes: Long,
        val isVerified: Boolean,
        val md5Hex: String? = null
    )
}

class FlashRequest private constructor(
    val device: UsbDeviceInfo,
    val layout: FlashLayout,
    val eraseAllBeforeFlash: Boolean,
    val flashSizeOverride: FirmwareMetadata.FlashSize?,
    val expectedChipName: String?,
    val expectedFlashSizeBytes: Long
) {
    class Builder {
        private var device: UsbDeviceInfo? = null
        private var layout: FlashLayout? = null
        private var eraseAllBeforeFlash: Boolean = false
        private var flashSizeOverride: FirmwareMetadata.FlashSize? = null
        private var expectedChipName: String? = null
        private var expectedFlashSizeBytes: Long = -1L

        fun setDevice(device: UsbDeviceInfo) = apply { this.device = device }
        fun setLayout(layout: FlashLayout) = apply { this.layout = layout }
        fun setEraseAllBeforeFlash(eraseAll: Boolean) = apply { this.eraseAllBeforeFlash = eraseAll }
        fun setFlashSizeOverride(size: FirmwareMetadata.FlashSize?) = apply { this.flashSizeOverride = size }
        fun setExpectedChipName(name: String?) = apply { this.expectedChipName = name }
        fun setExpectedFlashSizeBytes(bytes: Long) = apply { this.expectedFlashSizeBytes = bytes }

        fun build(): FlashRequest {
            val d = device ?: throw FlashException(
                FlashErrorCode.INVALID_ARGUMENT,
                "No USB target device selected."
            )
            val l = layout ?: throw FlashException(
                FlashErrorCode.INVALID_ARGUMENT,
                "No validated flash layout provided."
            )
            if (l.segments.isEmpty()) {
                throw FlashException(
                    FlashErrorCode.INVALID_ARGUMENT,
                    "Flash layout contains zero firmware segments."
                )
            }
            return FlashRequest(
                device = d,
                layout = l,
                eraseAllBeforeFlash = eraseAllBeforeFlash,
                flashSizeOverride = flashSizeOverride,
                expectedChipName = expectedChipName,
                expectedFlashSizeBytes = expectedFlashSizeBytes
            )
        }
    }
}

interface CancelToken {
    fun cancel()
    fun isCancelled(): Boolean
}
