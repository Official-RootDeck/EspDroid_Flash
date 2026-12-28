package com.esp.flash.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import com.esp.flash.FlashConfig
import com.esp.flash.FlashErrorCode
import com.esp.flash.FlashException
import com.esp.flash.callbacks.DeviceListener
import com.esp.flash.util.FlashLogger
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.Ch34xSerialDriver
import com.hoho.android.usbserial.driver.Cp21xxSerialDriver
import com.hoho.android.usbserial.driver.FtdiSerialDriver
import com.hoho.android.usbserial.driver.ProbeTable
import com.hoho.android.usbserial.driver.ProlificSerialDriver
import com.hoho.android.usbserial.driver.SerialTimeoutException
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class BridgeType {
    CP210X,
    CH34X,
    FTDI,
    PL2303,
    ESPRESSIF_CDC,
    GENERIC_CDC,
    UNKNOWN
}

data class UsbDeviceInfo(
    val vendorId: Int,
    val productId: Int,
    val deviceName: String,
    val productName: String? = null,
    val manufacturerName: String? = null,
    val serialNumber: String? = null,
    val portIndex: Int = 0,
    val bridgeType: BridgeType = BridgeType.UNKNOWN,
    val usbDevice: UsbDevice? = null,
    val isPermissionGranted: Boolean = false,
    val permissionGrantedOverride: Boolean? = null
) {
    val uniquePortKey: String
        get() = "$deviceName:$portIndex:$vendorId:$productId"

    val vidPidHex: String
        get() = String.format(Locale.US, "%04X:%04X", vendorId and 0xFFFF, productId and 0xFFFF)

    val displayLabel: String
        get() {
            val base = productName?.takeIf { it.isNotBlank() } ?: bridgeType.name
            val portSuffix = if (portIndex > 0) " · Port $portIndex" else ""
            return "$base ($vidPidHex)$portSuffix"
        }

    fun hasPermission(): Boolean = permissionGrantedOverride ?: isPermissionGranted

    companion object {
        @JvmStatic
        fun findLogicalMatch(
            devices: List<UsbDeviceInfo>,
            target: UsbDeviceInfo?,
            preferredKey: String? = null,
            preferredPids: Set<Int> = emptySet()
        ): UsbDeviceInfo? {
            if (devices.isEmpty()) return null
            if (!preferredKey.isNullOrBlank()) {
                devices.firstOrNull { it.uniquePortKey == preferredKey }?.let { return it }
            }
            if (target == null) return null

            devices.firstOrNull { it.uniquePortKey == target.uniquePortKey }?.let { return it }

            val serial = target.serialNumber?.takeIf { it.isNotBlank() }
            if (serial != null) {
                if (preferredPids.isNotEmpty()) {
                    devices.firstOrNull {
                        it.vendorId == target.vendorId &&
                            it.productId in preferredPids &&
                            it.portIndex == target.portIndex &&
                            serial.equals(it.serialNumber, ignoreCase = false)
                    }?.let { return it }
                }
                devices.firstOrNull {
                    it.vendorId == target.vendorId &&
                        it.productId == target.productId &&
                        it.portIndex == target.portIndex &&
                        serial.equals(it.serialNumber, ignoreCase = false)
                }?.let { return it }
                devices.firstOrNull {
                    it.vendorId == target.vendorId &&
                        it.portIndex == target.portIndex &&
                        serial.equals(it.serialNumber, ignoreCase = false)
                }?.let { return it }
            }

            if (preferredPids.isNotEmpty()) {
                devices.firstOrNull {
                    it.vendorId == target.vendorId &&
                        it.productId in preferredPids &&
                        it.portIndex == target.portIndex
                }?.let { return it }
            }

            return devices.firstOrNull {
                it.vendorId == target.vendorId &&
                    it.productId == target.productId &&
                    it.portIndex == target.portIndex &&
                    it.deviceName == target.deviceName
            }
        }
    }
}

open class SerialTransportFailureException(
    val errorCode: FlashErrorCode,
    message: String,
    cause: Throwable? = null
) : IOException(message, cause)

interface SerialTransport : Closeable {
    val currentBaudRate: Int
    val bridgeType: BridgeType
    val vendorId: Int
    val productId: Int

    @Throws(IOException::class)
    fun open(baudRate: Int)

    @Throws(IOException::class)
    fun setBaudRate(baudRate: Int)

    @Throws(IOException::class)
    fun write(data: ByteArray, timeoutMs: Int): Int

    @Throws(IOException::class)
    fun write(data: ByteArray, timeoutMs: Int, isCancelled: () -> Boolean): Int =
        write(data, timeoutMs)

    @Throws(IOException::class)
    fun read(buffer: ByteArray, timeoutMs: Int): Int

    @Throws(IOException::class)
    fun purgeBuffers()

    @Throws(IOException::class)
    fun setDtrRts(dtr: Boolean, rts: Boolean)
}

