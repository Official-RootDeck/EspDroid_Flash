package com.rootdeck.espdroid.espdroidflash.data

import android.content.Context
import com.esp.flash.EspFlashManager
import com.esp.flash.FlashConfig
import com.esp.flash.FlashException
import com.esp.flash.FlashProgress
import com.esp.flash.FlashRequest
import com.esp.flash.FlashResult
import com.esp.flash.FlashState
import com.esp.flash.callbacks.DeviceListener
import com.esp.flash.callbacks.FlashListener
import com.esp.flash.callbacks.LogListener
import com.esp.flash.chips.ChipCapabilities
import com.esp.flash.chips.ChipInfo
import com.esp.flash.image.FirmwareMetadata
import com.esp.flash.usb.UsbDeviceInfo
import com.esp.flash.util.FlashLogger
import com.rootdeck.espdroid.espdroidflash.domain.FlashEngine
import com.rootdeck.espdroid.espdroidflash.domain.FlashSessionEvent
import com.rootdeck.espdroid.espdroidflash.domain.UsbDeviceEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

class JavaFlashEngineAdapter(
    context: Context,
    initialConfig: FlashConfig = FlashConfig.defaults()
) : FlashEngine {

    private val manager = EspFlashManager(context.applicationContext, initialConfig, null)

    override fun getChipCatalog(): List<ChipCapabilities> =
        manager.chipRegistry.allRegisteredChips.toList()

    override suspend fun getConnectedDevices(): List<UsbDeviceInfo> = withContext(Dispatchers.IO) {
        manager.connectedDevicesSync
    }

    override fun hasUsbPermission(device: UsbDeviceInfo): Boolean =
        manager.hasUsbPermission(device)

    override suspend fun requestUsbPermission(device: UsbDeviceInfo): Boolean =
        withContext(Dispatchers.IO) {
            suspendCancellableCoroutine { cont ->
                manager.requestUsbPermission(device) { granted ->
                    if (cont.isActive) {
                        cont.resume(granted)
                    }
                }
            }
        }

    override fun observeDeviceEvents(): Flow<UsbDeviceEvent> = callbackFlow {
        val listener = object : DeviceListener {
            override fun onDeviceAttached(device: UsbDeviceInfo) {
                trySend(UsbDeviceEvent.Attached(device))
            }

            override fun onDeviceDetached(device: UsbDeviceInfo) {
                trySend(UsbDeviceEvent.Detached(device))
            }
        }
        manager.addDeviceListener(listener)
        awaitClose {
            manager.removeDeviceListener(listener)
        }
    }

    override fun observeLogs(): Flow<FlashLogger.LogEntry> = callbackFlow {
        val listener = LogListener { entry ->
            trySend(entry)
        }
        manager.addLogListener(listener)
        awaitClose {
            manager.removeLogListener(listener)
        }
    }

    override fun getLogs(): List<FlashLogger.LogEntry> = manager.logs

    override fun clearLogs() {
        manager.clearLogs()
    }

    override fun updateConfig(config: FlashConfig) {
        manager.config = config
    }

    override suspend fun identifyChip(device: UsbDeviceInfo): Result<ChipInfo> =
        withContext(Dispatchers.IO) {
            suspendCancellableCoroutine { cont ->
                manager.identifyChip(
                    device,
                    object : EspFlashManager.Callback<ChipInfo> {
                        override fun onSuccess(result: ChipInfo?) {
                            if (cont.isActive) {
                                if (result != null) {
                                    cont.resume(Result.success(result))
                                } else {
                                    cont.resume(
                                        Result.failure(
                                            FlashException(
                                                com.esp.flash.FlashErrorCode.CHIP_DETECTION_FAILED,
                                                "Chip detection returned null result."
                                            )
                                        )
                                    )
                                }
                            }
                        }

                        override fun onError(error: FlashException) {
                            if (cont.isActive) cont.resume(Result.failure(error))
                        }
                    }
                )
            }
        }

    override suspend fun eraseFlash(
        device: UsbDeviceInfo,
        explicitSize: FirmwareMetadata.FlashSize?
    ): Result<Unit> = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { cont ->
            manager.eraseFlash(
                device,
                explicitSize,
                object : EspFlashManager.Callback<Void> {
                    override fun onSuccess(result: Void?) {
                        if (cont.isActive) cont.resume(Result.success(Unit))
                    }

                    override fun onError(error: FlashException) {
                        if (cont.isActive) cont.resume(Result.failure(error))
                    }
                }
            )
        }
    }

    override suspend fun eraseRegion(
        device: UsbDeviceInfo,
        offset: Long,
        size: Long,
        explicitSize: FirmwareMetadata.FlashSize?
    ): Result<Unit> = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { cont ->
            manager.eraseRegion(
                device,
                offset,
                size,
                explicitSize,
                object : EspFlashManager.Callback<Void> {
                    override fun onSuccess(result: Void?) {
                        if (cont.isActive) cont.resume(Result.success(Unit))
                    }

                    override fun onError(error: FlashException) {
                        if (cont.isActive) cont.resume(Result.failure(error))
                    }
                }
            )
        }
    }

    override suspend fun pulseManualReset(
        device: UsbDeviceInfo,
        holdBootPin: Boolean
    ): Result<Unit> = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { cont ->
            manager.pulseManualReset(
                device,
                holdBootPin,
                object : EspFlashManager.Callback<Void> {
                    override fun onSuccess(result: Void?) {
                        if (cont.isActive) cont.resume(Result.success(Unit))
                    }

                    override fun onError(error: FlashException) {
                        if (cont.isActive) cont.resume(Result.failure(error))
                    }
                }
            )
        }
    }

    override fun flash(request: FlashRequest): Flow<FlashSessionEvent> = callbackFlow {
        val listener = object : FlashListener {
            override fun onProgress(progress: FlashProgress) {
                trySend(FlashSessionEvent.Progress(progress))
            }

            override fun onStateChanged(state: FlashState) {
                trySend(FlashSessionEvent.StateChanged(state))
            }

            override fun onComplete(result: FlashResult) {
                trySend(FlashSessionEvent.Completed(result))
                close()
            }

            override fun onError(error: FlashException) {
                trySend(FlashSessionEvent.Failed(error))
                close()
            }
        }
        val cancelToken = manager.flash(request, listener)
        awaitClose {
            cancelToken.cancel()
        }
    }

    override fun verifyFlash(request: FlashRequest): Flow<FlashSessionEvent> = callbackFlow {
        val listener = object : FlashListener {
            override fun onProgress(progress: FlashProgress) {
                trySend(FlashSessionEvent.Progress(progress))
            }

            override fun onStateChanged(state: FlashState) {
                trySend(FlashSessionEvent.StateChanged(state))
            }

            override fun onComplete(result: FlashResult) {
                trySend(FlashSessionEvent.Completed(result))
                close()
            }

            override fun onError(error: FlashException) {
                trySend(FlashSessionEvent.Failed(error))
                close()
            }
        }
        val cancelToken = manager.verifyFlash(request, listener)
        awaitClose {
            cancelToken.cancel()
        }
    }

    override fun cancelActiveSession() {
        manager.cancelActiveSession()
    }

    override fun isBusy(): Boolean = manager.isBusy

    override fun close() {
        manager.close()
    }
}
