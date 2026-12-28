package com.esp.flash.chips

import java.util.Locale

data class SpiRegisterLayout(
    val spiRegBase: Long,
    val cmdOffset: Long = 0x00,
    val usrOffset: Long = 0x18,
    val usr1Offset: Long = 0x1C,
    val usr2Offset: Long = 0x20,
    val mosiDlenOffset: Long = 0x24,
    val misoDlenOffset: Long = 0x28,
    val w0Offset: Long = 0x58,
    val hasDlenRegisters: Boolean = true
) {
    val cmd: Long get() = spiRegBase + cmdOffset
    val usr: Long get() = spiRegBase + usrOffset
    val usr1: Long get() = spiRegBase + usr1Offset
    val usr2: Long get() = spiRegBase + usr2Offset
    val mosiDlen: Long get() = spiRegBase + mosiDlenOffset
    val misoDlen: Long get() = spiRegBase + misoDlenOffset
    val w0: Long get() = spiRegBase + w0Offset
}

data class ChipCapabilities(
    val chipName: String,
    val aliases: List<String> = emptyList(),
    val architecture: String,
    val imageChipId: Int,
    val securityChipId: Int,
    val magicValues: List<Long>,
    val spiRegisters: SpiRegisterLayout,
    val efuseBase: Long,
    val macEfuseOffset: Long,
    val bootloaderFlashOffset: Int,
    val defaultPartitionTableOffset: Int = 0x8000,
    val reservedLowAddressEnd: Long = 0L,
    val encryptionInBeginFlashCmd: Boolean = true,
    val supportsGetSecurityInfo: Boolean = true,
    val supportsChangeBaud: Boolean = true,
    val stubFileName: String?,
    val isPreviewTarget: Boolean = false,
    val isSupportedByEngine: Boolean = true,
    val unsupportedReason: String? = null,
    val unverifiedPreviewNotes: String? = null
)

data class ChipInfo(
    val chipName: String,
    val architecture: String,
    val chipId: Int,
    val chipRevision: Int,
    val isChipRevisionKnown: Boolean,
    val capabilities: ChipCapabilities,
    val detectedFlashSizeBytes: Long,
    val isFlashSizeReliable: Boolean,
    val macAddress: String? = null,
    val isSecureBootEnabled: Boolean = false,
    val isFlashEncryptionEnabled: Boolean = false,
    val isSecureDownloadModeEnabled: Boolean = false,
    val detectionSource: String = "GET_SECURITY_INFO",
    val isPartitionTableErased: Boolean? = null
) {
    override fun toString(): String {
        val rev = if (isChipRevisionKnown) "rev ${chipRevision / 100}.${chipRevision % 100}" else "rev unknown"
        val flash = if (isFlashSizeReliable) "${detectedFlashSizeBytes / (1024 * 1024)}MB" else "flash unprobed"
        return "$chipName ($architecture, $rev, $flash, via $detectionSource)"
    }
}

