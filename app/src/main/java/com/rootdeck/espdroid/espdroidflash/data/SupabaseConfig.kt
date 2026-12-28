package com.rootdeck.espdroid.espdroidflash.data

import com.rootdeck.espdroid.espdroidflash.BuildConfig

/**
 * Public Supabase client configuration for Esp_Droid_Flash.
 *
 * Security boundary:
 * - SUPABASE_PUBLISHABLE_KEY is the public client publishable key designed for client apps; it
 *   relies on Supabase Auth JWTs and Edge Function verification.
 * - Server-only administrative keys, database passwords, and JWT signing secrets MUST NEVER be
 *   embedded in Android source, resources, BuildConfig, or APKs.
 */
object SupabaseConfig {
    const val SUPABASE_URL: String = BuildConfig.SUPABASE_URL
    const val SUPABASE_PUBLISHABLE_KEY: String = BuildConfig.SUPABASE_PUBLISHABLE_KEY
    const val COLLECT_DIAGNOSTICS_URL: String = BuildConfig.SUPABASE_COLLECT_DIAGNOSTICS_URL

    val AUTH_SIGNUP_URL: String
        get() = "${SUPABASE_URL.trimEnd('/')}/auth/v1/signup"

    val AUTH_REFRESH_URL: String
        get() = "${SUPABASE_URL.trimEnd('/')}/auth/v1/token?grant_type=refresh_token"
}
