package com.rootdeck.espdroid.espdroidflash.data

import android.content.Context
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.rootdeck.espdroid.espdroidflash.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal val Context.privacyConsentDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "esp_droid_flash_privacy_consent"
)

data class PrivacyConsentRecord(
    val accepted: Boolean = false,
    val policyVersion: String? = null,
    val timestampUtc: String? = null,
    val isValidForCurrentVersion: Boolean = false
)

class PrivacyConsentManager(
    context: Context,
    val activePolicyVersion: String = CURRENT_POLICY_VERSION,
    private val dataStore: DataStore<Preferences> = context.applicationContext.privacyConsentDataStore,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val appContext = context.applicationContext
    private val receiptStore = PersistentConsentReceiptStore(appContext)

    val consentFlow: Flow<PrivacyConsentRecord> = dataStore.data
        .catch { err ->
            if (err is IOException) emit(emptyPreferences()) else throw err
        }
        .map { prefs -> mapRecord(prefs) }

    /**
     * App-private DataStore is the fast path. After reinstall, restore from the public
     * Downloads receipt and repopulate DataStore so later launches do not need to scan it.
     */
    suspend fun currentConsentRecord(): PrivacyConsentRecord {
        val localRecord = consentFlow.first()
        if (localRecord.isValidForCurrentVersion) return localRecord

        val restored = withContext(Dispatchers.IO) {
            receiptStore.read()?.let(::parseReceipt)
        } ?: return localRecord

        if (restored.isValidForCurrentVersion) {
            dataStore.edit { prefs ->
                prefs[Keys.PRIVACY_CONSENT_ACCEPTED] = true
                prefs[Keys.PRIVACY_POLICY_VERSION] = restored.policyVersion.orEmpty()
                prefs[Keys.PRIVACY_CONSENT_TIMESTAMP_UTC] = restored.timestampUtc.orEmpty()
            }
            return restored
        }
        return localRecord
    }

    suspend fun hasValidConsent(): Boolean = currentConsentRecord().isValidForCurrentVersion

    /** Restore a receipt explicitly selected by the user (needed on Android versions
     * that no longer grant a reinstalled app access to its previous MediaStore rows). */
    suspend fun restoreAcceptedConsentFromUri(uri: Uri): PrivacyConsentRecord {
        require("content".equals(uri.scheme, ignoreCase = true)) {
            "Choose the saved JSON receipt from the Android document picker."
        }
        val rawJson = withContext(Dispatchers.IO) {
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                val bytes = input.readBounded(MAX_RECEIPT_BYTES)
                require(bytes.isNotEmpty()) { "The selected consent receipt is empty." }
                String(bytes, Charsets.UTF_8)
            } ?: error("Android could not open the selected consent receipt.")
        }
        val record = parseReceipt(rawJson)?.takeIf { it.isValidForCurrentVersion }
            ?: throw IllegalArgumentException(
                "The selected file is not a valid consent receipt for this app and current policy version."
            )
        dataStore.edit { prefs ->
            prefs[Keys.PRIVACY_CONSENT_ACCEPTED] = true
            prefs[Keys.PRIVACY_POLICY_VERSION] = record.policyVersion.orEmpty()
            prefs[Keys.PRIVACY_CONSENT_TIMESTAMP_UTC] = record.timestampUtc.orEmpty()
        }
        return record
    }

    fun policyUri(): Uri = Uri.parse(POLICY_URL)

    /**
     * Writes the user-authorized receipt to shared Downloads first. Consent is not committed
     * to app-private storage if the persistent receipt cannot be saved.
     */
    suspend fun recordAcceptedConsent(acceptedAtEpochMs: Long = clockMs()): PrivacyConsentRecord {
        require(acceptedAtEpochMs > 0L) { "Invalid consent timestamp." }
        val utcTimestamp = formatUtcIso8601(acceptedAtEpochMs)
        val receiptJson = buildReceiptJson(acceptedAtEpochMs, utcTimestamp)

        withContext(Dispatchers.IO) {
            receiptStore.write(receiptJson)
        }

        dataStore.edit { prefs ->
            prefs[Keys.PRIVACY_CONSENT_ACCEPTED] = true
            prefs[Keys.PRIVACY_POLICY_VERSION] = activePolicyVersion
            prefs[Keys.PRIVACY_CONSENT_TIMESTAMP_UTC] = utcTimestamp
        }
        return PrivacyConsentRecord(
            accepted = true,
            policyVersion = activePolicyVersion,
            timestampUtc = utcTimestamp,
            isValidForCurrentVersion = true
        )
    }

    suspend fun clearConsent() {
        dataStore.edit { prefs ->
            prefs.remove(Keys.PRIVACY_CONSENT_ACCEPTED)
            prefs.remove(Keys.PRIVACY_POLICY_VERSION)
            prefs.remove(Keys.PRIVACY_CONSENT_TIMESTAMP_UTC)
        }
        withContext(Dispatchers.IO) { receiptStore.delete() }
    }

    internal suspend fun editRawForTest(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        dataStore.edit(block)
    }

    private fun buildReceiptJson(acceptedAtEpochMs: Long, utcTimestamp: String): String {
        val localFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }
        val consents = JSONArray()
            .put("privacy_policy_read")
            .put("diagnostics_transmission_disclosure")
            .put("terms_and_conditions")
            .put("persistent_downloads_receipt")

        return JSONObject()
            .put("schemaVersion", RECEIPT_SCHEMA_VERSION)
            .put("appName", APP_NAME)
            .put("packageName", appContext.packageName)
            .put("consentStatus", STATUS_ACCEPTED)
            .put("policyUrl", POLICY_URL)
            .put("policyVersion", activePolicyVersion)
            .put("acceptedAtEpochMs", acceptedAtEpochMs)
            .put("acceptedAtUtc", utcTimestamp)
            .put("acceptedAtLocal", localFormat.format(Date(acceptedAtEpochMs)))
            .put("timeZone", TimeZone.getDefault().id)
            .put("consents", consents)
            .put("receiptLocation", PersistentConsentReceiptStore.DISPLAY_LOCATION)
            .put("receiptStoredLocallyOnly", true)
            .put("receiptPersistsAfterUninstall", true)
            .toString(2)
    }

    private fun parseReceipt(rawJson: String): PrivacyConsentRecord? = runCatching {
        val json = JSONObject(rawJson)
        val schemaMatches = json.optInt("schemaVersion", -1) == RECEIPT_SCHEMA_VERSION
        val accepted = json.optString("consentStatus") == STATUS_ACCEPTED
        val packageMatches = json.optString("packageName") == appContext.packageName
        val version = json.optString("policyVersion").takeIf { it.isNotBlank() }
        val policyMatches = json.optString("policyUrl") == POLICY_URL
        val timestamp = json.optString("acceptedAtUtc").takeIf { it.isNotBlank() }
        val epoch = json.optLong("acceptedAtEpochMs", 0L)
        val timestampMatches = epoch > 0L && epochMillisFromUtcTimestamp(timestamp) == epoch
        val consents = json.optJSONArray("consents")
        val policyRead = consents?.containsValue("privacy_policy_read") == true
        val diagnosticsDisclosed = consents?.containsValue("diagnostics_transmission_disclosure") == true
        val termsAgreed = consents?.containsValue("terms_and_conditions") == true
        val receiptAgreed = consents?.containsValue("persistent_downloads_receipt") == true
        val storedLocally = json.optBoolean("receiptStoredLocallyOnly", false)
        val survivesUninstall = json.optBoolean("receiptPersistsAfterUninstall", false)
        val locationMatches = json.optString("receiptLocation") == PersistentConsentReceiptStore.DISPLAY_LOCATION
        val valid = schemaMatches && accepted && packageMatches && policyMatches && timestampMatches &&
            version == activePolicyVersion && policyRead && diagnosticsDisclosed && termsAgreed && receiptAgreed &&
            storedLocally && survivesUninstall && locationMatches

        PrivacyConsentRecord(
            accepted = accepted && packageMatches,
            policyVersion = version,
            timestampUtc = timestamp,
            isValidForCurrentVersion = valid
        )
    }.getOrNull()

    private fun mapRecord(prefs: Preferences): PrivacyConsentRecord {
        val accepted = prefs[Keys.PRIVACY_CONSENT_ACCEPTED] == true
        val storedVersion = prefs[Keys.PRIVACY_POLICY_VERSION]?.trim()?.takeIf { it.isNotEmpty() }
        val storedTs = prefs[Keys.PRIVACY_CONSENT_TIMESTAMP_UTC]?.trim()?.takeIf { it.isNotEmpty() }
        val valid = accepted && storedVersion == activePolicyVersion &&
            epochMillisFromUtcTimestamp(storedTs) != null
        return PrivacyConsentRecord(
            accepted = accepted,
            policyVersion = storedVersion,
            timestampUtc = storedTs,
            isValidForCurrentVersion = valid
        )
    }

    object Keys {
        val PRIVACY_CONSENT_ACCEPTED = booleanPreferencesKey("privacy_consent_accepted")
        val PRIVACY_POLICY_VERSION = stringPreferencesKey("privacy_policy_version")
        val PRIVACY_CONSENT_TIMESTAMP_UTC = stringPreferencesKey("privacy_consent_timestamp_utc")
    }

    companion object {
        const val CURRENT_POLICY_VERSION = BuildConfig.PRIVACY_POLICY_VERSION
        const val POLICY_URL = BuildConfig.PRIVACY_TERMS_URL
        const val STATUS_ACCEPTED = "accepted"
        private const val APP_NAME = "Esp_Droid_Flash"
        private const val RECEIPT_SCHEMA_VERSION = 1
        private const val MAX_RECEIPT_BYTES = 8 * 1024

        fun isAllowedPolicyUri(uri: Uri?): Boolean {
            if (uri == null || !"https".equals(uri.scheme, ignoreCase = true)) return false
            if (!"official-rootdeck.github.io".equals(uri.host, ignoreCase = true)) return false
            return uri.path.orEmpty().startsWith("/Esp_DroidFlash_Boards/")
        }

        fun formatUtcIso8601(epochMs: Long): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            return fmt.format(Date(epochMs))
        }

        fun epochMillisFromUtcTimestamp(value: String?): Long? {
            if (value.isNullOrBlank()) return null
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                isLenient = false
                timeZone = TimeZone.getTimeZone("UTC")
            }
            return runCatching {
                val parsed = fmt.parse(value) ?: return@runCatching null
                parsed.time.takeIf { formatUtcIso8601(it) == value }
            }.getOrNull()
        }
    }
}

private fun JSONArray.containsValue(expected: String): Boolean {
    for (index in 0 until length()) {
        if (optString(index) == expected) return true
    }
    return false
}

private fun InputStream.readBounded(maxBytes: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(1024)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        require(output.size() + count <= maxBytes) {
            "The selected consent receipt exceeds the supported size limit."
        }
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}
