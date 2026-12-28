package com.rootdeck.espdroid.espdroidflash.data

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

class DeviceInfoManager(
    private val context: Context,
    private val targetDir: File = context.filesDir,
    private val hostCapabilityChecker: () -> Boolean = { defaultCheckUsbOtgHost(context) }
) {

    data class DeviceInfoSnapshot(
        val manufacturer: String,
        val model: String,
        val androidLevel: String,
        val otgAccess: Boolean
    )

    val outputFile: File
        get() = File(targetDir, DEVICE_INFO_FILE_NAME)

    fun hasUsbOtgHostSupport(): Boolean = hostCapabilityChecker()

    fun collectDeviceInfoSnapshot(): DeviceInfoSnapshot {
        val manufacturer = Build.MANUFACTURER.orEmpty().trim().ifBlank { "Unknown" }
        val model = Build.MODEL.orEmpty().trim().ifBlank { "Unknown" }
        val release = Build.VERSION.RELEASE.orEmpty().trim().ifBlank { "Unknown" }
        val sdkInt = Build.VERSION.SDK_INT
        return DeviceInfoSnapshot(
            manufacturer = manufacturer,
            model = model,
            androidLevel = "Android $release (API $sdkInt)",
            otgAccess = hasUsbOtgHostSupport()
        )
    }

    fun writeDeviceInfoJson(): Result<File> {
        val snapshot = collectDeviceInfoSnapshot()
        if (!snapshot.otgAccess) {
            return Result.failure(
                IllegalStateException("USB OTG Host is unavailable; device_info.json not written.")
            )
        }
        return try {
            targetDir.mkdirs()
            val target = outputFile
            if (!TempFileManager.isInsideDirectory(target, targetDir)) {
                throw SecurityException("device_info.json target escaped app-private directory.")
            }
            val json = JSONObject().apply {
                put("manufacturer", snapshot.manufacturer)
                put("model", snapshot.model)
                put("android_level", snapshot.androidLevel)
                put("otg_access", true)
            }
            val tmp = File(targetDir, "$DEVICE_INFO_FILE_NAME.${UUID.randomUUID()}.tmp")
            if (!TempFileManager.isInsideDirectory(tmp, targetDir)) {
                throw SecurityException("Temporary device_info file escaped app-private directory.")
            }
            var moved = false
            try {
                FileOutputStream(tmp).use { fos ->
                    fos.write((json.toString(2) + "\n").toByteArray(Charsets.UTF_8))
                    fos.flush()
                    try {
                        fos.fd.sync()
                    } catch (_: IOException) {
                    }
                }
                TempFileManager.atomicMoveFile(tmp, target)
                moved = true
            } finally {
                if (!moved && tmp.exists()) {
                    tmp.delete()
                }
            }
            Result.success(target)
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    companion object {
        const val DEVICE_INFO_FILE_NAME = "device_info.json"

        fun defaultCheckUsbOtgHost(context: Context): Boolean {
            return try {
                val hasFeature = context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)
                val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
                hasFeature && usbManager != null
            } catch (_: Throwable) {
                false
            }
        }
    }
}
