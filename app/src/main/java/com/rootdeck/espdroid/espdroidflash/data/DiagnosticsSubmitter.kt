package com.rootdeck.espdroid.espdroidflash.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal val Context.diagnosticsSubmitDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "esp_droid_flash_diagnostics"
)

sealed interface DiagnosticSubmissionOutcome {
    data object BlockedNoConsent : DiagnosticSubmissionOutcome
    data object SkippedDuplicateInProcess : DiagnosticSubmissionOutcome
    data object SkippedAlreadySubmittedToday : DiagnosticSubmissionOutcome
    data object SkippedRateLimitedToday : DiagnosticSubmissionOutcome
    data class SubmittedSuccess(val payloadByteSize: Int) : DiagnosticSubmissionOutcome
    data object RateLimitedDaily : DiagnosticSubmissionOutcome
    data object TimeoutNoRetry : DiagnosticSubmissionOutcome
    data class AuthFailed(val reason: String) : DiagnosticSubmissionOutcome
    data class HttpError(val statusCode: Int, val reason: String) : DiagnosticSubmissionOutcome
    data class NetworkError(val reason: String) : DiagnosticSubmissionOutcome
}

class DiagnosticsSubmitter(
    context: Context,
    private val privacyConsentManager: PrivacyConsentManager,
    private val supabaseAuthManager: SupabaseAuthManager,
    private val diagnosticsCollector: DiagnosticsCollector,
    private val dataStore: DataStore<Preferences> = context.applicationContext.diagnosticsSubmitDataStore,
    private val httpClient: OkHttpClient = defaultSubmitHttpClient(),
    private val endpointUrl: String = SupabaseConfig.COLLECT_DIAGNOSTICS_URL,
    private val publishableKey: String = SupabaseConfig.SUPABASE_PUBLISHABLE_KEY,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val submitMutex = Mutex()
    private val processAttemptGuard = AtomicBoolean(false)

    suspend fun submitIfConsented(): DiagnosticSubmissionOutcome {
        if (!privacyConsentManager.hasValidConsent()) {
            return DiagnosticSubmissionOutcome.BlockedNoConsent
        }

        if (!processAttemptGuard.compareAndSet(false, true)) {
            return DiagnosticSubmissionOutcome.SkippedDuplicateInProcess
        }

        return try {
            submitMutex.withLock {
                if (!privacyConsentManager.hasValidConsent()) {
                    return@withLock DiagnosticSubmissionOutcome.BlockedNoConsent
                }

                val todayUtc = formatUtcDay(clockMs())
                val activeVersion = privacyConsentManager.activePolicyVersion
                val prefs = dataStore.data
                    .catch { err ->
                        if (err is IOException) emit(emptyPreferences()) else throw err
                    }
                    .first()

                if (prefs[Keys.LAST_SUCCESS_UTC_DAY] == todayUtc &&
                    prefs[Keys.LAST_SUCCESS_POLICY_VERSION] == activeVersion
                ) {
                    return@withLock DiagnosticSubmissionOutcome.SkippedAlreadySubmittedToday
                }
                if (prefs[Keys.RATE_LIMITED_UTC_DAY] == todayUtc) {
                    return@withLock DiagnosticSubmissionOutcome.SkippedRateLimitedToday
                }

                val payload = diagnosticsCollector.collect()
                val payloadJson = payload.toCompactJsonString()
                val payloadBytes = payloadJson.toByteArray(Charsets.UTF_8)
                if (payloadBytes.size > DiagnosticPayload.MAX_PAYLOAD_BYTES) {
                    return@withLock DiagnosticSubmissionOutcome.HttpError(
                        statusCode = 413,
                        reason = "Payload size ${payloadBytes.size} exceeded ${DiagnosticPayload.MAX_PAYLOAD_BYTES} bytes."
                    )
                }

                val initialSession = supabaseAuthManager.getOrCreateValidSession(forceRefresh = false)
                val session = initialSession.getOrElse { err ->
                    return@withLock DiagnosticSubmissionOutcome.AuthFailed(
                        err.message ?: "Anonymous authentication failed."
                    )
                }

                val firstAttempt = postDiagnostics(payloadBytes, session.accessToken)
                if (firstAttempt is DiagnosticSubmissionOutcome.HttpError && firstAttempt.statusCode == 401) {
                    val refreshedSession = supabaseAuthManager.getOrCreateValidSession(forceRefresh = true)
                        .getOrElse { err ->
                            return@withLock DiagnosticSubmissionOutcome.AuthFailed(
                                err.message ?: "Session refresh failed after 401."
                            )
                        }
                    val retryAttempt = postDiagnostics(payloadBytes, refreshedSession.accessToken)
                    handleOutcomePersistence(retryAttempt, todayUtc, activeVersion)
                    return@withLock retryAttempt
                }

                handleOutcomePersistence(firstAttempt, todayUtc, activeVersion)
                firstAttempt
            }
        } finally {
            // This is an in-flight guard, not a once-per-process guard. Always release it,
            // including early returns and exceptions, so later consented submissions can run.
            processAttemptGuard.set(false)
        }
    }

    internal fun resetProcessAttemptGuardForTest() {
        processAttemptGuard.set(false)
    }

    private suspend fun handleOutcomePersistence(
        outcome: DiagnosticSubmissionOutcome,
        todayUtc: String,
        activeVersion: String
    ) {
        when (outcome) {
            is DiagnosticSubmissionOutcome.SubmittedSuccess -> {
                dataStore.edit { prefs ->
                    prefs[Keys.LAST_SUCCESS_UTC_DAY] = todayUtc
                    prefs[Keys.LAST_SUCCESS_POLICY_VERSION] = activeVersion
                    prefs[Keys.LAST_SUCCESS_AT_EPOCH_MS] = clockMs()
                    prefs.remove(Keys.RATE_LIMITED_UTC_DAY)
                }
            }
            is DiagnosticSubmissionOutcome.RateLimitedDaily -> {
                dataStore.edit { prefs ->
                    prefs[Keys.RATE_LIMITED_UTC_DAY] = todayUtc
                }
            }
            else -> Unit
        }
    }

    private suspend fun postDiagnostics(
        payloadBytes: ByteArray,
        accessToken: String
    ): DiagnosticSubmissionOutcome = withContext(Dispatchers.IO) {
        val parsedUrl = endpointUrl.toHttpUrlOrNull()
            ?: return@withContext DiagnosticSubmissionOutcome.NetworkError("Invalid diagnostics endpoint URL.")
        if (!parsedUrl.isHttps) {
            return@withContext DiagnosticSubmissionOutcome.NetworkError("Diagnostics endpoint must use HTTPS.")
        }
        if (publishableKey.isBlank()) {
            return@withContext DiagnosticSubmissionOutcome.AuthFailed("Supabase publishable key is missing.")
        }

        val request = Request.Builder()
            .url(parsedUrl)
            .post(payloadBytes.toRequestBody(JSON_MEDIA_TYPE))
            .header("apikey", publishableKey)
            .header("Authorization", "Bearer $accessToken")
            .header("Content-Type", "application/json")
            .build()

        try {
            httpClient.newCall(request).execute().use { response ->
                when (val code = response.code) {
                    201, 200 -> DiagnosticSubmissionOutcome.SubmittedSuccess(payloadBytes.size)
                    400 -> DiagnosticSubmissionOutcome.HttpError(400, "Bad request payload rejected.")
                    401 -> DiagnosticSubmissionOutcome.HttpError(401, "Unauthorized JWT token.")
                    413 -> DiagnosticSubmissionOutcome.HttpError(413, "Payload exceeded size limit.")
                    415 -> DiagnosticSubmissionOutcome.HttpError(415, "Unsupported content type.")
                    429 -> DiagnosticSubmissionOutcome.RateLimitedDaily
                    in 500..599 -> DiagnosticSubmissionOutcome.HttpError(code, "Server returned HTTP $code.")
                    else -> DiagnosticSubmissionOutcome.HttpError(code, "Unexpected HTTP status $code.")
                }
            }
        } catch (_: SocketTimeoutException) {
            // Do not blindly retry after network timeout to avoid duplicate server inserts.
            DiagnosticSubmissionOutcome.TimeoutNoRetry
        } catch (io: IOException) {
            DiagnosticSubmissionOutcome.NetworkError(io.message ?: "Network I/O error.")
        } catch (t: Throwable) {
            DiagnosticSubmissionOutcome.NetworkError(t.message ?: "Unexpected failure.")
        }
    }

    internal object Keys {
        val LAST_SUCCESS_UTC_DAY = stringPreferencesKey("diag_last_success_utc_day")
        val LAST_SUCCESS_POLICY_VERSION = stringPreferencesKey("diag_last_success_policy_version")
        val LAST_SUCCESS_AT_EPOCH_MS = longPreferencesKey("diag_last_success_at_epoch_ms")
        val RATE_LIMITED_UTC_DAY = stringPreferencesKey("diag_rate_limited_utc_day")
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultSubmitHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        fun formatUtcDay(epochMs: Long): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            return fmt.format(Date(epochMs))
        }
    }
}