class UsbSerialTransport(
    private val usbManager: UsbManager,
    private val usbDevice: UsbDevice,
    private val serialPort: UsbSerialPort,
    override val bridgeType: BridgeType,
    private val logger: FlashLogger,
    private val portWriter: ((UsbSerialPort, ByteArray, Int) -> Unit)? = null
) : SerialTransport {

    @Volatile
    private var connection: UsbDeviceConnection? = null

    @Volatile
    private var baudRate: Int = 115200

    private val detachedFlag = AtomicBoolean(false)
    private val closedFlag = AtomicBoolean(false)

    override val currentBaudRate: Int
        get() = baudRate

    override val vendorId: Int
        get() = usbDevice.vendorId

    override val productId: Int
        get() = usbDevice.productId

    override fun open(baudRate: Int) {
        val conn = usbManager.openDevice(usbDevice)
            ?: throw IOException("UsbManager.openDevice failed for ${usbDevice.deviceName}.")
        try {
            serialPort.open(conn)
            serialPort.setParameters(
                baudRate,
                UsbSerialPort.DATABITS_8,
                UsbSerialPort.STOPBITS_1,
                UsbSerialPort.PARITY_NONE
            )
            this.connection = conn
            this.baudRate = baudRate
            purgeBuffers()
        } catch (e: Exception) {
            try {
                serialPort.close()
            } catch (_: Exception) {
            }
            conn.close()
            throw IOException("Failed to configure serial port at $baudRate bps: ${e.message}", e)
        }
    }

    override fun setBaudRate(baudRate: Int) {
        this.baudRate = baudRate
        serialPort.setParameters(
            baudRate,
            UsbSerialPort.DATABITS_8,
            UsbSerialPort.STOPBITS_1,
            UsbSerialPort.PARITY_NONE
        )
        logger.debug("USB", "Serial transport baud rate switched to $baudRate bps")
    }

    override fun write(data: ByteArray, timeoutMs: Int): Int =
        write(data, timeoutMs) { false }

    override fun write(data: ByteArray, timeoutMs: Int, isCancelled: () -> Boolean): Int {
        if (data.isEmpty()) return 0
        val effectiveTimeoutMs = timeoutMs.coerceAtLeast(100)
        val deadlineMs = AndroidUsbManager.monotonicMillis() + effectiveTimeoutMs.toLong()
        var offset = 0
        var iterations = 0
        val maxIterations = data.size + 4

        while (offset < data.size) {
            if (isCancelled()) {
                throw SerialTransportFailureException(
                    FlashErrorCode.CANCELLED,
                    "Serial write cancelled after $offset/${data.size} bytes."
                )
            }
            if (detachedFlag.get() || closedFlag.get()) {
                throw SerialTransportFailureException(
                    FlashErrorCode.USB_DISCONNECTED,
                    "USB device disconnected before write completed ($offset/${data.size} bytes)."
                )
            }
            if (++iterations > maxIterations) {
                throw SerialTransportFailureException(
                    FlashErrorCode.TRANSFER_TIMEOUT,
                    "Exceeded bounded write retry iterations ($offset/${data.size} bytes written)."
                )
            }
            val remainingMs = (deadlineMs - AndroidUsbManager.monotonicMillis()).toInt()
            if (remainingMs <= 0) {
                throw SerialTransportFailureException(
                    FlashErrorCode.TRANSFER_TIMEOUT,
                    "Serial write deadline expired after ${effectiveTimeoutMs}ms ($offset/${data.size} bytes written)."
                )
            }

            val chunk = if (offset == 0) data else data.copyOfRange(offset, data.size)
            try {
                val sliceTimeoutMs = minOf(remainingMs, AndroidUsbManager.WRITE_SLICE_TIMEOUT_MS).coerceAtLeast(50)
                if (portWriter != null) {
                    portWriter.invoke(serialPort, chunk, sliceTimeoutMs)
                } else {
                    serialPort.write(chunk, sliceTimeoutMs)
                }
                offset += chunk.size
            } catch (e: SerialTimeoutException) {
                val transferred = e.bytesTransferred
                if (isCancelled()) {
                    throw SerialTransportFailureException(
                        FlashErrorCode.CANCELLED,
                        "Serial write cancelled during USB transfer ($offset/${data.size} bytes).",
                        e
                    )
                }
                if (detachedFlag.get() || closedFlag.get()) {
                    throw SerialTransportFailureException(
                        FlashErrorCode.USB_DISCONNECTED,
                        "USB device detached during serial write ($offset/${data.size} bytes).",
                        e
                    )
                }
                if (transferred < 0 || transferred > chunk.size) {
                    throw SerialTransportFailureException(
                        FlashErrorCode.PACKET_CORRUPTION,
                        "Invalid serial bytesTransferred=$transferred (chunk=${chunk.size}).",
                        e
                    )
                }
                if (transferred == 0) {
                    throw SerialTransportFailureException(
                        FlashErrorCode.TRANSFER_TIMEOUT,
                        "Serial write timed out with zero byte progress ($offset/${data.size} bytes written).",
                        e
                    )
                }
                offset += transferred
                logger.debug("USB", "Resuming partial serial write at offset $offset/${data.size}")
            } catch (e: InterruptedIOException) {
                if (isCancelled()) {
                    throw SerialTransportFailureException(
                        FlashErrorCode.CANCELLED,
                        "Serial write interrupted by cancellation.",
                        e
                    )
                }
                throw SerialTransportFailureException(
                    if (detachedFlag.get() || closedFlag.get()) FlashErrorCode.USB_DISCONNECTED else FlashErrorCode.TRANSFER_TIMEOUT,
                    "Serial write interrupted: ${e.message}",
                    e
                )
            } catch (e: IOException) {
                if (detachedFlag.get() || closedFlag.get()) {
                    throw SerialTransportFailureException(
                        FlashErrorCode.USB_DISCONNECTED,
                        "USB device detached during serial write: ${e.message}",
                        e
                    )
                }
                throw e
            }
        }
        return offset
    }

    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        if (detachedFlag.get() || closedFlag.get()) return -1
        return try {
            serialPort.read(buffer, timeoutMs)
        } catch (e: IOException) {
            if (detachedFlag.get() || closedFlag.get()) {
                throw SerialTransportFailureException(
                    FlashErrorCode.USB_DISCONNECTED,
                    "USB device detached during serial read: ${e.message}",
                    e
                )
            }
            throw e
        }
    }

    override fun purgeBuffers() {
        if (detachedFlag.get() || closedFlag.get()) return
        try {
            serialPort.purgeHwBuffers(true, true)
        } catch (_: UnsupportedOperationException) {
            // Drain any stale RX bytes briefly
            val drainBuf = ByteArray(512)
            repeat(3) {
                val n = try {
                    serialPort.read(drainBuf, 5)
                } catch (_: Exception) {
                    0
                }
                if (n <= 0) return
            }
        } catch (_: IOException) {
        }
    }

    override fun setDtrRts(dtr: Boolean, rts: Boolean) {
        if (detachedFlag.get() || closedFlag.get()) {
            throw SerialTransportFailureException(
                FlashErrorCode.USB_DISCONNECTED,
                "USB device is disconnected."
            )
        }
        try {
            serialPort.dtr = dtr
            serialPort.rts = rts
        } catch (e: UnsupportedOperationException) {
            logger.debug("USB", "DTR/RTS control not supported by bridge: ${e.message}")
        } catch (e: IOException) {
            if (detachedFlag.get() || closedFlag.get()) {
                throw SerialTransportFailureException(
                    FlashErrorCode.USB_DISCONNECTED,
                    "USB device disconnected while toggling DTR/RTS: ${e.message}",
                    e
                )
            }
            throw e
        }
    }

    fun markDetachedAndClose() {
        detachedFlag.set(true)
        close()
    }

    override fun close() {
        if (!closedFlag.compareAndSet(false, true)) return
        try {
            serialPort.close()
        } catch (_: Exception) {
        }
        try {
            connection?.close()
        } catch (_: Exception) {
        }
        connection = null
    }
}

