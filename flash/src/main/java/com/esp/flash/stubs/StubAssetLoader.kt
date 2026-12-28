package com.esp.flash.stubs

import android.content.Context
import android.util.Base64
import com.esp.flash.FlashErrorCode
import com.esp.flash.FlashException
import com.esp.flash.chips.ChipCapabilities
import com.esp.flash.util.ByteUtils
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

data class StubPlugin(
    val name: String,
    val entryAddress: Long,
    val textStart: Long,
    val textBytes: ByteArray,
    val dataStart: Long = 0L,
    val dataBytes: ByteArray = ByteArray(0),
    val extraFields: Map<String, String> = emptyMap()
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StubPlugin) return false
        return name == other.name &&
            entryAddress == other.entryAddress &&
            textStart == other.textStart &&
            dataStart == other.dataStart &&
            extraFields == other.extraFields &&
            textBytes.contentEquals(other.textBytes) &&
            dataBytes.contentEquals(other.dataBytes)
    }

    override fun hashCode(): Int {
        var result = name.hashCode()
        result = 31 * result + entryAddress.hashCode()
        result = 31 * result + textStart.hashCode()
        result = 31 * result + textBytes.contentHashCode()
        result = 31 * result + dataStart.hashCode()
        result = 31 * result + dataBytes.contentHashCode()
        result = 31 * result + extraFields.hashCode()
        return result
    }
}

data class StubUploadSegment(
    val label: String,
    val startAddress: Long,
    val bytes: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StubUploadSegment) return false
        return label == other.label &&
            startAddress == other.startAddress &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = label.hashCode()
        result = 31 * result + startAddress.hashCode()
        result = 31 * result + bytes.contentHashCode()
        return result
    }
}

data class StubUploadPlan(
    val stubFileName: String,
    val entryAddress: Long,
    val segments: List<StubUploadSegment>,
    val appliedPlugins: List<String> = emptyList()
)