class ChipRegistry private constructor(
    private val chips: List<ChipCapabilities>
) {
    val allRegisteredChips: List<ChipCapabilities>
        get() = chips

    private val byCanonicalName: Map<String, ChipCapabilities> = buildMap {
        for (chip in chips) {
            put(normalizeName(chip.chipName), chip)
            for (alias in chip.aliases) {
                put(normalizeName(alias), chip)
            }
        }
    }

    fun findByName(name: String?): ChipCapabilities? {
        if (name.isNullOrBlank()) return null
        return byCanonicalName[normalizeName(name)]
    }

    fun findByImageChipId(imageChipId: Int): ChipCapabilities? {
        if (imageChipId < 0) return null
        return chips.firstOrNull { it.imageChipId == imageChipId }
    }

    fun findBySecurityChipId(securityChipId: Int): ChipCapabilities? {
        if (securityChipId < 0) return null
        return chips.firstOrNull { it.securityChipId == securityChipId }
    }

    fun findByMagicValue(magic: Long): ChipCapabilities? {
        val masked = magic and 0xFFFFFFFFL
        return chips.firstOrNull { chip ->
            chip.magicValues.any { (it and 0xFFFFFFFFL) == masked }
        }
    }

    companion object {
        private val ALIAS_MAP = mapOf(
            "ESP8684" to "ESP32-C2",
            "ESP32-C2 (ESP8684)" to "ESP32-C2",
            "ESP32C2" to "ESP32-C2",
            "ESP32C3" to "ESP32-C3",
            "ESP32C5" to "ESP32-C5",
            "ESP32C6" to "ESP32-C6",
            "ESP32C61" to "ESP32-C61",
            "ESP32H2" to "ESP32-H2",
            "ESP32H21" to "ESP32-H21",
            "ESP32H4" to "ESP32-H4",
            "ESP32P4" to "ESP32-P4",
            "ESP32S2" to "ESP32-S2",
            "ESP32S3" to "ESP32-S3",
            "ESP32S31" to "ESP32-S31",
            "ESP32E22" to "ESP32-E22"
        )

        @JvmStatic
        fun normalizeName(raw: String?): String {
            if (raw == null) return ""
            val cleaned = raw.trim().uppercase(Locale.US)
            ALIAS_MAP[cleaned]?.let { return it }
            // Handle "ESP32-C2 (ESP8684)" or "ESP32_S3" variants
            val strippedParen = cleaned.substringBefore('(').trim().replace('_', '-')
            ALIAS_MAP[strippedParen]?.let { return it }
            return strippedParen
        }

        private val DEFAULT_INSTANCE: ChipRegistry by lazy {
            ChipRegistry(buildOfficialTargetList())
        }

        @JvmStatic
        fun getDefault(): ChipRegistry = DEFAULT_INSTANCE

        private fun buildOfficialTargetList(): List<ChipCapabilities> = listOf(
            ChipCapabilities(
                chipName = "ESP32",
                architecture = "Xtensa LX6",
                imageChipId = 0,
                securityChipId = 0,
                magicValues = listOf(0x00F01D83L),
                spiRegisters = SpiRegisterLayout(
                    spiRegBase = 0x3FF42000L,
                    cmdOffset = 0x00,
                    usrOffset = 0x1C,
                    usr1Offset = 0x20,
                    usr2Offset = 0x24,
                    mosiDlenOffset = 0x28,
                    misoDlenOffset = 0x2C,
                    w0Offset = 0x80
                ),
                efuseBase = 0x3FF5A000L,
                macEfuseOffset = 0x04L,
                bootloaderFlashOffset = 0x1000,
                encryptionInBeginFlashCmd = false,
                supportsGetSecurityInfo = false,
                stubFileName = "esp32.json"
            ),
            ChipCapabilities(
                chipName = "ESP32-S2",
                aliases = listOf("ESP32S2"),
                architecture = "Xtensa LX7",
                imageChipId = 2,
                securityChipId = 2,
                magicValues = listOf(0x000007C6L),
                spiRegisters = SpiRegisterLayout(spiRegBase = 0x3F402000L),
                efuseBase = 0x3F41A000L,
                macEfuseOffset = 0x44L,
                bootloaderFlashOffset = 0x1000,
                stubFileName = "esp32s2.json"
            ),
            ChipCapabilities(
                chipName = "ESP32-C3",
                aliases = listOf("ESP32C3"),
                architecture = "RISC-V",
                imageChipId = 5,
                securityChipId = 5,
                magicValues = listOf(0x6921506FL, 0x1B31506FL, 0x4881606FL, 0x4361606FL),
                spiRegisters = SpiRegisterLayout(spiRegBase = 0x60002000L),
                efuseBase = 0x60008800L,
                macEfuseOffset = 0x44L,
                bootloaderFlashOffset = 0x0,
                stubFileName = "esp32c3.json"
            ),
            ChipCapabilities(
                chipName = "ESP32-S3",
                aliases = listOf("ESP32S3"),
                architecture = "Xtensa LX7",
                imageChipId = 9,
                securityChipId = 9,
                magicValues = listOf(0x00000009L),
                spiRegisters = SpiRegisterLayout(spiRegBase = 0x60002000L),
                efuseBase = 0x60007000L,
                macEfuseOffset = 0x44L,
                bootloaderFlashOffset = 0x0,
                stubFileName = "esp32s3.json"
            ),
            ChipCapabilities(
                chipName = "ESP32-C2",
                aliases = listOf("ESP8684", "ESP32-C2 (ESP8684)", "ESP32C2"),
                architecture = "RISC-V",
                imageChipId = 12,
                securityChipId = 12,
                magicValues = listOf(0x6F51306FL, 0x7C41A06FL, 0x0C21E06FL),
                spiRegisters = SpiRegisterLayout(spiRegBase = 0x60002000L),
                efuseBase = 0x60008800L,
                macEfuseOffset = 0x40L,
                bootloaderFlashOffset = 0x0,
                stubFileName = "esp32c2.json"
            ),
            ChipCapabilities(
                chipName = "ESP32-C6",
                aliases = listOf("ESP32C6"),
                architecture = "RISC-V",
                imageChipId = 13,
                securityChipId = 13,
                magicValues = listOf(0x2CE0806FL),
                spiRegisters = SpiRegisterLayout(spiRegBase = 0x60003000L),
                efuseBase = 0x600B0800L,
                macEfuseOffset = 0x44L,
                bootloaderFlashOffset = 0x0,
                stubFileName = "esp32c6.json"
            ),
            ChipCapabilities(
                chipName = "ESP32-H2",
                aliases = listOf("ESP32H2"),
                architecture = "RISC-V",
                imageChipId = 16,
                securityChipId = 16,
                magicValues = listOf(0xD7B73E80L),
                spiRegisters = SpiRegisterLayout(spiRegBase = 0x60003000L),
                efuseBase = 0x600B0800L,
                macEfuseOffset = 0x44L,
                bootloaderFlashOffset = 0x0,
                stubFileName = "esp32h2.json"
            ),
            ChipCapabilities(
                chipName = "ESP32-P4",
                aliases = listOf("ESP32P4"),
                architecture = "RISC-V",
                imageChipId = 18,
                securityChipId = 18,
                magicValues = emptyList(),
                spiRegisters = SpiRegisterLayout(spiRegBase = 0x5008D000L),
                efuseBase = 0x5012D000L,
                macEfuseOffset = 0x44L,
                bootloaderFlashOffset = 0x2000,
                stubFileName = "esp32p4.json"
            ),
            ChipCapabilities(
                chipName = "ESP32-C61",
                aliases = listOf("ESP32C61"),
                architecture = "RISC-V",
                imageChipId = 20,
                securityChipId = 20,
                magicValues = listOf(0x7211606FL),
                spiRegisters = SpiRegisterLayout(spiRegBase = 0x60003000L),
                efuseBase = 0x600B4800L,
                macEfuseOffset = 0x44L,
                bootloaderFlashOffset = 0x0,
                stubFileName = "esp32c61.json",
                isPreviewTarget = true,
                unverifiedPreviewNotes = "Preview silicon register map not physically tested in this repository."
            ),
            ChipCapabilities(
                chipName = "ESP32-C5",
                aliases = listOf("ESP32C5"),
                architecture = "RISC-V",
                imageChipId = 23,
                securityChipId = 23,
                magicValues = listOf(0x1101406FL, 0x5FD1406FL),
                spiRegisters = SpiRegisterLayout(spiRegBase = 0x60003000L),
                efuseBase = 0x600B4800L,
                macEfuseOffset = 0x44L,
                bootloaderFlashOffset = 0x2000,
                stubFileName = "esp32c5.json",
                isPreviewTarget = true,
                unverifiedPreviewNotes = "Preview silicon register map not physically tested in this repository."
            ),
            ChipCapabilities(
                chipName = "ESP32-H21",
                aliases = listOf("ESP32H21"),
                architecture = "RISC-V",
                imageChipId = 25,
                securityChipId = 25,
                magicValues = emptyList(),
                spiRegisters = SpiRegisterLayout(spiRegBase = 0x60003000L),
                efuseBase = 0x600B4000L,
                macEfuseOffset = 0x44L,
                bootloaderFlashOffset = 0x0,
                stubFileName = "esp32h21.json",
                isPreviewTarget = true,
                unverifiedPreviewNotes = "Preview H21 SPI/eFuse register offsets provisional and physically unverified."
            ),
            ChipCapabilities(
                chipName = "ESP32-H4",
                aliases = listOf("ESP32H4"),
                architecture = "RISC-V",
                imageChipId = 28,
                securityChipId = 28,
                magicValues = emptyList(),
                spiRegisters = SpiRegisterLayout(spiRegBase = 0x60099000L),
                efuseBase = 0x600B1800L,
                macEfuseOffset = 0x44L,
                bootloaderFlashOffset = 0x2000,
                stubFileName = "esp32h4.json",
                isPreviewTarget = true,
                unverifiedPreviewNotes = "Preview H4 SPI/eFuse register offsets provisional and physically unverified."
            ),
            ChipCapabilities(
                chipName = "ESP32-S31",
                aliases = listOf("ESP32S31"),
                architecture = "RISC-V",
                imageChipId = 32,
                securityChipId = 32,
                // Must be detected via GET_SECURITY_INFO, never via magic register fallback (avoids P4 misdetection)
                magicValues = emptyList(),
                spiRegisters = SpiRegisterLayout(spiRegBase = 0x20501000L),
                efuseBase = 0x20715000L,
                macEfuseOffset = 0x50L,
                bootloaderFlashOffset = 0x2000,
                reservedLowAddressEnd = 0x2000L,
                stubFileName = "esp32s31.json",
                isPreviewTarget = true,
                unverifiedPreviewNotes = "Preview S31 SPI/eFuse registers provisional; GET_SECURITY_INFO required and 0x0..0x1FFF reserved."
            ),
            ChipCapabilities(
                chipName = "ESP8266",
                architecture = "Xtensa L106",
                imageChipId = -1,
                securityChipId = -1,
                magicValues = listOf(0xFFF0C101L),
                spiRegisters = SpiRegisterLayout(
                    spiRegBase = 0x60000200L,
                    cmdOffset = 0x00,
                    usrOffset = 0x1C,
                    usr1Offset = 0x20,
                    usr2Offset = 0x24,
                    mosiDlenOffset = 0x0,
                    misoDlenOffset = 0x0,
                    w0Offset = 0x40,
                    hasDlenRegisters = false
                ),
                efuseBase = 0L,
                macEfuseOffset = 0L,
                bootloaderFlashOffset = 0x0,
                encryptionInBeginFlashCmd = false,
                supportsGetSecurityInfo = false,
                supportsChangeBaud = false,
                stubFileName = "esp8266.json"
            ),
            ChipCapabilities(
                chipName = "ESP32-E22",
                aliases = listOf("ESP32E22"),
                architecture = "RISC-V",
                imageChipId = 31,
                securityChipId = 31,
                magicValues = emptyList(),
                spiRegisters = SpiRegisterLayout(spiRegBase = 0xC3003000L),
                efuseBase = 0xC4008000L,
                macEfuseOffset = 0x44L,
                bootloaderFlashOffset = 0x0,
                stubFileName = null,
                isPreviewTarget = true,
                isSupportedByEngine = false,
                unsupportedReason = "ESP32-E22 is not supported by esp-flasher-stub v2.0.0 or the current serial flasher engine."
            )
        )
    }
}