class AndroidUsbManager(
    context: Context,
    usbManagerOverride: UsbManager? = null,
    private val logger: FlashLogger = FlashLogger()
) : Closeable {

    private val appContext = context.applicationContext
    private val usbManager: UsbManager? = usbManagerOverride
        ?: (appContext.getSystemService(Context.USB_SERVICE) as? UsbManager)

    private val prober: UsbSerialProber = createEspProber()
    private val deviceListeners = CopyOnWriteArrayList<DeviceListener>()
    private val portLock = Any()
    private val activePortOpen = AtomicBoolean(false)
    @Volatile
    private var activeTransport: UsbSerialTransport? = null
    @Volatile
    private var activeDeviceName: String? = null
    private val receiverRegistered = AtomicBoolean(false)
    private val pendingPermissionCallbacks =
        java.util.concurrent.ConcurrentHashMap<String, MutableList<(Boolean) -> Unit>>()

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }

            when (action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val key = device?.deviceName
                    logger.info("USB", "Permission result for ${device?.deviceName ?: "unknown"}: granted=$granted")
                    if (key != null) {
                        val callbacks = pendingPermissionCallbacks.remove(key)
                        callbacks?.forEach { cb -> cb(granted) }
                    } else {
                        val allKeys = pendingPermissionCallbacks.keys.toList()
                        allKeys.forEach { k ->
                            pendingPermissionCallbacks.remove(k)?.forEach { cb -> cb(granted) }
                        }
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    if (device != null) {
                        val mapped = probeDevicePorts(device)
                        mapped.forEach { info ->
                            deviceListeners.forEach { it.onDeviceAttached(info) }
                        }
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (device != null) {
                        pendingPermissionCallbacks.remove(device.deviceName)?.forEach { cb -> cb(false) }
                        if (device.deviceName == activeDeviceName) {
                            logger.warn("USB", "Active USB device detached (${device.deviceName}); aborting transport.")
                            activeTransport?.markDetachedAndClose()
                        }
                        val mapped = probeDevicePorts(device, detachedFallback = true)
                        mapped.forEach { info ->
                            deviceListeners.forEach { it.onDeviceDetached(info) }
                        }
                    }
                }
            }
        }
    }

    init {
        registerReceivers()
    }

    fun addDeviceListener(listener: DeviceListener) {
        deviceListeners.addIfAbsent(listener)
    }

    fun removeDeviceListener(listener: DeviceListener) {
        deviceListeners.remove(listener)
    }

    fun listConnectedDevices(): List<UsbDeviceInfo> {
        val mgr = usbManager ?: return emptyList()
        val deviceMap = try {
            mgr.deviceList
        } catch (_: SecurityException) {
            return emptyList()
        }
        val out = mutableListOf<UsbDeviceInfo>()
        for (usbDevice in deviceMap.values) {
            out += probeDevicePorts(usbDevice)
        }
        return out.sortedBy { it.uniquePortKey }
    }

    fun hasPermission(deviceInfo: UsbDeviceInfo): Boolean {
        deviceInfo.permissionGrantedOverride?.let { return it }
        val mgr = usbManager ?: return false
        val usbDev = deviceInfo.usbDevice ?: mgr.deviceList[deviceInfo.deviceName] ?: return false
        return try {
            mgr.hasPermission(usbDev)
        } catch (_: SecurityException) {
            false
        }
    }

    fun requestPermission(deviceInfo: UsbDeviceInfo, callback: (Boolean) -> Unit) {
        deviceInfo.permissionGrantedOverride?.let {
            callback(it)
            return
        }
        val mgr = usbManager
        val usbDev = deviceInfo.usbDevice ?: mgr?.deviceList?.get(deviceInfo.deviceName)
        if (mgr == null || usbDev == null) {
            callback(false)
            return
        }
        if (mgr.hasPermission(usbDev)) {
            callback(true)
            return
        }
        val callbacks = pendingPermissionCallbacks.getOrPut(usbDev.deviceName) {
            CopyOnWriteArrayList()
        }
        callbacks += callback

        val permIntent = Intent(ACTION_USB_PERMISSION).apply {
            setPackage(appContext.packageName)
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getBroadcast(appContext, usbDev.deviceId, permIntent, flags)
        mgr.requestPermission(usbDev, pi)
    }

    fun requestPermissionBlocking(deviceInfo: UsbDeviceInfo, timeoutMs: Long = 30_000L): Boolean {
        if (hasPermission(deviceInfo)) return true
        val mgr = usbManager
        val usbDev = deviceInfo.usbDevice ?: mgr?.deviceList?.get(deviceInfo.deviceName)
        if (mgr == null || usbDev == null) return false

        val latch = CountDownLatch(1)
        var granted = false
        val cb: (Boolean) -> Unit = { result ->
            granted = result
            latch.countDown()
        }
        val callbacks = pendingPermissionCallbacks.getOrPut(usbDev.deviceName) {
            CopyOnWriteArrayList()
        }
        callbacks += cb

        val permIntent = Intent(ACTION_USB_PERMISSION).apply {
            setPackage(appContext.packageName)
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getBroadcast(appContext, usbDev.deviceId, permIntent, flags)
        mgr.requestPermission(usbDev, pi)

        val completed = try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!completed) {
            pendingPermissionCallbacks[usbDev.deviceName]?.remove(cb)
        }
        return completed && granted
    }

    @Throws(FlashException::class)
    fun openTransport(deviceInfo: UsbDeviceInfo, baudRate: Int): SerialTransport {
        val mgr = usbManager ?: throw FlashException(
            FlashErrorCode.USB_CONNECTION_FAILED,
            "Android UsbManager system service is unavailable."
        )
        val liveDevices = listConnectedDevices()
        val matched = UsbDeviceInfo.findLogicalMatch(liveDevices, deviceInfo) ?: deviceInfo
        val usbDev = matched.usbDevice ?: mgr.deviceList[matched.deviceName]
            ?: throw FlashException(
                FlashErrorCode.USB_DISCONNECTED,
                "USB device '${deviceInfo.displayLabel}' is no longer connected."
            )
        if (!mgr.hasPermission(usbDev)) {
            throw FlashException(
                FlashErrorCode.USB_PERMISSION_DENIED,
                "USB Host permission not granted for ${matched.displayLabel}."
            )
        }
        if (isPureHidDevice(usbDev) ||
            (usbDev.vendorId == ESPRESSIF_VID && !hasCdcSerialInterface(usbDev))
        ) {
            throw FlashException(
                FlashErrorCode.USB_CONNECTION_FAILED,
                "USB device ${matched.displayLabel} exposes only HID/JTAG interfaces without a CDC serial port."
            )
        }

        val driver = prober.probeDevice(usbDev) ?: throw FlashException(
            FlashErrorCode.USB_CONNECTION_FAILED,
            "No compatible USB-serial driver found for ${matched.displayLabel}."
        )
        if (driver is CdcAcmSerialDriver && !hasCdcSerialInterface(usbDev)) {
            throw FlashException(
                FlashErrorCode.USB_CONNECTION_FAILED,
                "Composite USB device ${matched.displayLabel} does not expose valid CDC-ACM serial interfaces."
            )
        }
        val port = driver.ports.getOrNull(matched.portIndex)
            ?: driver.ports.firstOrNull()
            ?: throw FlashException(
                FlashErrorCode.USB_CONNECTION_FAILED,
                "Serial port ${matched.portIndex} unavailable on ${matched.displayLabel}."
            )

        synchronized(portLock) {
            if (!activePortOpen.compareAndSet(false, true)) {
                throw FlashException(
                    FlashErrorCode.USB_CONNECTION_FAILED,
                    "Another serial operation currently holds the USB port."
                )
            }
            val transport = UsbSerialTransport(
                usbManager = mgr,
                usbDevice = usbDev,
                serialPort = port,
                bridgeType = matched.bridgeType,
                logger = logger
            )
            return try {
                transport.open(baudRate)
                activeTransport = transport
                activeDeviceName = usbDev.deviceName
                val closed = AtomicBoolean(false)
                object : SerialTransport by transport {
                    override fun close() {
                        if (!closed.compareAndSet(false, true)) return
                        try {
                            transport.close()
                        } finally {
                            synchronized(portLock) {
                                if (activeTransport === transport) {
                                    activeTransport = null
                                    activeDeviceName = null
                                }
                            }
                            activePortOpen.set(false)
                        }
                    }
                }
            } catch (e: IOException) {
                activeTransport = null
                activeDeviceName = null
                activePortOpen.set(false)
                throw FlashException(
                    FlashErrorCode.USB_CONNECTION_FAILED,
                    "Unable to open serial port on ${matched.displayLabel}: ${e.message}",
                    e
                )
            } catch (e: RuntimeException) {
                activeTransport = null
                activeDeviceName = null
                activePortOpen.set(false)
                throw FlashException(
                    FlashErrorCode.USB_CONNECTION_FAILED,
                    "Unable to open serial port on ${matched.displayLabel}: ${e.message}",
                    e
                )
            }
        }
    }

    @Throws(FlashException::class)
    fun waitForReenumeration(
        previousDevice: UsbDeviceInfo,
        expectedProductIds: Set<Int> = DEFAULT_BOOTLOADER_REENUM_PIDS,
        timeoutMs: Long = DEFAULT_REENUMERATION_TIMEOUT_MS,
        pollIntervalMs: Long = 100L,
        isCancelled: () -> Boolean = { false }
    ): UsbDeviceInfo = waitForReenumerationInternal(
        previousDevice = previousDevice,
        expectedProductIds = expectedProductIds,
        timeoutMs = timeoutMs,
        pollIntervalMs = pollIntervalMs,
        isCancelled = isCancelled,
        deviceSupplier = { listConnectedDevices() },
        sleeper = { ms -> sleepCancellable(ms, isCancelled) }
    )

    fun probeDevicePorts(
        usbDevice: UsbDevice,
        detachedFallback: Boolean = false
    ): List<UsbDeviceInfo> {
        // Composite filter for Espressif native USB (0x303A): ignore pure HID or vendor-JTAG-only devices
        if (usbDevice.vendorId == ESPRESSIF_VID && !hasCdcSerialInterface(usbDevice)) {
            if (!detachedFallback) {
                logger.debug("USB", "Ignoring non-CDC interface(s) on Espressif device PID=0x${usbDevice.productId.toString(16)}")
                return emptyList()
            }
        }
        // Reject pure HID devices on any VID
        if (isPureHidDevice(usbDevice)) {
            return emptyList()
        }

        val driver = prober.probeDevice(usbDevice)
        if (!detachedFallback && driver is CdcAcmSerialDriver && !hasCdcSerialInterface(usbDevice)) {
            logger.debug("USB", "Skipping CdcAcm match lacking paired COMM/ACM + CDC_DATA interfaces on PID=0x${usbDevice.productId.toString(16)}")
            return emptyList()
        }
        val bridge = classifyBridge(usbDevice, driver)
        val mgr = usbManager
        val granted = try {
            mgr?.hasPermission(usbDevice) ?: false
        } catch (_: SecurityException) {
            false
        }

        val portCount = driver?.ports?.size ?: if (detachedFallback) 1 else 0
        if (portCount <= 0) return emptyList()

        val productName = safeGetProductName(usbDevice)
        val manufacturerName = safeGetManufacturerName(usbDevice)
        val serial = safeGetSerialNumber(usbDevice, granted)

        return (0 until portCount).map { idx ->
            UsbDeviceInfo(
                vendorId = usbDevice.vendorId,
                productId = usbDevice.productId,
                deviceName = usbDevice.deviceName,
                productName = productName,
                manufacturerName = manufacturerName,
                serialNumber = serial,
                portIndex = idx,
                bridgeType = bridge,
                usbDevice = usbDevice,
                isPermissionGranted = granted
            )
        }
    }

    private fun registerReceivers() {
        if (!receiverRegistered.compareAndSet(false, true)) return
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appContext.registerReceiver(usbReceiver, filter)
            }
        } catch (_: Exception) {
            receiverRegistered.set(false)
        }
    }

    override fun close() {
        activeTransport?.markDetachedAndClose()
        activeTransport = null
        activeDeviceName = null
        activePortOpen.set(false)
        if (receiverRegistered.compareAndSet(true, false)) {
            try {
                appContext.unregisterReceiver(usbReceiver)
            } catch (_: Exception) {
            }
        }
        pendingPermissionCallbacks.clear()
        deviceListeners.clear()
    }

    companion object {
        const val ACTION_USB_PERMISSION = "com.esp.flash.USB_PERMISSION"
        const val ESPRESSIF_VID = 0x303A
        const val WRITE_SLICE_TIMEOUT_MS = 1000
        const val DEFAULT_REENUMERATION_TIMEOUT_MS = 6_000L
        val DEFAULT_BOOTLOADER_REENUM_PIDS = setOf(0x1001, 0x0002)

        @JvmStatic
        internal fun monotonicMillis(): Long = System.nanoTime() / 1_000_000L

        @JvmStatic
        fun sleepCancellable(delayMs: Long, isCancelled: () -> Boolean) {
            if (delayMs <= 0L) {
                if (isCancelled()) {
                    throw FlashException(FlashErrorCode.CANCELLED, "Operation cancelled.")
                }
                return
            }
            val deadline = monotonicMillis() + delayMs
            while (true) {
                if (isCancelled() || Thread.currentThread().isInterrupted) {
                    throw FlashException(FlashErrorCode.CANCELLED, "Operation cancelled during USB delay.")
                }
                val remaining = deadline - monotonicMillis()
                if (remaining <= 0L) break
                try {
                    Thread.sleep(minOf(remaining, 10L))
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw FlashException(FlashErrorCode.CANCELLED, "USB reset sequence interrupted.", e)
                }
            }
        }

        @JvmStatic
        internal fun waitForReenumerationInternal(
            previousDevice: UsbDeviceInfo,
            expectedProductIds: Set<Int>,
            timeoutMs: Long,
            pollIntervalMs: Long,
            isCancelled: () -> Boolean,
            deviceSupplier: () -> List<UsbDeviceInfo>,
            sleeper: (Long) -> Unit,
            nowMs: () -> Long = { monotonicMillis() }
        ): UsbDeviceInfo {
            val deadline = nowMs() + timeoutMs.coerceAtLeast(250L)
            var sawDetachOrPidShift = false

            while (nowMs() < deadline) {
                if (isCancelled()) {
                    throw FlashException(FlashErrorCode.CANCELLED, "USB re-enumeration cancelled.")
                }
                val current = deviceSupplier()
                // Prefer matching device whose PID transitioned into bootloader PIDs (e.g. 0x4001 -> 0x1001)
                val targetPidMatch = UsbDeviceInfo.findLogicalMatch(
                    devices = current.filter { it.productId in expectedProductIds },
                    target = previousDevice,
                    preferredPids = expectedProductIds
                )
                if (targetPidMatch != null &&
                    (targetPidMatch.productId != previousDevice.productId ||
                        sawDetachOrPidShift ||
                        targetPidMatch.deviceName != previousDevice.deviceName)
                ) {
                    return targetPidMatch
                }

                val sameDevice = UsbDeviceInfo.findLogicalMatch(current, previousDevice)
                if (sameDevice == null) {
                    sawDetachOrPidShift = true
                } else if (sawDetachOrPidShift) {
                    return sameDevice
                }
                sleeper(pollIntervalMs.coerceIn(10L, 250L))
            }

            throw FlashException(
                FlashErrorCode.USB_DISCONNECTED,
                "USB device ${previousDevice.displayLabel} did not re-enumerate into bootloader mode within ${timeoutMs}ms."
            )
        }

        @JvmStatic
        @JvmOverloads
        fun enterBootloaderReset(
            transport: SerialTransport,
            profile: FlashConfig.ResetProfile,
            logger: FlashLogger,
            isCancelled: () -> Boolean = { false }
        ) {
            try {
                when (profile) {
                    FlashConfig.ResetProfile.NO_RESET -> {
                        logger.info("RESET", "Reset profile NO_RESET: manual bootloader entry expected.")
                    }
                    FlashConfig.ResetProfile.AUTO -> {
                        when {
                            transport.vendorId == ESPRESSIF_VID || transport.bridgeType == BridgeType.ESPRESSIF_CDC -> {
                                executeUsbSerialJtagReset(transport, logger, isCancelled)
                            }
                            transport.bridgeType == BridgeType.CH34X -> {
                                executeCh340AutoReset(transport, logger, isCancelled)
                            }
                            else -> {
                                executeClassicDtrRtsReset(transport, logger, isCancelled)
                            }
                        }
                    }
                    FlashConfig.ResetProfile.CLASSIC_DTR_RTS -> {
                        executeClassicDtrRtsReset(transport, logger, isCancelled)
                    }
                    FlashConfig.ResetProfile.USB_SERIAL_JTAG -> {
                        executeUsbSerialJtagReset(transport, logger, isCancelled)
                    }
                }
                transport.purgeBuffers()
            } catch (e: SerialTransportFailureException) {
                throw FlashException(e.errorCode, e.message ?: "USB reset failed.", e)
            } catch (e: IOException) {
                throw FlashException(FlashErrorCode.USB_DISCONNECTED, "USB reset I/O error: ${e.message}", e)
            }
        }

        private fun executeClassicDtrRtsReset(
            transport: SerialTransport,
            logger: FlashLogger,
            isCancelled: () -> Boolean
        ) {
            logger.debug("RESET", "Executing classic DTR/RTS bootloader reset sequence")
            transport.setDtrRts(dtr = false, rts = true)
            sleepCancellable(100L, isCancelled)
            transport.setDtrRts(dtr = true, rts = false)
            sleepCancellable(50L, isCancelled)
            transport.setDtrRts(dtr = false, rts = false)
        }

        private fun executeCh340AutoReset(
            transport: SerialTransport,
            logger: FlashLogger,
            isCancelled: () -> Boolean
        ) {
            logger.debug("RESET", "Executing CH340/CH341/CH9102 dual-line bootloader reset sequence")
            transport.setDtrRts(dtr = false, rts = false)
            sleepCancellable(25L, isCancelled)
            // Pull EN low first, then assert IO0 low BEFORE releasing EN to compensate for CH340 control URB ordering
            transport.setDtrRts(dtr = false, rts = true)
            sleepCancellable(120L, isCancelled)
            transport.setDtrRts(dtr = true, rts = true)
            sleepCancellable(25L, isCancelled)
            transport.setDtrRts(dtr = true, rts = false)
            sleepCancellable(75L, isCancelled)
            transport.setDtrRts(dtr = false, rts = false)
        }

        private fun executeUsbSerialJtagReset(
            transport: SerialTransport,
            logger: FlashLogger,
            isCancelled: () -> Boolean
        ) {
            logger.debug("RESET", "Executing Espressif USB Serial/JTAG bootloader reset sequence")
            transport.setDtrRts(dtr = false, rts = false)
            sleepCancellable(20L, isCancelled)
            transport.setDtrRts(dtr = true, rts = false)
            sleepCancellable(20L, isCancelled)
            transport.setDtrRts(dtr = false, rts = true)
            sleepCancellable(100L, isCancelled)
            transport.setDtrRts(dtr = true, rts = true)
            sleepCancellable(50L, isCancelled)
            transport.setDtrRts(dtr = false, rts = false)
        }

        @JvmStatic
        @JvmOverloads
        fun directRtsEnReset(
            transport: SerialTransport,
            holdBootPin: Boolean,
            logger: FlashLogger,
            isCancelled: () -> Boolean = { false }
        ) {
            try {
                if (holdBootPin) {
                    logger.debug("RESET", "Direct manual IO0=LOW + EN pulse sequence")
                    transport.setDtrRts(dtr = true, rts = true)
                    sleepCancellable(100L, isCancelled)
                    transport.setDtrRts(dtr = true, rts = false)
                    sleepCancellable(60L, isCancelled)
                    transport.setDtrRts(dtr = false, rts = false)
                } else {
                    logger.debug("RESET", "Direct manual RTS/EN reset pulse")
                    transport.setDtrRts(dtr = false, rts = true)
                    sleepCancellable(100L, isCancelled)
                    transport.setDtrRts(dtr = false, rts = false)
                }
            } catch (e: SerialTransportFailureException) {
                throw FlashException(e.errorCode, e.message ?: "Direct reset failed.", e)
            } catch (e: IOException) {
                throw FlashException(FlashErrorCode.USB_DISCONNECTED, "Direct reset I/O error: ${e.message}", e)
            }
        }

        @JvmStatic
        @JvmOverloads
        fun hardResetChip(
            transport: SerialTransport,
            profile: FlashConfig.ResetProfile,
            logger: FlashLogger,
            isCancelled: () -> Boolean = { false }
        ) {
            if (profile == FlashConfig.ResetProfile.NO_RESET) return
            directRtsEnReset(transport, holdBootPin = false, logger = logger, isCancelled = isCancelled)
        }

        @JvmStatic
        fun createEspProbeTable(): ProbeTable {
            val table = UsbSerialProber.getDefaultProbeTable()
            // Silicon Labs CP210x
            table.addProduct(0x10C4, 0xEA60, Cp21xxSerialDriver::class.java)
            table.addProduct(0x10C4, 0xEA70, Cp21xxSerialDriver::class.java)
            table.addProduct(0x10C4, 0xEA71, Cp21xxSerialDriver::class.java)
            // WCH CH340 / CH341 / CH9102 / CH343
            table.addProduct(0x1A86, 0x7523, Ch34xSerialDriver::class.java)
            table.addProduct(0x1A86, 0x5523, Ch34xSerialDriver::class.java)
            table.addProduct(0x1A86, 0x55D4, CdcAcmSerialDriver::class.java) // CH9102 USB CDC
            table.addProduct(0x1A86, 0x55D3, CdcAcmSerialDriver::class.java) // CH343 USB CDC
            // FTDI
            table.addProduct(0x0403, 0x6001, FtdiSerialDriver::class.java)
            table.addProduct(0x0403, 0x6010, FtdiSerialDriver::class.java)
            table.addProduct(0x0403, 0x6011, FtdiSerialDriver::class.java)
            table.addProduct(0x0403, 0x6014, FtdiSerialDriver::class.java)
            table.addProduct(0x0403, 0x6015, FtdiSerialDriver::class.java)
            // Prolific PL2303
            table.addProduct(0x067B, 0x2303, ProlificSerialDriver::class.java)
            table.addProduct(0x067B, 0x23A3, ProlificSerialDriver::class.java)
            table.addProduct(0x067B, 0x23C3, ProlificSerialDriver::class.java)
            // Espressif native USB Serial/JTAG & CDC-ACM (espressif/usb-pids; gated by hasCdcSerialInterface)
            table.addProduct(0x303A, 0x1001, CdcAcmSerialDriver::class.java) // ESP32-C3/S3/C6/H2/P4 USB Serial/JTAG
            table.addProduct(0x303A, 0x1002, CdcAcmSerialDriver::class.java) // Espressif USB-Bridge
            table.addProduct(0x303A, 0x1003, CdcAcmSerialDriver::class.java) // Espressif USB-Bridge variant
            table.addProduct(0x303A, 0x0002, CdcAcmSerialDriver::class.java) // ESP32-S2 CDC
            table.addProduct(0x303A, 0x4001, CdcAcmSerialDriver::class.java) // ESP-Prog / JTAG+CDC bridge
            table.addProduct(0x303A, 0x4002, CdcAcmSerialDriver::class.java) // ESP-Prog-2 / composite CDC+JTAG bridge
            table.addProduct(0x303A, 0x8000, CdcAcmSerialDriver::class.java) // Espressif composite CDC/DFU PID
            table.addProduct(0x303A, 0x80D1, CdcAcmSerialDriver::class.java) // Espressif DevKit CDC
            return table
        }

        @JvmStatic
        fun createEspProber(): UsbSerialProber = UsbSerialProber(createEspProbeTable())

        internal fun classifyBridge(usbDevice: UsbDevice, driver: UsbSerialDriver?): BridgeType {
            if (usbDevice.vendorId == ESPRESSIF_VID) return BridgeType.ESPRESSIF_CDC
            return when (driver) {
                is Cp21xxSerialDriver -> BridgeType.CP210X
                is Ch34xSerialDriver -> BridgeType.CH34X
                is FtdiSerialDriver -> BridgeType.FTDI
                is ProlificSerialDriver -> BridgeType.PL2303
                is CdcAcmSerialDriver -> {
                    when (usbDevice.vendorId) {
                        0x1A86 -> BridgeType.CH34X
                        0x303A -> BridgeType.ESPRESSIF_CDC
                        else -> BridgeType.GENERIC_CDC
                    }
                }
                else -> when (usbDevice.vendorId) {
                    0x10C4 -> BridgeType.CP210X
                    0x1A86 -> BridgeType.CH34X
                    0x0403 -> BridgeType.FTDI
                    0x067B -> BridgeType.PL2303
                    else -> BridgeType.UNKNOWN
                }
            }
        }

        internal fun hasCdcSerialInterface(device: UsbDevice): Boolean {
            if (device.interfaceCount <= 0) return false
            var hasCommAcm = false
            var hasCdcData = false
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                if (intf.interfaceClass == UsbConstants.USB_CLASS_COMM &&
                    (intf.interfaceSubclass == CdcAcmSerialDriver.USB_SUBCLASS_ACM || intf.interfaceSubclass == 0)
                ) {
                    hasCommAcm = true
                } else if (intf.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA) {
                    hasCdcData = true
                }
            }
            return hasCommAcm && hasCdcData
        }

        internal fun isPureHidDevice(device: UsbDevice): Boolean {
            if (device.interfaceCount <= 0) return false
            var sawHid = false
            for (i in 0 until device.interfaceCount) {
                val cls = device.getInterface(i).interfaceClass
                if (cls == UsbConstants.USB_CLASS_COMM ||
                    cls == UsbConstants.USB_CLASS_CDC_DATA ||
                    cls == UsbConstants.USB_CLASS_VENDOR_SPEC
                ) {
                    return false
                }
                if (cls == UsbConstants.USB_CLASS_HID) {
                    sawHid = true
                }
            }
            return sawHid
        }

        private fun safeGetProductName(device: UsbDevice): String? = try {
            device.productName
        } catch (_: SecurityException) {
            null
        }

        private fun safeGetManufacturerName(device: UsbDevice): String? = try {
            device.manufacturerName
        } catch (_: SecurityException) {
            null
        }

        private fun safeGetSerialNumber(device: UsbDevice, hasPermission: Boolean): String? {
            if (!hasPermission) return null
            return try {
                device.serialNumber
            } catch (_: SecurityException) {
                null
            }
        }
    }
}