data class StubBinary(
    val fileName: String,
    val entryAddress: Long,
    val textStart: Long,
    val textBytes: ByteArray,
    val dataStart: Long,
    val dataBytes: ByteArray,
    val bssStart: Long,
    val sha256Hex: String,
    val pluginStartOffset: Int? = null,
    val pluginStartSlots: Int? = null,
    val plugins: Map<String, StubPlugin> = emptyMap()
) {
    /**
     * Builds an ordered RAM upload plan for the base stub plus any requested v2.0.0 plugins:
     * 1) Patch selected plugin entry handlers into the Function Pointer Table (FPT) inside base .data
     * 2) Append zero-filled BSS alignment/gap + each selected plugin's .data payload
     * 3) Emit ordered upload segments: base .text -> selected plugin .text(s) -> combined .data/FPT/BSS
     */
    @Throws(FlashException::class)
    fun prepareUploadPlan(selectedPluginNames: List<String> = emptyList()): StubUploadPlan {
        val requested = selectedPluginNames.map { it.trim() }
        if (requested.any { it.isEmpty() } || requested.toSet().size != requested.size) {
            throw FlashException(
                FlashErrorCode.STUB_UPLOAD_FAILED,
                "Stub '$fileName' received invalid or duplicate plugin selection."
            )
        }

        val segments = mutableListOf<StubUploadSegment>()
        segments += StubUploadSegment(
            label = "base.text",
            startAddress = textStart,
            bytes = textBytes
        )

        val finalDataBytes: ByteArray = if (requested.isEmpty()) {
            dataBytes
        } else {
            val fptOffset = pluginStartOffset
                ?: throw FlashException(
                    FlashErrorCode.STUB_UPLOAD_FAILED,
                    "Stub '$fileName' does not declare plugin_start_offset for requested plugins $requested."
                )
            val fptSlots = pluginStartSlots
                ?: throw FlashException(
                    FlashErrorCode.STUB_UPLOAD_FAILED,
                    "Stub '$fileName' does not declare plugin_start_slots for requested plugins $requested."
                )
            if (requested.size > fptSlots) {
                throw FlashException(
                    FlashErrorCode.STUB_UPLOAD_FAILED,
                    "Stub '$fileName' exposes $fptSlots plugin slot(s), cannot load ${requested.size} plugins."
                )
            }
            if (dataBytes.isEmpty() || dataStart <= 0L) {
                throw FlashException(
                    FlashErrorCode.STUB_UPLOAD_FAILED,
                    "Stub '$fileName' has no base data segment to host Function Pointer Table."
                )
            }
            val requiredFptEnd = try {
                Math.addExact(fptOffset, Math.multiplyExact(requested.size, 4))
            } catch (e: ArithmeticException) {
                throw FlashException(
                    FlashErrorCode.STUB_UPLOAD_FAILED,
                    "Stub '$fileName' plugin FPT offset overflowed.",
                    e
                )
            }
            if (fptOffset < 0 || requiredFptEnd > dataBytes.size) {
                throw FlashException(
                    FlashErrorCode.STUB_UPLOAD_FAILED,
                    "Stub '$fileName' FPT slice [$fptOffset..$requiredFptEnd) exceeds base data size (${dataBytes.size})."
                )
            }

            val selectedPlugins = requested.map { pluginName ->
                plugins[pluginName] ?: throw FlashException(
                    FlashErrorCode.STUB_UPLOAD_FAILED,
                    "Stub '$fileName' does not bundle requested plugin '$pluginName'."
                )
            }

            // Patch FPT slots in base .data with 32-bit little-endian handler entry points
            val patchedBaseData = dataBytes.copyOf()
            selectedPlugins.forEachIndexed { slotIdx, plugin ->
                ByteUtils.putIntLE(patchedBaseData, fptOffset + slotIdx * 4, plugin.entryAddress.toInt())
                segments += StubUploadSegment(
                    label = "plugin.${plugin.name}.text",
                    startAddress = plugin.textStart,
                    bytes = plugin.textBytes
                )
            }

            // Assemble combined data buffer: patched base .data + zero-filled BSS gaps + plugin .data
            val combinedOut = ByteArrayOutputStream(patchedBaseData.size + 256)
            combinedOut.write(patchedBaseData)
            var cursorAddress = checkedAddressEnd(dataStart, patchedBaseData.size, fileName, "base.data")

            val dataOrderedPlugins = selectedPlugins
                .filter { it.dataBytes.isNotEmpty() }
                .sortedBy { it.dataStart }

            for (plugin in dataOrderedPlugins) {
                if (plugin.dataStart <= 0L) {
                    throw FlashException(
                        FlashErrorCode.STUB_UPLOAD_FAILED,
                        "Plugin '${plugin.name}' in '$fileName' has data payload without data_start."
                    )
                }
                val bssGap = try {
                    Math.subtractExact(plugin.dataStart, cursorAddress)
                } catch (e: ArithmeticException) {
                    throw FlashException(
                        FlashErrorCode.STUB_UPLOAD_FAILED,
                        "BSS gap calculation overflowed for plugin '${plugin.name}'.",
                        e
                    )
                }
                if (bssGap < 0L || bssGap > MAX_PLUGIN_BSS_GAP_BYTES) {
                    throw FlashException(
                        FlashErrorCode.STUB_UPLOAD_FAILED,
                        "Plugin '${plugin.name}' data_start 0x${plugin.dataStart.toString(16)} has invalid BSS gap ($bssGap bytes) after 0x${cursorAddress.toString(16)}."
                    )
                }
                if (bssGap > 0L) {
                    combinedOut.write(ByteArray(bssGap.toInt()))
                }
                combinedOut.write(plugin.dataBytes)
                cursorAddress = checkedAddressEnd(plugin.dataStart, plugin.dataBytes.size, fileName, "plugin.${plugin.name}.data")
            }
            combinedOut.toByteArray()
        }

        if (finalDataBytes.isNotEmpty()) {
            segments += StubUploadSegment(
                label = if (requested.isEmpty()) "base.data" else "base.data+fpt+bss",
                startAddress = dataStart,
                bytes = finalDataBytes
            )
        }

        validateSegmentsNoOverlap(fileName, segments)
        return StubUploadPlan(
            stubFileName = fileName,
            entryAddress = entryAddress,
            segments = segments,
            appliedPlugins = requested
        )
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StubBinary) return false
        return fileName == other.fileName &&
            entryAddress == other.entryAddress &&
            textStart == other.textStart &&
            dataStart == other.dataStart &&
            bssStart == other.bssStart &&
            sha256Hex == other.sha256Hex &&
            pluginStartOffset == other.pluginStartOffset &&
            pluginStartSlots == other.pluginStartSlots &&
            plugins == other.plugins &&
            textBytes.contentEquals(other.textBytes) &&
            dataBytes.contentEquals(other.dataBytes)
    }

    override fun hashCode(): Int {
        var result = fileName.hashCode()
        result = 31 * result + entryAddress.hashCode()
        result = 31 * result + textStart.hashCode()
        result = 31 * result + textBytes.contentHashCode()
        result = 31 * result + dataStart.hashCode()
        result = 31 * result + dataBytes.contentHashCode()
        result = 31 * result + bssStart.hashCode()
        result = 31 * result + sha256Hex.hashCode()
        result = 31 * result + (pluginStartOffset ?: 0)
        result = 31 * result + (pluginStartSlots ?: 0)
        result = 31 * result + plugins.hashCode()
        return result
    }

    companion object {
        private const val MAX_PLUGIN_BSS_GAP_BYTES = 256L * 1024L

        private fun checkedAddressEnd(start: Long, size: Int, fileName: String, label: String): Long {
            if (start <= 0L || start > 0xFFFFFFFFL || size <= 0) {
                throw FlashException(
                    FlashErrorCode.STUB_UPLOAD_FAILED,
                    "Stub '$fileName' segment '$label' has invalid bounds (start=0x${start.toString(16)}, len=$size)."
                )
            }
            val end = try {
                Math.addExact(start, size.toLong())
            } catch (e: ArithmeticException) {
                throw FlashException(
                    FlashErrorCode.STUB_UPLOAD_FAILED,
                    "Stub '$fileName' segment '$label' end address overflowed.",
                    e
                )
            }
            if (end > 0x1_0000_0000L) {
                throw FlashException(
                    FlashErrorCode.STUB_UPLOAD_FAILED,
                    "Stub '$fileName' segment '$label' exceeds 32-bit address space."
                )
            }
            return end
        }

        private fun validateSegmentsNoOverlap(fileName: String, segments: List<StubUploadSegment>) {
            val ranges = segments.map { seg ->
                val end = checkedAddressEnd(seg.startAddress, seg.bytes.size, fileName, seg.label)
                Triple(seg.label, seg.startAddress, end)
            }.sortedBy { it.second }
            for (i in 0 until ranges.lastIndex) {
                val cur = ranges[i]
                val next = ranges[i + 1]
                if (cur.third > next.second) {
                    throw FlashException(
                        FlashErrorCode.STUB_UPLOAD_FAILED,
                        "Stub '$fileName' segment '${cur.first}' [0x${cur.second.toString(16)}..0x${cur.third.toString(16)}) overlaps '${next.first}' [0x${next.second.toString(16)}..0x${next.third.toString(16)})."
                    )
                }
            }
        }
    }
}

