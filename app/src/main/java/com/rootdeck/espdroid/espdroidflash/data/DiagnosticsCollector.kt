package com.rootdeck.espdroid.espdroidflash.data

import android.app.ActivityManager
import android.app.usage.StorageStatsManager
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import org.json.JSONObject
import java.io.File
import kotlin.math.ceil
import kotlin.math.roundToLong

data class DiagnosticPayload(
    val androidVersion: String,
    val ramRom: String,
    val storage: String,
    val otgAvailable: String,
    val rootAvailable: String
) {
    fun toCompactJsonString(): String {
        val boundedVersion = enforcePayloadByteBudget(
            rawAndroidVersion = androidVersion,
            ramRom = ramRom,
            storage = storage,
            otgAvailable = otgAvailable,
            rootAvailable = rootAvailable
        )
        return buildJson(
            androidVersion = boundedVersion,
            ramRom = ramRom,
            storage = storage,
            otgAvailable = otgAvailable,
            rootAvailable = rootAvailable
        ).toString()
    }

    fun utf8ByteLength(): Int = toCompactJsonString().toByteArray(Charsets.UTF_8).size

    companion object {
        const val MAX_PAYLOAD_BYTES = 150

        const val KEY_ANDROID_VERSION = "AndroidVersion"
        const val KEY_RAM_ROM = "Ram-Rom"
        const val KEY_STORAGE = "Storage"
        const val KEY_OTG_AVAILABLE = "otg_available"
        const val KEY_ROOT_AVAILABLE = "root_available"

        private fun buildJson(
            androidVersion: String,
            ramRom: String,
            storage: String,
            otgAvailable: String,
            rootAvailable: String
        ): JSONObject = JSONObject().apply {
            put(KEY_ANDROID_VERSION, androidVersion)
            put(KEY_RAM_ROM, ramRom)
            put(KEY_STORAGE, storage)
            put(KEY_OTG_AVAILABLE, otgAvailable)
            put(KEY_ROOT_AVAILABLE, rootAvailable)
        }

        private fun enforcePayloadByteBudget(
            rawAndroidVersion: String,
            ramRom: String,
            storage: String,
            otgAvailable: String,
            rootAvailable: String
        ): String {
            var candidate = rawAndroidVersion.trim().ifEmpty { "Android (API ${Build.VERSION.SDK_INT})" }
            while (candidate.length > 4) {
                val serialized = buildJson(
                    androidVersion = candidate,
                    ramRom = ramRom,
                    storage = storage,
                    otgAvailable = otgAvailable,
                    rootAvailable = rootAvailable
                ).toString()
                if (serialized.toByteArray(Charsets.UTF_8).size <= MAX_PAYLOAD_BYTES) {
                    return candidate
                }
                candidate = candidate.dropLast(1)
            }
            return candidate
        }
    }
}

class DiagnosticsCollector(
    private val context: Context,
    private val deviceInfoManager: DeviceInfoManager = DeviceInfoManager(context),
    private val androidVersionProvider: () -> String = { defaultAndroidVersionLabel() },
    private val ramBytesProvider: () -> Long = { defaultReadTotalRamBytes(context) },
    private val storageBytesProvider: () -> Long = { defaultReadTotalStorageBytes(context) },
    private val rootDetector: () -> Boolean = { defaultNonDestructiveRootCheck() }
) {

    fun collect(): DiagnosticPayload {
        val ramLabel = formatRamCapacityLabel(ramBytesProvider())
        val storageLabel = formatStorageCapacityLabel(storageBytesProvider())
        val otg = if (deviceInfoManager.hasUsbOtgHostSupport()) "yes" else "no"
        val rooted = if (rootDetector()) "yes" else "no"
        return DiagnosticPayload(
            androidVersion = androidVersionProvider(),
            ramRom = "$ramLabel-$storageLabel",
            storage = storageLabel,
            otgAvailable = otg,
            rootAvailable = rooted
        )
    }

    companion object {
        private val KNOWN_ROOT_INDICATOR_PATHS = listOf(
            "/system/app/Superuser.apk",
            "/sbin/su",
            "/system/bin/su",
            "/system/xbin/su",
            "/data/local/xbin/su",
            "/data/local/bin/su",
            "/system/sd/xbin/su",
            "/system/bin/failsafe/su",
            "/data/local/su",
            "/su/bin/su",
            "/system/xbin/daemonsu",
            "/sbin/.magisk",
            "/debug_ramdisk/su"
        )

        fun defaultAndroidVersionLabel(): String {
            val release = Build.VERSION.RELEASE.orEmpty().trim().ifBlank { "Unknown" }
            val sdk = Build.VERSION.SDK_INT
            return "Android $release (API $sdk)"
        }

        fun defaultReadTotalRamBytes(context: Context): Long {
            return try {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                    ?: return 0L
                val info = ActivityManager.MemoryInfo()
                am.getMemoryInfo(info)
                info.totalMem.coerceAtLeast(0L)
            } catch (_: Throwable) {
                0L
            }
        }

        fun defaultReadTotalStorageBytes(context: Context): Long {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val managedBytes = runCatching {
                    val ssm = context.getSystemService(StorageStatsManager::class.java)
                    ssm?.getTotalBytes(StorageManager.UUID_DEFAULT) ?: 0L
                }.getOrDefault(0L)
                if (managedBytes > 0L) {
                    return managedBytes
                }
            }
            return try {
                val stat = StatFs(Environment.getDataDirectory().path)
                stat.totalBytes.coerceAtLeast(0L)
            } catch (_: Throwable) {
                0L
            }
        }

        fun formatRamCapacityLabel(totalRamBytes: Long): String {
            if (totalRamBytes <= 0L) return "0GB"
            val gib = totalRamBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
            val gbRoundedUp = ceil(gib).toLong().coerceAtLeast(1L)
            return "${gbRoundedUp}GB"
        }

        fun formatStorageCapacityLabel(totalStorageBytes: Long): String {
            if (totalStorageBytes <= 0L) return "0GB"
            val decimalGb = (totalStorageBytes.toDouble() / 1_000_000_000.0).roundToLong().coerceAtLeast(1L)
            return "${decimalGb}GB"
        }

        /**
         * Strictly non-destructive read-only checks. Never executes `su` or modifies system state.
         */
        fun defaultNonDestructiveRootCheck(
            buildTags: String? = Build.TAGS,
            fileExistsChecker: (String) -> Boolean = { path -> File(path).exists() }
        ): Boolean {
            if (buildTags?.contains("test-keys", ignoreCase = true) == true) {
                return true
            }
            return KNOWN_ROOT_INDICATOR_PATHS.any { path ->
                runCatching { fileExistsChecker(path) }.getOrDefault(false)
            }
        }
    }
}
