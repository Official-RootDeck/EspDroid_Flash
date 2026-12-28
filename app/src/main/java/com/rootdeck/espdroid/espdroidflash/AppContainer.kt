package com.rootdeck.espdroid.espdroidflash

import android.content.Context
import com.rootdeck.espdroid.espdroidflash.data.BoardCatalogRepository
import com.rootdeck.espdroid.espdroidflash.data.DeviceInfoManager
import com.rootdeck.espdroid.espdroidflash.data.DiagnosticsCollector
import com.rootdeck.espdroid.espdroidflash.data.DiagnosticsSubmitter
import com.rootdeck.espdroid.espdroidflash.data.JavaFlashEngineAdapter
import com.rootdeck.espdroid.espdroidflash.data.PartitionCsvRemoteRepository
import com.rootdeck.espdroid.espdroidflash.data.PrivacyConsentManager
import com.rootdeck.espdroid.espdroidflash.data.SettingsRepository
import com.rootdeck.espdroid.espdroidflash.data.SupabaseAuthManager
import com.rootdeck.espdroid.espdroidflash.data.TempFileManager
import com.rootdeck.espdroid.espdroidflash.domain.FirmwareInspector
import com.rootdeck.espdroid.espdroidflash.domain.FlashPlanEngine
import com.rootdeck.espdroid.espdroidflash.domain.FlashSessionCoordinator

object AppContainer {

    @Volatile
    private var coordinatorInstance: FlashSessionCoordinator? = null

    fun getCoordinator(context: Context): FlashSessionCoordinator {
        val existing = coordinatorInstance
        if (existing != null) return existing
        return synchronized(this) {
            coordinatorInstance ?: createCoordinator(context.applicationContext).also {
                coordinatorInstance = it
            }
        }
    }

    private fun createCoordinator(appContext: Context): FlashSessionCoordinator {
        val engine = JavaFlashEngineAdapter(appContext)
        val settingsRepo = SettingsRepository(appContext)
        val tempFileManager = TempFileManager(appContext)
        val boardCatalogRepo = BoardCatalogRepository(appContext)
        val partitionCsvRepo = PartitionCsvRemoteRepository(appContext)
        val inspector = FirmwareInspector(appContext)
        val planEngine = FlashPlanEngine(appContext)
        val deviceInfoManager = DeviceInfoManager(appContext)
        val privacyConsentManager = PrivacyConsentManager(appContext)
        val supabaseAuthManager = SupabaseAuthManager(appContext)
        val diagnosticsCollector = DiagnosticsCollector(
            context = appContext,
            deviceInfoManager = deviceInfoManager
        )
        val diagnosticsSubmitter = DiagnosticsSubmitter(
            context = appContext,
            privacyConsentManager = privacyConsentManager,
            supabaseAuthManager = supabaseAuthManager,
            diagnosticsCollector = diagnosticsCollector
        )
        return FlashSessionCoordinator(
            appContext = appContext,
            engine = engine,
            settingsRepository = settingsRepo,
            tempFileManager = tempFileManager,
            boardCatalogRepository = boardCatalogRepo,
            partitionCsvRemoteRepository = partitionCsvRepo,
            firmwareInspector = inspector,
            planEngine = planEngine,
            foregroundServiceEnabled = true,
            autoSyncCatalogOnInit = true,
            deviceInfoManager = deviceInfoManager,
            minLaunchDelayMs = 4_000L,
            privacyConsentManager = privacyConsentManager,
            diagnosticsSubmitter = diagnosticsSubmitter
        )
    }
}