class StubAssetLoader(private val context: Context) {

    @Volatile
    private var manifestCache: Map<String, String>? = null

    fun resolveStubFileName(
        capabilities: ChipCapabilities,
        chipRevision: Int,
        isRevisionKnown: Boolean
    ): String? {
        if (!capabilities.isSupportedByEngine) return null
        // Upstream rule: ESP32-C2 rev 0 stub is disabled — must execute in ROM_ONLY mode
        if (capabilities.chipName == "ESP32-C2" && isRevisionKnown && chipRevision == 0) {
            return null
        }
        // Upstream rule: ESP32-P4 < rev 3.00 (ECO5) uses esp32p4-rev1.json, >= rev 3.00 uses esp32p4.json.
        // Require a validated chip revision before choosing between mutually incompatible P4 RAM layouts.
        if (capabilities.chipName == "ESP32-P4") {
            if (!isRevisionKnown || chipRevision < 0) {
                return null
            }
            return if (chipRevision < 300) {
                "esp32p4-rev1.json"
            } else {
                "esp32p4.json"
            }
        }
        return capabilities.stubFileName
    }

    @Throws(FlashException::class)
    fun loadStub(fileName: String): StubBinary {
        val manifest = loadManifest()
        val expectedSha = manifest[fileName]
            ?: throw FlashException(
                FlashErrorCode.STUB_UPLOAD_FAILED,
                "Stub asset '$fileName' is missing from verified stub_manifest.json."
            )

        val assetPath = "stubs/$fileName"
        val rawBytes = try {
            context.assets.open(assetPath).use { readAllBounded(it, MAX_STUB_JSON_BYTES) }
        } catch (e: FlashException) {
            throw e
        } catch (e: Exception) {
            throw FlashException(
                FlashErrorCode.STUB_UPLOAD_FAILED,
                "Unable to open bundled stub '$assetPath'.",
                e
            )
        }

        val actualSha = ByteUtils.toHex(MessageDigest.getInstance("SHA-256").digest(rawBytes))
        if (!actualSha.equals(expectedSha, ignoreCase = true)) {
            throw FlashException(
                FlashErrorCode.STUB_UPLOAD_FAILED,
                "Stub integrity check failed for '$fileName': expected SHA-256 $expectedSha, got $actualSha."
            )
        }

        return parseAndValidateStubJson(fileName, String(rawBytes, StandardCharsets.UTF_8), actualSha)
    }

