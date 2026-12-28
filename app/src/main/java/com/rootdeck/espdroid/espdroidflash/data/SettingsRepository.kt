package com.rootdeck.espdroid.espdroidflash.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.esp.flash.FlashConfig
import com.esp.flash.image.FirmwareMetadata
import com.rootdeck.espdroid.espdroidflash.domain.AppSettings
import com.rootdeck.espdroid.espdroidflash.ui.theme.ThemeModePreference
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "esp_droid_flash_settings"
)

class SettingsRepository(private val context: Context) {

    internal object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val INITIAL_BAUD = intPreferencesKey("initial_baud_rate")
        val TARGET_BAUD = intPreferencesKey("target_baud_rate")
        val AUTO_BAUD_SWITCH = booleanPreferencesKey("auto_baud_switch")
        val VERIFICATION_MODE = stringPreferencesKey("verification_mode")
        val RESET_PROFILE = stringPreferencesKey("reset_profile")
        val USE_STUB = booleanPreferencesKey("use_stub")
        val ALLOW_ROM_FALLBACK = booleanPreferencesKey("allow_rom_fallback")
        val USE_COMPRESSION = booleanPreferencesKey("use_compression")
        val HEADER_PATCH_MODE = stringPreferencesKey("header_patch_mode")
        val REBOOT_AFTER_FLASH = booleanPreferencesKey("reboot_after_flash")
        val VERBOSE_PROTOCOL_LOGGING = booleanPreferencesKey("verbose_protocol_logging")
        val EXPLICIT_FLASH_MODE = stringPreferencesKey("explicit_flash_mode")
        val EXPLICIT_FLASH_FREQ = stringPreferencesKey("explicit_flash_freq")
        val EXPLICIT_FLASH_SIZE = stringPreferencesKey("explicit_flash_size")
        val INCLUDE_COMPILED_PARTITION_TABLE = booleanPreferencesKey("include_compiled_partition_table")
        val TERMS_ACCEPTED = booleanPreferencesKey("terms_accepted")
        val TERMS_ACCEPTED_AT_EPOCH_MS = longPreferencesKey("terms_accepted_at_epoch_ms")
    }

    val settingsFlow: Flow<AppSettings> = context.settingsDataStore.data
        .catch { err ->
            if (err is IOException) {
                emit(emptyPreferences())
            } else {
                throw err
            }
        }
        .map(::fromPrefs)

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        context.settingsDataStore.edit { prefs ->
            val current = fromPrefs(prefs)
            val updated = sanitize(transform(current))
            prefs[Keys.THEME_MODE] = updated.themeMode.name
            prefs[Keys.INITIAL_BAUD] = updated.initialBaudRate
            prefs[Keys.TARGET_BAUD] = updated.targetBaudRate
            prefs[Keys.AUTO_BAUD_SWITCH] = updated.autoBaudSwitch
            prefs[Keys.VERIFICATION_MODE] = updated.verificationMode.name
            prefs[Keys.RESET_PROFILE] = updated.resetProfile.name
            prefs[Keys.USE_STUB] = updated.useStub
            prefs[Keys.ALLOW_ROM_FALLBACK] = updated.allowRomFallback
            prefs[Keys.USE_COMPRESSION] = updated.useCompression
            prefs[Keys.HEADER_PATCH_MODE] = updated.headerPatchMode.name
            prefs[Keys.REBOOT_AFTER_FLASH] = updated.rebootAfterFlash
            prefs[Keys.VERBOSE_PROTOCOL_LOGGING] = updated.verboseProtocolLogging
            prefs[Keys.INCLUDE_COMPILED_PARTITION_TABLE] = updated.includeCompiledPartitionTable
            prefs[Keys.TERMS_ACCEPTED] = updated.termsAccepted

            if (updated.termsAcceptedAtEpochMs != null) {
                prefs[Keys.TERMS_ACCEPTED_AT_EPOCH_MS] = updated.termsAcceptedAtEpochMs
            } else {
                prefs.remove(Keys.TERMS_ACCEPTED_AT_EPOCH_MS)
            }

            if (updated.explicitFlashMode != null) {
                prefs[Keys.EXPLICIT_FLASH_MODE] = updated.explicitFlashMode.name
            } else {
                prefs.remove(Keys.EXPLICIT_FLASH_MODE)
            }
            if (updated.explicitFlashFreq != null) {
                prefs[Keys.EXPLICIT_FLASH_FREQ] = updated.explicitFlashFreq.label
            } else {
                prefs.remove(Keys.EXPLICIT_FLASH_FREQ)
            }
            if (updated.explicitFlashSize != null) {
                prefs[Keys.EXPLICIT_FLASH_SIZE] = updated.explicitFlashSize.label
            } else {
                prefs.remove(Keys.EXPLICIT_FLASH_SIZE)
            }
        }
    }

    suspend fun resetToDefaults() {
        update { current ->
            AppSettings(
                themeMode = current.themeMode,
                termsAccepted = current.termsAccepted,
                termsAcceptedAtEpochMs = current.termsAcceptedAtEpochMs
            )
        }
    }

    suspend fun setTermsAccepted(accepted: Boolean, acceptedAtEpochMs: Long? = if (accepted) System.currentTimeMillis() else null) {
        update { current ->
            current.copy(
                termsAccepted = accepted,
                termsAcceptedAtEpochMs = if (accepted) acceptedAtEpochMs else null
            )
        }
    }

    internal suspend fun editRawForTest(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        context.settingsDataStore.edit(block)
    }

    private fun fromPrefs(prefs: Preferences): AppSettings {
        val rawInitialBaud = prefs[Keys.INITIAL_BAUD] ?: 115200
        val safeInitialBaud = if (rawInitialBaud > 0) rawInitialBaud else 115200
        val rawTargetBaud = prefs[Keys.TARGET_BAUD] ?: 460800
        val safeTargetBaud = if (rawTargetBaud in AppSettings.SUPPORTED_TARGET_BAUD_RATES) {
            rawTargetBaud
        } else {
            460800
        }
        return AppSettings(
            themeMode = prefs[Keys.THEME_MODE]?.let { parseEnum(it, ThemeModePreference.DARK) }
                ?: ThemeModePreference.DARK,
            initialBaudRate = safeInitialBaud,
            targetBaudRate = safeTargetBaud,
            autoBaudSwitch = prefs[Keys.AUTO_BAUD_SWITCH] ?: true,
            verificationMode = prefs[Keys.VERIFICATION_MODE]?.let {
                parseEnum(it, FlashConfig.VerificationMode.AUTO)
            } ?: FlashConfig.VerificationMode.AUTO,
            resetProfile = prefs[Keys.RESET_PROFILE]?.let {
                parseEnum(it, FlashConfig.ResetProfile.AUTO)
            } ?: FlashConfig.ResetProfile.AUTO,
            useStub = prefs[Keys.USE_STUB] ?: true,
            allowRomFallback = prefs[Keys.ALLOW_ROM_FALLBACK] ?: true,
            useCompression = prefs[Keys.USE_COMPRESSION] ?: true,
            headerPatchMode = prefs[Keys.HEADER_PATCH_MODE]?.let {
                parseEnum(it, FlashConfig.HeaderPatchMode.AUTO)
            } ?: FlashConfig.HeaderPatchMode.AUTO,
            rebootAfterFlash = prefs[Keys.REBOOT_AFTER_FLASH] ?: true,
            verboseProtocolLogging = prefs[Keys.VERBOSE_PROTOCOL_LOGGING] ?: false,
            explicitFlashMode = prefs[Keys.EXPLICIT_FLASH_MODE]?.takeIf { it.isNotBlank() }?.let {
                FirmwareMetadata.FlashMode.fromString(it)
            },
            explicitFlashFreq = prefs[Keys.EXPLICIT_FLASH_FREQ]?.takeIf { it.isNotBlank() }?.let {
                FirmwareMetadata.FlashFreq.fromString(it)
            },
            explicitFlashSize = prefs[Keys.EXPLICIT_FLASH_SIZE]?.takeIf { it.isNotBlank() }?.let {
                FirmwareMetadata.FlashSize.fromString(it)
            },
            includeCompiledPartitionTable = prefs[Keys.INCLUDE_COMPILED_PARTITION_TABLE] ?: false,
            termsAccepted = prefs[Keys.TERMS_ACCEPTED] ?: false,
            termsAcceptedAtEpochMs = prefs[Keys.TERMS_ACCEPTED_AT_EPOCH_MS]
        )
    }

    private fun sanitize(settings: AppSettings): AppSettings = settings.copy(
        initialBaudRate = if (settings.initialBaudRate > 0) settings.initialBaudRate else 115200,
        targetBaudRate = if (settings.targetBaudRate in AppSettings.SUPPORTED_TARGET_BAUD_RATES) {
            settings.targetBaudRate
        } else {
            460800
        }
    )

    private inline fun <reified T : Enum<T>> parseEnum(raw: String, fallback: T): T =
        try {
            enumValueOf<T>(raw.trim().uppercase())
        } catch (_: IllegalArgumentException) {
            fallback
        }
}
