package com.esp.flash.util

import com.esp.flash.callbacks.LogListener
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

object ByteUtils {
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    @JvmStatic
    fun toHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    @JvmStatic
    fun putIntLE(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    @JvmStatic
    fun putShortLE(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    @JvmStatic
    fun getIntLE(buf: ByteArray, offset: Int): Int {
        return (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8) or
            ((buf[offset + 2].toInt() and 0xFF) shl 16) or
            ((buf[offset + 3].toInt() and 0xFF) shl 24)
    }

    @JvmStatic
    fun getShortLE(buf: ByteArray, offset: Int): Int {
        return (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8)
    }

    @JvmStatic
    fun espChecksum(data: ByteArray, offset: Int = 0, length: Int = data.size): Int {
        var acc = 0xEF
        for (i in offset until (offset + length)) {
            acc = acc xor (data[i].toInt() and 0xFF)
        }
        return acc and 0xFF
    }
}

object LogRedactor {
    private val CONTENT_URI_REGEX = Regex("content://[^\\s]+")
    private val FILE_URI_REGEX = Regex("file://[^\\s]+")
    private val POSIX_PATH_REGEX = Regex("/(data|storage|mnt|Users|home|tmp|sdcard|var|private)/[^\\s]+")
    private val WIN_PATH_REGEX = Regex("[A-Za-z]:\\\\[^\\s]+")
    private val SERIAL_KV_REGEX = Regex("(?i)\\bserial(?:Number)?\\s*[:=]\\s*([A-Za-z0-9._:-]+)")

    @JvmStatic
    fun redact(message: String, extraSerial: String? = null): String {
        var redacted = message
            .replace(CONTENT_URI_REGEX, "<redacted-uri>")
            .replace(FILE_URI_REGEX, "<redacted-file>")
            .replace(POSIX_PATH_REGEX, "<redacted-path>")
            .replace(WIN_PATH_REGEX, "<redacted-path>")
            .replace(SERIAL_KV_REGEX) { m ->
                val full = m.value
                val serialVal = m.groupValues[1]
                full.replace(serialVal, "<redacted-serial>")
            }
        val cleanSerial = extraSerial?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanSerial != null) {
            redacted = redacted.replace(cleanSerial, "<redacted-serial>")
        }
        return redacted
    }
}

class FlashLogger(private val maxEntries: Int = 1000) {

    enum class Level {
        VERBOSE,
        DEBUG,
        INFO,
        WARN,
        ERROR
    }

    data class LogEntry(
        val timestampMs: Long,
        val level: Level,
        val category: String,
        val message: String,
        val errorCode: String? = null
    ) {
        fun formatLine(): String {
            val fmt = TIME_FORMAT.get() ?: SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
            val ts = fmt.format(Date(timestampMs))
            val code = errorCode?.let { " [$it]" } ?: ""
            return "$ts ${level.name.padEnd(5)} [$category]$code: $message"
        }

        override fun toString(): String = formatLine()

        companion object {
            private val TIME_FORMAT = object : ThreadLocal<SimpleDateFormat>() {
                override fun initialValue(): SimpleDateFormat =
                    SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
            }
        }
    }

    private val entries = ArrayDeque<LogEntry>()
    private val listeners = CopyOnWriteArrayList<LogListener>()
    @Volatile
    var verboseEnabled: Boolean = false

    fun addListener(listener: LogListener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: LogListener) {
        listeners.remove(listener)
    }

    fun log(level: Level, category: String, message: String, errorCode: String? = null) {
        if ((level == Level.VERBOSE || level == Level.DEBUG) && !verboseEnabled) {
            return
        }
        val sanitizedMessage = LogRedactor.redact(message)
        val entry = LogEntry(
            timestampMs = System.currentTimeMillis(),
            level = level,
            category = category,
            message = sanitizedMessage,
            errorCode = errorCode
        )
        synchronized(entries) {
            if (entries.size >= maxEntries) {
                entries.removeFirst()
            }
            entries.addLast(entry)
        }
        listeners.forEach { it.onLog(entry) }
    }

    fun info(category: String, message: String) = log(Level.INFO, category, message)
    fun warn(category: String, message: String) = log(Level.WARN, category, message)
    fun error(category: String, message: String, errorCode: String? = null) =
        log(Level.ERROR, category, message, errorCode)
    fun debug(category: String, message: String) = log(Level.DEBUG, category, message)
    fun verbose(category: String, message: String) = log(Level.VERBOSE, category, message)

    fun snapshot(): List<LogEntry> = synchronized(entries) { entries.toList() }

    fun clear() = synchronized(entries) { entries.clear() }
}
