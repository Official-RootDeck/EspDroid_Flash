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
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

internal val Context.supabaseAuthDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "esp_droid_flash_supabase_auth"
)

data class SupabaseSession(
    val accessToken: String,
    val refreshToken: String,
    val expiresAtEpochSec: Long,
    val anonymousUserId: String
)

class SupabaseAuthManager(
    context: Context,
    private val dataStore: DataStore<Preferences> = context.applicationContext.supabaseAuthDataStore,
    private val httpClient: OkHttpClient = defaultAuthHttpClient(),
    private val signupUrl: String = SupabaseConfig.AUTH_SIGNUP_URL,
    private val refreshUrl: String = SupabaseConfig.AUTH_REFRESH_URL,
    private val publishableKey: String = SupabaseConfig.SUPABASE_PUBLISHABLE_KEY,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val authMutex = Mutex()

    suspend fun getOrCreateValidSession(forceRefresh: Boolean = false): Result<SupabaseSession> {
        return authMutex.withLock {
            val cached = readStoredSession()
            val nowSec = clockMs() / 1000L

            if (!forceRefresh && cached != null && !isExpiredOrExpiring(cached, nowSec)) {
                return@withLock Result.success(cached)
            }

            if (cached != null && cached.refreshToken.isNotBlank()) {
                val refreshAttempt = refreshSession(cached.refreshToken, nowSec)
                if (refreshAttempt.isSuccess) {
                    val refreshed = refreshAttempt.getOrThrow()
                    persistSession(refreshed)
                    return@withLock Result.success(refreshed)
                }
                val failure = refreshAttempt.exceptionOrNull()
                if (failure !is InvalidSessionAuthException) {
                    return@withLock Result.failure(failure ?: IOException("Token refresh failed."))
                }
                clearStoredSession()
            }

            val signUpResult = signInAnonymously(nowSec)
            if (signUpResult.isSuccess) {
                persistSession(signUpResult.getOrThrow())
            }
            signUpResult
        }
    }

    suspend fun currentStoredSession(): SupabaseSession? = authMutex.withLock { readStoredSession() }

    suspend fun clearSession() {
        authMutex.withLock {
            clearStoredSession()
        }
    }

    private suspend fun signInAnonymously(nowSec: Long): Result<SupabaseSession> = withContext(Dispatchers.IO) {
        val parsed = signupUrl.toHttpUrlOrNull()
            ?: return@withContext Result.failure(IllegalArgumentException("Invalid Supabase signup URL."))
        if (!parsed.isHttps) {
            return@withContext Result.failure(SecurityException("Supabase auth endpoint must use HTTPS."))
        }
        if (publishableKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Supabase publishable key is missing."))
        }

        val body = JSONObject().put("data", JSONObject()).toString()
            .toRequestBody(JSON_MEDIA_TYPE)

        val request = Request.Builder()
            .url(parsed)
            .post(body)
            .header("apikey", publishableKey)
            .header("Content-Type", "application/json")
            .build()

        executeAuthRequest(request, nowSec)
    }

    private suspend fun refreshSession(refreshToken: String, nowSec: Long): Result<SupabaseSession> = withContext(Dispatchers.IO) {
        val parsed = refreshUrl.toHttpUrlOrNull()
            ?: return@withContext Result.failure(IllegalArgumentException("Invalid Supabase refresh URL."))
        if (!parsed.isHttps) {
            return@withContext Result.failure(SecurityException("Supabase auth endpoint must use HTTPS."))
        }
        if (publishableKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Supabase publishable key is missing."))
        }

        val body = JSONObject().put("refresh_token", refreshToken).toString()
            .toRequestBody(JSON_MEDIA_TYPE)

        val request = Request.Builder()
            .url(parsed)
            .post(body)
            .header("apikey", publishableKey)
            .header("Content-Type", "application/json")
            .build()

        executeAuthRequest(request, nowSec)
    }

    private fun executeAuthRequest(request: Request, nowSec: Long): Result<SupabaseSession> {
        return try {
            httpClient.newCall(request).execute().use { response ->
                val code = response.code
                val rawBody = response.body?.string().orEmpty()
                if (code in 200..299) {
                    val session = parseAuthSessionJson(rawBody, nowSec)
                    Result.success(session)
                } else if (code in setOf(400, 401, 403, 404)) {
                    Result.failure(InvalidSessionAuthException("Supabase auth rejected with HTTP $code"))
                } else {
                    Result.failure(IOException("Supabase auth HTTP error $code"))
                }
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private suspend fun readStoredSession(): SupabaseSession? {
        val prefs = dataStore.data
            .catch { err ->
                if (err is IOException) emit(emptyPreferences()) else throw err
            }
            .first()
        val accessToken = prefs[Keys.ACCESS_TOKEN]?.trim().orEmpty()
        val refreshToken = prefs[Keys.REFRESH_TOKEN]?.trim().orEmpty()
        val expiresAt = prefs[Keys.EXPIRES_AT_EPOCH_SEC] ?: 0L
        val userId = prefs[Keys.ANON_USER_ID]?.trim().orEmpty()
        if (accessToken.isEmpty() || refreshToken.isEmpty() || expiresAt <= 0L) {
            return null
        }
        return SupabaseSession(
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtEpochSec = expiresAt,
            anonymousUserId = userId
        )
    }

    private suspend fun persistSession(session: SupabaseSession) {
        dataStore.edit { prefs ->
            prefs[Keys.ACCESS_TOKEN] = session.accessToken
            prefs[Keys.REFRESH_TOKEN] = session.refreshToken
            prefs[Keys.EXPIRES_AT_EPOCH_SEC] = session.expiresAtEpochSec
            prefs[Keys.ANON_USER_ID] = session.anonymousUserId
        }
    }

    private suspend fun clearStoredSession() {
        dataStore.edit { prefs ->
            prefs.remove(Keys.ACCESS_TOKEN)
            prefs.remove(Keys.REFRESH_TOKEN)
            prefs.remove(Keys.EXPIRES_AT_EPOCH_SEC)
            prefs.remove(Keys.ANON_USER_ID)
        }
    }

    private fun isExpiredOrExpiring(session: SupabaseSession, nowSec: Long): Boolean {
        return nowSec >= (session.expiresAtEpochSec - EXPIRY_SKEW_SECONDS)
    }

    private class InvalidSessionAuthException(message: String) : Exception(message)

    internal object Keys {
        val ACCESS_TOKEN = stringPreferencesKey("supabase_access_token")
        val REFRESH_TOKEN = stringPreferencesKey("supabase_refresh_token")
        val EXPIRES_AT_EPOCH_SEC = longPreferencesKey("supabase_expires_at_epoch_sec")
        val ANON_USER_ID = stringPreferencesKey("supabase_anon_user_id")
    }

    companion object {
        private const val EXPIRY_SKEW_SECONDS = 60L
        private const val DEFAULT_EXPIRES_IN_SEC = 3600L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultAuthHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        internal fun parseAuthSessionJson(rawJson: String, nowSec: Long): SupabaseSession {
            val root = JSONObject(rawJson)
            val accessToken = root.optString("access_token", "").trim()
            val refreshToken = root.optString("refresh_token", "").trim()
            if (accessToken.isEmpty() || refreshToken.isEmpty()) {
                throw IllegalStateException("Supabase auth response did not contain valid session tokens.")
            }
            val expiresAtFromServer = root.optLong("expires_at", 0L)
            val expiresIn = root.optLong("expires_in", DEFAULT_EXPIRES_IN_SEC).coerceAtLeast(60L)
            val expiresAtEpochSec = if (expiresAtFromServer > 0L) {
                expiresAtFromServer
            } else {
                nowSec + expiresIn
            }
            val userObj = root.optJSONObject("user")
            val userId = userObj?.optString("id", "")?.trim().orEmpty()
            return SupabaseSession(
                accessToken = accessToken,
                refreshToken = refreshToken,
                expiresAtEpochSec = expiresAtEpochSec,
                anonymousUserId = userId
            )
        }
    }
}
