package com.rootdeck.espdroid.espdroidflash.data

import android.content.Context
import android.os.Build
import android.os.StatFs
import androidx.annotation.RequiresApi
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class TempFileManager(private val context: Context) {

    private val workDir: File
        get() = File(context.cacheDir, "esp_flash_temp").apply { mkdirs() }

    private val sharedLogsDir: File
        get() = File(context.cacheDir, "shared_logs").apply { mkdirs() }

    fun getTempWorkspaceDir(): File = workDir

    fun createSafeTempFile(prefix: String, suffix: String): File {
        val cleanPrefix = prefix.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "esp_" }
        val cleanSuffix = suffix.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { ".tmp" }
        val file = File.createTempFile(cleanPrefix, cleanSuffix, workDir)
        if (!isInsideDirectory(file, workDir)) {
            file.delete()
            throw SecurityException("Temp file escaped workspace containment.")
        }
        return file
    }

    fun getAvailableCacheBytesOrNull(): Long? {
        return try {
            val stat = StatFs(context.cacheDir.absolutePath)
            stat.availableBytes.takeIf { it >= 0L }
        } catch (_: Throwable) {
            null
        }
    }

    fun getAvailableCacheBytes(): Long = getAvailableCacheBytesOrNull() ?: -1L

    fun hasSufficientSpaceForTransfer(
        totalTransferBytes: Long,
        headerPatchEnabled: Boolean = true,
        compressionEnabled: Boolean = true
    ): Boolean {
        val required = requiredBufferBytes(
            totalTransferBytes = totalTransferBytes,
            headerPatchEnabled = headerPatchEnabled,
            compressionEnabled = compressionEnabled
        ) ?: return false
        val available = getAvailableCacheBytesOrNull() ?: return false
        return available >= required
    }

    fun getCacheBytesUsed(): Long {
        var total = 0L
        total += directoryBytes(workDir)
        context.cacheDir.listFiles()?.forEach { file ->
            if (file.isFile && (file.name.startsWith("esp_") || file.name.endsWith(".tmp"))) {
                total += file.length()
            }
        }
        return total
    }

    fun getSharedLogsBytesUsed(): Long = directoryBytes(sharedLogsDir)

    fun purgeStaleTempFiles(maxLogAgeMs: Long = 24L * 60L * 60L * 1000L): Int {
        var deleted = purgeTransferTempCache()
        val now = System.currentTimeMillis()
        sharedLogsDir.listFiles()?.forEach { logFile ->
            if (logFile.isFile && (now - logFile.lastModified() > maxLogAgeMs)) {
                if (logFile.delete()) {
                    deleted++
                }
            }
        }
        return deleted
    }

    fun purgeTransferTempCache(): Int {
        var deleted = 0
        deleted += purgeDirectory(workDir)
        context.cacheDir.listFiles()?.forEach { file ->
            if (file.isFile && (file.name.startsWith("esp_") || file.name.endsWith(".tmp"))) {
                if (file.delete()) {
                    deleted++
                }
            }
        }
        return deleted
    }

    /**
     * Clears only transfer buffers and orphaned temporary artifacts; keeps [sharedLogsDir],
     * DataStore settings, and unrelated app cache directories intact.
     */
    fun purgeAllCache(): Int = purgeTransferTempCache()

    fun purgeSharedLogs(): Int = purgeDirectory(sharedLogsDir)

    fun writeLogBundleFile(fileName: String, content: String): File {
        val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val outFile = File(sharedLogsDir, safeName)
        if (!isInsideDirectory(outFile, sharedLogsDir)) {
            throw SecurityException("Invalid log output path")
        }
        outFile.writeText(content, Charsets.UTF_8)
        return outFile
    }

    private fun directoryBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        var sum = 0L
        dir.listFiles()?.forEach { child ->
            sum += if (child.isDirectory) directoryBytes(child) else child.length()
        }
        return sum
    }

    private fun purgeDirectory(dir: File): Int {
        if (!dir.exists()) return 0
        var count = 0
        dir.listFiles()?.forEach { child ->
            if (child.isDirectory) {
                count += purgeDirectory(child)
            }
            if (child.delete()) {
                count++
            }
        }
        return count
    }

    companion object {
        const val CONSERVATIVE_HEADROOM_BYTES = 512L * 1024L
        const val MIN_SAFETY_HEADROOM_BYTES = CONSERVATIVE_HEADROOM_BYTES

        fun requiredBufferBytes(
            totalTransferBytes: Long,
            headerPatchEnabled: Boolean = true,
            compressionEnabled: Boolean = true
        ): Long? {
            if (totalTransferBytes < 0L) return null
            return try {
                val peakPayload = if (headerPatchEnabled && compressionEnabled) {
                    Math.multiplyExact(totalTransferBytes, 2L)
                } else {
                    totalTransferBytes
                }
                Math.addExact(peakPayload, CONSERVATIVE_HEADROOM_BYTES)
            } catch (_: ArithmeticException) {
                null
            }
        }

        fun isInsideDirectory(candidateFile: File, rootDir: File): Boolean {
            val candidate = candidateFile.canonicalFile
            val root = rootDir.canonicalFile
            var cursor: File? = candidate
            while (cursor != null) {
                if (cursor == root) return true
                cursor = cursor.parentFile
            }
            return false
        }

        fun atomicMoveFile(source: File, target: File) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                atomicMoveApi26(source, target)
            } else {
                if (!source.renameTo(target)) {
                    throw IOException("Failed atomic rename from ${source.name} to ${target.name}")
                }
            }
        }

        @RequiresApi(Build.VERSION_CODES.O)
        private fun atomicMoveApi26(source: File, target: File) {
            val srcPath = source.toPath()
            val dstPath = target.toPath()
            try {
                Files.move(srcPath, dstPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(srcPath, dstPath, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}