    private fun loadManifest(): Map<String, String> {
        manifestCache?.let { return it }
        synchronized(this) {
            manifestCache?.let { return it }
            val raw = try {
                context.assets.open("stubs/stub_manifest.json").use {
                    readAllBounded(it, MAX_STUB_JSON_BYTES)
                }
            } catch (e: Exception) {
                throw FlashException(
                    FlashErrorCode.STUB_UPLOAD_FAILED,
                    "Unable to read stubs/stub_manifest.json.",
                    e
                )
            }
            val parsed = parseManifestJson(String(raw, StandardCharsets.UTF_8))
            manifestCache = parsed
            return parsed
        }
    }

    companion object {
        private const val MAX_STUB_JSON_BYTES = 512 * 1024

        internal fun parseManifestJson(jsonText: String): Map<String, String> {
            return try {
                val root = JSONObject(jsonText)
                val filesObj = root.optJSONObject("stubs") ?: root.getJSONObject("files")
                buildMap {
                    val keys = filesObj.keys()
                    while (keys.hasNext()) {
                        val name = keys.next()
                        val entry = filesObj.getJSONObject(name)
                        val sha = entry.getString("sha256").trim()
                        if (sha.length != 64 || !sha.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                            throw IllegalArgumentException("Invalid sha256 digest for stub '$name'.")
                        }
                        put(name, sha)
                    }
                }
            } catch (e: FlashException) {
                throw e
            } catch (e: Exception) {
                throw FlashException(
                    FlashErrorCode.STUB_UPLOAD_FAILED,
                    "Malformed stubs/stub_manifest.json: ${e.message}",
                    e
                )
            }
        }

        internal fun parseAndValidateStubJson(
            fileName: String,
            jsonText: String,
            sha256Hex: String
        ): StubBinary {
            return try {
                val obj = JSONObject(jsonText)
                val entryAddress = readStrictUInt32(obj, "entry", fileName)
                val textStart = readStrictUInt32(obj, "text_start", fileName)
                val textB64 = readStrictNonBlankString(obj, "text", fileName)
                if (entryAddress <= 0L || textStart <= 0L) {
                    throw FlashException(
                        FlashErrorCode.STUB_UPLOAD_FAILED,
                        "Stub '$fileName' has invalid entry/text_start metadata."
                    )
                }
                val textBytes = decodeBase64(textB64)
                if (textBytes.isEmpty()) {
                    throw FlashException(
                        FlashErrorCode.STUB_UPLOAD_FAILED,
                        "Stub '$fileName' decoded to zero-byte text segment."
                    )
                }

                val dataB64 = if (obj.has("data") && !obj.isNull("data")) {
                    readStrictStringOrFail(obj, "data", fileName)
                } else {
                    ""
                }
                val dataBytes = if (dataB64.isNotBlank()) decodeBase64(dataB64) else ByteArray(0)
                val dataStart = if (obj.has("data_start") && !obj.isNull("data_start")) {
                    readStrictUInt32(obj, "data_start", fileName)
                } else {
                    0L
                }
                if (dataBytes.isNotEmpty() && dataStart <= 0L) {
                    throw FlashException(
                        FlashErrorCode.STUB_UPLOAD_FAILED,
                        "Stub '$fileName' contains data payload without a valid data_start address."
                    )
                }
                if (dataBytes.isEmpty() && dataStart > 0L) {
                    throw FlashException(
                        FlashErrorCode.STUB_UPLOAD_FAILED,
                        "Stub '$fileName' declares data_start without a data payload."
                    )
                }
                val bssStart = if (obj.has("bss_start") && !obj.isNull("bss_start")) {
                    readStrictUInt32(obj, "bss_start", fileName)
                } else {
                    0L
                }

                val pluginStartOffset: Int? = if (obj.has("plugin_start_offset") && !obj.isNull("plugin_start_offset")) {
                    val v = readStrictInt(obj, "plugin_start_offset", fileName)
                    if (v < 0 || v % 4 != 0) {
                        throw FlashException(
                            FlashErrorCode.STUB_UPLOAD_FAILED,
                            "Stub '$fileName' has invalid plugin_start_offset ($v)."
                        )
                    }
                    v
                } else {
                    null
                }

                val pluginStartSlots: Int? = if (obj.has("plugin_start_slots") && !obj.isNull("plugin_start_slots")) {
                    val v = readStrictInt(obj, "plugin_start_slots", fileName)
                    if (v <= 0) {
                        throw FlashException(
                            FlashErrorCode.STUB_UPLOAD_FAILED,
                            "Stub '$fileName' has invalid plugin_start_slots ($v)."
                        )
                    }
                    v
                } else {
                    null
                }

                val parsedPlugins: Map<String, StubPlugin> = if (obj.has("plugins")) {
                    if (obj.isNull("plugins")) {
                        throw FlashException(
                            FlashErrorCode.STUB_UPLOAD_FAILED,
                            "Stub '$fileName' has null plugins metadata."
                        )
                    }
                    val pluginsObj = obj.optJSONObject("plugins")
                        ?: throw FlashException(
                            FlashErrorCode.STUB_UPLOAD_FAILED,
                            "Stub '$fileName' plugins field must be a JSON object."
                        )
                    parsePluginsObject(fileName, pluginsObj)
                } else {
                    emptyMap()
                }

                if (parsedPlugins.isNotEmpty()) {
                    if (pluginStartOffset == null || pluginStartSlots == null) {
                        throw FlashException(
                            FlashErrorCode.STUB_UPLOAD_FAILED,
                            "Stub '$fileName' defines plugins without required plugin_start_offset/plugin_start_slots."
                        )
                    }
                    val fptEnd = try {
                        Math.addExact(pluginStartOffset, Math.multiplyExact(pluginStartSlots, 4))
                    } catch (e: ArithmeticException) {
                        throw FlashException(
                            FlashErrorCode.STUB_UPLOAD_FAILED,
                            "Stub '$fileName' plugin FPT table bounds overflowed.",
                            e
                        )
                    }
                    if (dataBytes.isEmpty() || fptEnd > dataBytes.size) {
                        throw FlashException(
                            FlashErrorCode.STUB_UPLOAD_FAILED,
                            "Stub '$fileName' plugin FPT [$pluginStartOffset..$fptEnd) exceeds base data (${dataBytes.size} bytes)."
                        )
                    }
                    val baseDataEnd = dataStart + dataBytes.size.toLong()
                    for (plugin in parsedPlugins.values) {
                        if (plugin.dataBytes.isNotEmpty() && plugin.dataStart < baseDataEnd) {
                            throw FlashException(
                                FlashErrorCode.STUB_UPLOAD_FAILED,
                                "Plugin '${plugin.name}' in '$fileName' overlaps base .data (plugin data_start=0x${plugin.dataStart.toString(16)} < 0x${baseDataEnd.toString(16)})."
                            )
                        }
                    }
                }

                val stub = StubBinary(
                    fileName = fileName,
                    entryAddress = entryAddress,
                    textStart = textStart,
                    textBytes = textBytes,
                    dataStart = dataStart,
                    dataBytes = dataBytes,
                    bssStart = bssStart,
                    sha256Hex = sha256Hex,
                    pluginStartOffset = pluginStartOffset,
                    pluginStartSlots = pluginStartSlots,
                    plugins = parsedPlugins
                )
                // Validate base segment ranges immediately on parse
                stub.prepareUploadPlan(emptyList())
                stub
            } catch (e: FlashException) {
                throw e
            } catch (e: Exception) {
                throw FlashException(
                    FlashErrorCode.STUB_UPLOAD_FAILED,
                    "Failed to parse stub JSON '$fileName': ${e.message}",
                    e
                )
            }
        }

        private fun parsePluginsObject(fileName: String, pluginsObj: JSONObject): Map<String, StubPlugin> {
            val out = LinkedHashMap<String, StubPlugin>()
            val keys = pluginsObj.keys()
            while (keys.hasNext()) {
                val rawName = keys.next()
                val name = rawName.trim()
                if (name.isEmpty()) {
                    throw FlashException(
                        FlashErrorCode.STUB_UPLOAD_FAILED,
                        "Stub '$fileName' contains blank plugin name."
                    )
                }
                val pluginObj = pluginsObj.optJSONObject(rawName)
                    ?: throw FlashException(
                        FlashErrorCode.STUB_UPLOAD_FAILED,
                        "Plugin '$name' in stub '$fileName' must be a JSON object."
                    )

                val entryAddress = readStrictUInt32(pluginObj, "entry", "$fileName:$name")
                val textStart = readStrictUInt32(pluginObj, "text_start", "$fileName:$name")
                val textB64 = readStrictNonBlankString(pluginObj, "text", "$fileName:$name")
                if (entryAddress <= 0L || textStart <= 0L) {
                    throw FlashException(
                        FlashErrorCode.STUB_UPLOAD_FAILED,
                        "Plugin '$name' in '$fileName' has invalid entry/text_start."
                    )
                }
                val textBytes = decodeBase64(textB64)
                if (textBytes.isEmpty()) {
                    throw FlashException(
                        FlashErrorCode.STUB_UPLOAD_FAILED,
                        "Plugin '$name' in '$fileName' decoded to zero-byte text segment."
                    )
                }

                val hasDataField = pluginObj.has("data") && !pluginObj.isNull("data")
                val pDataB64 = if (hasDataField) {
                    readStrictStringOrFail(pluginObj, "data", "$fileName:$name")
                } else {
                    ""
                }
                val pDataBytes = if (pDataB64.isNotBlank()) decodeBase64(pDataB64) else ByteArray(0)
                val pDataStart = if (pluginObj.has("data_start") && !pluginObj.isNull("data_start")) {
                    readStrictUInt32(pluginObj, "data_start", "$fileName:$name")
                } else {
                    0L
                }
                if (pDataBytes.isNotEmpty() && pDataStart <= 0L) {
                    throw FlashException(
                        FlashErrorCode.STUB_UPLOAD_FAILED,
                        "Plugin '$name' in '$fileName' has data without a valid data_start."
                    )
                }
                if (pDataBytes.isEmpty() && pDataStart > 0L) {
                    throw FlashException(
                        FlashErrorCode.STUB_UPLOAD_FAILED,
                        "Plugin '$name' in '$fileName' has data_start without a data payload."
                    )
                }

                val knownKeys = setOf("entry", "text", "text_start", "data", "data_start")
                val extras = LinkedHashMap<String, String>()
                val pKeys = pluginObj.keys()
                while (pKeys.hasNext()) {
                    val k = pKeys.next()
                    if (k !in knownKeys) {
                        extras[k] = pluginObj.opt(k)?.toString() ?: "null"
                    }
                }

                out[name] = StubPlugin(
                    name = name,
                    entryAddress = entryAddress,
                    textStart = textStart,
                    textBytes = textBytes,
                    dataStart = pDataStart,
                    dataBytes = pDataBytes,
                    extraFields = extras
                )
            }
            return out
        }

        private fun readStrictUInt32(obj: JSONObject, key: String, scope: String): Long {
            if (!obj.has(key) || obj.isNull(key)) {
                throw FlashException(
                    FlashErrorCode.STUB_UPLOAD_FAILED,
                    "Stub '$scope' missing required numeric field '$key'."
                )
            }
            val raw = obj.get(key)
            if (raw !is Number) {
                throw FlashException(
                    FlashErrorCode.STUB_UPLOAD_FAILED,
                    "Stub '$scope' field '$key' must be an integer, got ${raw::class.java.simpleName}."
                )
            }
            if (raw is Double || raw is Float) {
                throw FlashException(
                    FlashErrorCode.STUB_UPLOAD_FAILED,
                    "Stub '$scope' field '$key' must be an exact integer."
                )
            }
            val value = raw.toLong()
            if (value < 0L || value > 0xFFFFFFFFL) {
                throw FlashException(
                    FlashErrorCode.STUB_UPLOAD_FAILED,
                    "Stub '$scope' field '$key' ($value) out of 32-bit unsigned address range."
                )
            }
            return value
        }

        private fun readStrictInt(obj: JSONObject, key: String, scope: String): Int {
            val v = readStrictUInt32(obj, key, scope)
            if (v > Int.MAX_VALUE.toLong()) {
                throw FlashException(
                    FlashErrorCode.STUB_UPLOAD_FAILED,
                    "Stub '$scope' field '$key' ($v) overflows Int."
                )
            }
            return v.toInt()
        }

        private fun readStrictStringOrFail(obj: JSONObject, key: String, scope: String): String {
            val raw = obj.get(key)
            if (raw !is String) {
                throw FlashException(
                    FlashErrorCode.STUB_UPLOAD_FAILED,
                    "Stub '$scope' field '$key' must be a string."
                )
            }
            return raw
        }

        private fun readStrictNonBlankString(obj: JSONObject, key: String, scope: String): String {
            if (!obj.has(key) || obj.isNull(key)) {
                throw FlashException(
                    FlashErrorCode.STUB_UPLOAD_FAILED,
                    "Stub '$scope' missing required string field '$key'."
                )
            }
            val value = readStrictStringOrFail(obj, key, scope)
            if (value.isBlank()) {
                throw FlashException(
                    FlashErrorCode.STUB_UPLOAD_FAILED,
                    "Stub '$scope' field '$key' must not be blank."
                )
            }
            return value
        }

        private fun decodeBase64(b64: String): ByteArray {
            return try {
                Base64.decode(b64, Base64.DEFAULT)
            } catch (_: Throwable) {
                decodeBase64PureJvm(b64)
            }
        }

        private fun decodeBase64PureJvm(input: String): ByteArray {
            val out = ByteArrayOutputStream((input.length * 3) / 4 + 4)
            var buffer = 0
            var bits = 0
            for (ch in input) {
                val code = ch.code
                val value = when (code) {
                    in 'A'.code..'Z'.code -> code - 'A'.code
                    in 'a'.code..'z'.code -> code - 'a'.code + 26
                    in '0'.code..'9'.code -> code - '0'.code + 52
                    '+'.code, '-'.code -> 62
                    '/'.code, '_'.code -> 63
                    '='.code -> break
                    in 0..32 -> continue
                    else -> throw IllegalArgumentException("Invalid Base64 character: '$ch'")
                }
                buffer = (buffer shl 6) or value
                bits += 6
                if (bits >= 8) {
                    bits -= 8
                    out.write((buffer ushr bits) and 0xFF)
                }
            }
            return out.toByteArray()
        }

        private fun readAllBounded(input: InputStream, maxBytes: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) {
                    throw FlashException(
                        FlashErrorCode.STUB_UPLOAD_FAILED,
                        "Stub asset exceeds safe size cap ($maxBytes bytes)."
                    )
                }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }
}
