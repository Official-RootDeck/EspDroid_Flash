package com.rootdeck.espdroid.espdroidflash.domain

import com.esp.flash.FlashConfig
import com.esp.flash.FlashException
import com.esp.flash.FlashProgress
import com.esp.flash.FlashResult
import com.esp.flash.FlashRequest
import com.esp.flash.FlashState
import com.esp.flash.chips.ChipCapabilities
import com.esp.flash.chips.ChipInfo
import com.esp.flash.image.FirmwareMetadata
import com.esp.flash.usb.UsbDeviceInfo
import com.esp.flash.util.FlashLogger
import kotlinx.coroutines.flow.Flow

sealed interface UsbDeviceEvent {
    data class Attached(val device: UsbDeviceInfo) : UsbDeviceEvent
    data class Detached(val device: UsbDeviceInfo) : UsbDeviceEvent
}

sealed interface FlashSessionEvent {
    data class StateChanged(val state: FlashState) : FlashSessionEvent
    data class Progress(val progress: FlashProgress) : FlashSessionEvent
    data class Completed(val result: FlashResult) : FlashSessionEvent
    data class Failed(val error: FlashException) : FlashSessionEvent
}

interface FlashEngine {
    fun getChipCatalog(): List<ChipCapabilities>

    suspend fun getConnectedDevices(): List<UsbDeviceInfo>

    fun hasUsbPermission(device: UsbDeviceInfo): Boolean

    suspend fun requestUsbPermission(device: UsbDeviceInfo): Boolean

    fun observeDeviceEvents(): Flow<UsbDeviceEvent>

    fun observeLogs(): Flow<FlashLogger.LogEntry>

    fun getLogs(): List<FlashLogger.LogEntry>

    fun clearLogs()

    fun updateConfig(config: FlashConfig)

    suspend fun identifyChip(device: UsbDeviceInfo): Result<ChipInfo>

    suspend fun eraseFlash(
        device: UsbDeviceInfo,
        explicitSize: FirmwareMetadata.FlashSize? = null
    ): Result<Unit>

    suspend fun eraseRegion(
        device: UsbDeviceInfo,
        offset: Long,
        size: Long,
        explicitSize: FirmwareMetadata.FlashSize? = null
    ): Result<Unit>

    suspend fun pulseManualReset(
        device: UsbDeviceInfo,
        holdBootPin: Boolean
    ): Result<Unit>

    fun flash(request: FlashRequest): Flow<FlashSessionEvent>

    fun verifyFlash(request: FlashRequest): Flow<FlashSessionEvent>

    fun cancelActiveSession()

    fun isBusy(): Boolean

    fun close()
}
