package com.rootdeck.espdroid.espdroidflash.domain

import android.content.Context
import com.rootdeck.espdroid.espdroidflash.BuildConfig

object AboutAssetLoader {
    const val ABOUT_ASSET_FILE = "about.txt"
    const val REPORT_ERROR_URL = "https://github.com/Official-RootDeck/Esp_DroidFlash_Boards/issues"

    fun loadAboutText(context: Context): String {
        val raw = runCatching {
            context.assets.open(ABOUT_ASSET_FILE).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull()?.trim()

        if (!raw.isNullOrEmpty()) {
            return raw
        }

        return buildString {
            appendLine("Esp_Droid_Flash")
            appendLine("Author: Made by MD.Nirob")
            appendLine("Package: ${BuildConfig.APPLICATION_ID}")
            appendLine("Version: ${BuildConfig.VERSION_NAME}")
            appendLine()
            appendLine("Native Android USB OTG serial bootloader firmware flasher for ESP32/ESP8266.")
            append("Consent-gated hardware compatibility diagnostics only.")
        }
    }
}
