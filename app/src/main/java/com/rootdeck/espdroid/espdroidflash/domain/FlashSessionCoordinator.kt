package com.rootdeck.espdroid.espdroidflash.domain

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.ContextCompat
import com.esp.flash.FlashConfig
import com.esp.flash.FlashErrorCode
import com.esp.flash.FlashException
import com.esp.flash.FlashResult
import com.esp.flash.FlashState
import com.esp.flash.chips.ChipRegistry
import com.esp.flash.image.FirmwareMetadata
import com.esp.flash.partition.PartitionCsvParser
import com.esp.flash.protocol.EspProtocolSession
import com.esp.flash.usb.UsbDeviceInfo
import com.esp.flash.util.FlashLogger
import com.esp.flash.util.LogRedactor
import com.rootdeck.espdroid.espdroidflash.data.BoardCatalogRepository
import com.rootdeck.espdroid.espdroidflash.data.DeviceInfoManager
import com.rootdeck.espdroid.espdroidflash.data.DiagnosticsSubmitter
import com.rootdeck.espdroid.espdroidflash.data.PartitionCsvRemoteRepository
import com.rootdeck.espdroid.espdroidflash.data.PrivacyConsentManager
import com.rootdeck.espdroid.espdroidflash.data.SettingsRepository
import com.rootdeck.espdroid.espdroidflash.data.TempFileManager
import com.rootdeck.espdroid.espdroidflash.service.EspFlashForegroundService
import com.rootdeck.espdroid.espdroidflash.ui.theme.ThemeModePreference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class FlashSessionCoordinator(
    private val appContext: Context,
    private val engine: FlashEngine,
    private val settingsRepository: SettingsRepository,
    private val tempFileManager: TempFileManager,
    private val boardCatalogRepository: BoardCatalogRepository,
    private val partitionCsvRemoteRepository: PartitionCsvRemoteRepository,
    private val firmwareInspector: FirmwareInspector,
    private val planEngine: FlashPlanEngine,
    private val foregroundServiceEnabled: Boolean = true,
    autoSyncCatalogOnInit: Boolean = true,
    private val deviceInfoManager: DeviceInfoManager = DeviceInfoManager(appContext),
    private val minLaunchDelayMs: Long = 4_000L,
    private val nanoClock: () -> Long = { System.nanoTime() },
    private val privacyConsentManager: PrivacyConsentManager = PrivacyConsentManager(appContext),
    private val diagnosticsSubmitter: DiagnosticsSubmitter? = null
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _uiState = MutableStateFlow(
        FlashCoordinatorUiState(
            stage = WorkflowStage.LAUNCH_LOADING,
            otgProbeStatus = OtgProbeStatus.CHECKING,
            consent = ConsentUiState(
                status = ConsentGateStatus.UNCHECKED,
                isPolicyUrlConfigured = true
            ),
            usbHostSupported = deviceInfoManager.hasUsbOtgHostSupport(),
            cacheBytesUsed = tempFileManager.getCacheBytesUsed(),
            availableCacheBytes = tempFileManager.getAvailableCacheBytes()
        )
    )
    val uiState: StateFlow<FlashCoordinatorUiState> = _uiState.asStateFlow()

    private var activeSessionJob: Job? = null
    private var launchGateJob: Job? = null
    private var catalogJob: Job? = null
    private var csvJob: Job? = null

    init {
        tempFileManager.purgeStaleTempFiles()
        refreshCacheMetrics()

        scope.launch {
            settingsRepository.settingsFlow.collectLatest { settings ->
                engine.updateConfig(settings.toFlashConfig())
                updateStateAndReplan { it.copy(settings = settings) }
            }
        }

        scope.launch {
            refreshDevices()
            engine.observeDeviceEvents().collect { event ->
                when (event) {
                    is UsbDeviceEvent.Attached -> {
                        val state = _uiState.value
                        if (state.session.isRunning) {
                            // Never swap selectedDevice or clear detectedChipInfo during an active session
                            refreshDevices(preferredKey = state.selectedDevice?.uniquePortKey)
                        } else {
                            val currentKey = state.selectedDevice?.uniquePortKey
                            refreshDevices(preferredKey = currentKey ?: event.device.uniquePortKey)
                        }
                    }
                    is UsbDeviceEvent.Detached -> {
                        val state = _uiState.value
                        val prevSelected = state.selectedDevice
                        val detachedWasSelected = prevSelected?.uniquePortKey == event.device.uniquePortKey
                        if (state.session.isRunning) {
                            refreshDevices(preferredKey = prevSelected?.uniquePortKey)
                            if (detachedWasSelected) {
                                _uiState.update {
                                    it.copy(
                                        detectedChipInfo = null,
                                        bannerMessage = "USB device detached: ${event.device.displayLabel}"
                                    )
                                }
                            }
                        } else {
                            refreshDevices(
                                preferredKey = if (detachedWasSelected) null else prevSelected?.uniquePortKey,
                                allowReassignWhenMissing = detachedWasSelected
                            )
                            if (detachedWasSelected) {
                                updateStateAndReplan {
                                    it.copy(
                                        detectedChipInfo = null,
                                        bannerMessage = "USB device detached: ${event.device.displayLabel}"
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        scope.launch {
            val existing = engine.getLogs()
            if (existing.isNotEmpty()) {
                _uiState.update { it.copy(logs = existing) }
            }
            engine.observeLogs().collect { entry ->
                _uiState.update { state ->
                    val nextLogs = (state.logs + entry).takeLast(1000)
                    state.copy(logs = nextLogs)
                }
            }
        }

        if (autoSyncCatalogOnInit) {
            startLaunchGate()
        }
    }

    // ---- Screen 1: Launch (>= 4s OTG Gate, device_info.json, Privacy Consent, Catalog Sync) ----

    fun startLaunchGate() {
        launchGateJob?.cancel()
        launchGateJob = scope.launch {
            evaluateGateAndRoute(respectMinLaunchDelay = true)
        }
    }

    fun retryOtgCheck() {
        if (launchGateJob?.isActive == true) return
        launchGateJob = scope.launch {
            evaluateGateAndRoute(respectMinLaunchDelay = false)
        }
    }

    fun preparePrivacyPolicyUri(): Uri = privacyConsentManager.policyUri()

    fun handlePolicyConsentAccepted() {
        scope.launch {
            try {
                completeAcceptedConsentFlow(System.currentTimeMillis())
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                _uiState.update { state ->
                    state.copy(
                        stage = WorkflowStage.PRIVACY_CONSENT,
                        consent = state.consent.copy(
                            status = ConsentGateStatus.REJECTED_OR_DECLINED,
                            isPolicyUrlConfigured = true,
                            statusMessage = null,
                            errorMessage = "Could not save the consent receipt to Downloads. ${t.message ?: "Check storage access and available space, then try again."}"
                        )
                    )
                }
            }
        }
    }

    fun restorePrivacyConsentReceipt(uri: Uri) {
        scope.launch {
            try {
                val restored = privacyConsentManager.restoreAcceptedConsentFromUri(uri)
                val acceptedAt = PrivacyConsentManager.epochMillisFromUtcTimestamp(restored.timestampUtc)
                    ?: System.currentTimeMillis()
                settingsRepository.setTermsAccepted(true, acceptedAtEpochMs = acceptedAt)
                _uiState.update { state ->
                    state.copy(
                        consent = state.consent.copy(
                            status = ConsentGateStatus.ACCEPTED,
                            isPolicyUrlConfigured = true,
                            statusMessage = "Previous consent receipt restored",
                            errorMessage = null
                        )
                    )
                }
                loadBoardCatalogAsync(forceRefresh = false)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                _uiState.update { state ->
                    state.copy(
                        stage = WorkflowStage.PRIVACY_CONSENT,
                        consent = state.consent.copy(
                            status = ConsentGateStatus.REJECTED_OR_DECLINED,
                            errorMessage = t.message ?: "The selected consent receipt could not be validated."
                        )
                    )
                }
            }
        }
    }

    fun handleConsentDismissedWithoutAccepting() {
        _uiState.update {
            it.copy(
                stage = WorkflowStage.PRIVACY_CONSENT,
                consent = it.consent.copy(
                    status = ConsentGateStatus.AWAITING_ACTION,
                    isPolicyUrlConfigured = true,
                    statusMessage = "Privacy Policy acceptance is required before continuing.",
                    errorMessage = null
                )
            )
        }
    }

    fun openPrivacyPolicyAndTerms() {
        if (!deviceInfoManager.hasUsbOtgHostSupport()) {
            _uiState.update {
                it.copy(
                    stage = WorkflowStage.OTG_UNAVAILABLE,
                    otgProbeStatus = OtgProbeStatus.UNAVAILABLE,
                    usbHostSupported = false
                )
            }
            return
        }
        _uiState.update {
            it.copy(
                consent = it.consent.copy(
                    status = ConsentGateStatus.AWAITING_ACTION,
                    isPolicyUrlConfigured = true,
                    statusMessage = "Loading the official Privacy Policy & Terms…",
                    errorMessage = null
                )
            )
        }
    }

    private suspend fun completeAcceptedConsentFlow(acceptedAtEpochMs: Long) {
        // Consent is a legal/privacy choice and must be recorded even when no OTG
        // adapter is currently connected or the device cannot expose USB host mode.
        withContext(Dispatchers.IO) { privacyConsentManager.recordAcceptedConsent(acceptedAtEpochMs) }
        settingsRepository.setTermsAccepted(true, acceptedAtEpochMs = acceptedAtEpochMs)

        val otgAvailable = withContext(Dispatchers.IO) {
            deviceInfoManager.hasUsbOtgHostSupport()
        }
        if (!otgAvailable) {
            _uiState.update { state ->
                state.copy(
                    stage = WorkflowStage.OTG_UNAVAILABLE,
                    otgProbeStatus = OtgProbeStatus.UNAVAILABLE,
                    usbHostSupported = false,
                    consent = state.consent.copy(
                        status = ConsentGateStatus.ACCEPTED,
                        isPolicyUrlConfigured = true,
                        statusMessage = "Privacy Policy accepted and receipt saved.",
                        errorMessage = null
                    )
                )
            }
            return
        }

        val infoResult = if (!_uiState.value.deviceInfoWritten) {
            withContext(Dispatchers.IO) { deviceInfoManager.writeDeviceInfoJson() }
        } else {
            null
        }
        _uiState.update { state ->
            state.copy(
                stage = WorkflowStage.LAUNCH_LOADING,
                otgProbeStatus = OtgProbeStatus.AVAILABLE,
                usbHostSupported = true,
                deviceInfoWritten = state.deviceInfoWritten || (infoResult?.isSuccess == true),
                deviceInfoWriteError = infoResult?.exceptionOrNull()?.message ?: state.deviceInfoWriteError,
                launchStatusMessage = "Loading board catalog…",
                consent = state.consent.copy(
                    status = ConsentGateStatus.ACCEPTED,
                    isPolicyUrlConfigured = true,
                    statusMessage = "Terms accepted",
                    errorMessage = null
                )
            )
        }
        launchConsentGatedDiagnosticsAsync()
        startCatalogSyncInternal(forceRefresh = false)
    }

    private fun launchConsentGatedDiagnosticsAsync() {
        val submitter = diagnosticsSubmitter ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { submitter.submitIfConsented() }
        }
    }

    private suspend fun evaluateGateAndRoute(respectMinLaunchDelay: Boolean) {
        val startNanos = nanoClock()
        _uiState.update {
            it.copy(
                stage = WorkflowStage.LAUNCH_LOADING,
                otgProbeStatus = OtgProbeStatus.CHECKING,
                launchStatusMessage = "Checking USB OTG access…",
                consent = it.consent.copy(isPolicyUrlConfigured = true)
            )
        }

        val probeDeferred = scope.async(Dispatchers.IO) {
            val hasOtg = deviceInfoManager.hasUsbOtgHostSupport()
            val deviceInfoRes = if (hasOtg) {
                deviceInfoManager.writeDeviceInfoJson()
            } else {
                null
            }
            hasOtg to deviceInfoRes
        }
        val consentRecord = privacyConsentManager.currentConsentRecord()
        val hasValidPrivacyConsent = consentRecord.isValidForCurrentVersion
        if (hasValidPrivacyConsent) {
            val acceptedAt = PrivacyConsentManager.epochMillisFromUtcTimestamp(consentRecord.timestampUtc)
                ?: System.currentTimeMillis()
            settingsRepository.setTermsAccepted(true, acceptedAtEpochMs = acceptedAt)
        }
        val (otgAvailable, deviceInfoResult) = probeDeferred.await()

        if (respectMinLaunchDelay && minLaunchDelayMs > 0L) {
            val elapsedMs = ((nanoClock() - startNanos) / 1_000_000L).coerceAtLeast(0L)
            val remainingMs = minLaunchDelayMs - elapsedMs
            if (remainingMs > 0L) {
                withContext(Dispatchers.Default) {
                    delay(remainingMs)
                }
            }
        }

        if (!otgAvailable) {
            _uiState.update { state ->
                state.copy(
                    stage = WorkflowStage.OTG_UNAVAILABLE,
                    otgProbeStatus = OtgProbeStatus.UNAVAILABLE,
                    usbHostSupported = false,
                    deviceInfoWritten = false,
                    deviceInfoWriteError = null,
                    launchStatusMessage = "USB OTG Host is not available on this device.",
                    consent = state.consent.copy(isPolicyUrlConfigured = true)
                )
            }
            return
        }

        val infoWritten = deviceInfoResult?.isSuccess == true
        val infoError = deviceInfoResult?.exceptionOrNull()?.message

        if (!hasValidPrivacyConsent) {
            _uiState.update { state ->
                state.copy(
                    stage = WorkflowStage.PRIVACY_CONSENT,
                    otgProbeStatus = OtgProbeStatus.AVAILABLE,
                    usbHostSupported = true,
                    deviceInfoWritten = infoWritten,
                    deviceInfoWriteError = infoError,
                    launchStatusMessage = "Privacy Policy & Terms acceptance required.",
                    consent = ConsentUiState(
                        status = ConsentGateStatus.AWAITING_ACTION,
                        isPolicyUrlConfigured = true,
                        statusMessage = null,
                        errorMessage = null
                    )
                )
            }
            return
        }

        _uiState.update { state ->
            state.copy(
                otgProbeStatus = OtgProbeStatus.AVAILABLE,
                usbHostSupported = true,
                deviceInfoWritten = infoWritten,
                deviceInfoWriteError = infoError,
                launchStatusMessage = "Checking board list…",
                consent = ConsentUiState(
                    status = ConsentGateStatus.ACCEPTED,
                    isPolicyUrlConfigured = true
                )
            )
        }
        launchConsentGatedDiagnosticsAsync()
        startCatalogSyncInternal(forceRefresh = false)
    }

    fun loadBoardCatalogAsync(forceRefresh: Boolean = false) {
        catalogJob?.cancel()
        catalogJob = scope.launch {
            val otgAvailable = withContext(Dispatchers.IO) { deviceInfoManager.hasUsbOtgHostSupport() }
            if (!otgAvailable) {
                _uiState.update {
                    it.copy(
                        stage = WorkflowStage.OTG_UNAVAILABLE,
                        otgProbeStatus = OtgProbeStatus.UNAVAILABLE,
                        usbHostSupported = false,
                        launchStatusMessage = "USB OTG Host is not available on this device."
                    )
                }
                return@launch
            }
            val consentRecord = privacyConsentManager.currentConsentRecord()
            val hasValidPrivacyConsent = consentRecord.isValidForCurrentVersion
            if (hasValidPrivacyConsent) {
                val acceptedAt = PrivacyConsentManager.epochMillisFromUtcTimestamp(consentRecord.timestampUtc)
                    ?: System.currentTimeMillis()
                settingsRepository.setTermsAccepted(true, acceptedAtEpochMs = acceptedAt)
            }
            if (!hasValidPrivacyConsent) {
                _uiState.update { state ->
                    state.copy(
                        stage = WorkflowStage.PRIVACY_CONSENT,
                        otgProbeStatus = OtgProbeStatus.AVAILABLE,
                        usbHostSupported = true,
                        consent = ConsentUiState(
                            status = ConsentGateStatus.AWAITING_ACTION,
                            isPolicyUrlConfigured = true
                        )
                    )
                }
                return@launch
            }
            executeCatalogLoad(forceRefresh = forceRefresh)
        }
    }

    private fun startCatalogSyncInternal(forceRefresh: Boolean) {
        catalogJob?.cancel()
        catalogJob = scope.launch {
            executeCatalogLoad(forceRefresh = forceRefresh)
        }
    }

    private suspend fun executeCatalogLoad(forceRefresh: Boolean) {
        val hadProfiles = _uiState.value.catalog.profiles.isNotEmpty()
        _uiState.update { state ->
            state.copy(
                stage = if (hadProfiles) state.stage else WorkflowStage.LAUNCH_LOADING,
                launchStatusMessage = if (forceRefresh) "Updating board list…" else "Checking board list…",
                catalog = state.catalog.copy(
                    isLoading = true,
                    statusSubtitle = if (forceRefresh) {
                        "Updating board list…"
                    } else {
                        "Checking board list…"
                    },
                    errorMessage = null
                )
            )
        }

        val outcome = boardCatalogRepository.loadCatalogAsync(forceRefresh = forceRefresh)
        outcome.onSuccess { res ->
            updateStateAndReplan { state ->
                val prevSelection = state.selectedBoardProfile
                val retainedSelection = prevSelection?.let { prev ->
                    res.profiles.firstOrNull { it.id == prev.id }
                }
                val selectionLostMessage = if (prevSelection != null && retainedSelection == null) {
                    "Previously selected board '${prevSelection.boardName}' (${prevSelection.flashSizeMb} MB) is no longer in the updated board list. Please select a board."
                } else {
                    null
                }
                val nextStage = when {
                    state.stage == WorkflowStage.LAUNCH_LOADING -> WorkflowStage.CHIP_SELECTION
                    prevSelection != null && retainedSelection == null -> WorkflowStage.CHIP_SELECTION
                    else -> state.stage
                }
                val fetchedDateStr = res.fetchedAtEpochMs?.let { ts ->
                    SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ts))
                }
                val subtitle = when (res.sourceKind) {
                    CatalogSourceKind.REMOTE -> "${res.profiles.size} boards synced"
                    CatalogSourceKind.CACHED_FRESH -> "${res.profiles.size} boards (saved list)"
                    CatalogSourceKind.CACHE_NOT_MODIFIED -> "${res.profiles.size} boards verified"
                    CatalogSourceKind.CACHE_FALLBACK -> "Offline — using saved board list"
                    CatalogSourceKind.BUNDLED_FALLBACK -> "Offline — using saved board list"
                }
                val fallbackNotice = res.nonFatalError?.let {
                    val dateSuffix = fetchedDateStr?.let { " ($it)" } ?: ""
                    "Offline — using saved board list$dateSuffix"
                }
                state.copy(
                    stage = nextStage,
                    selectedBoardProfile = retainedSelection,
                    bannerMessage = selectionLostMessage ?: fallbackNotice ?: state.bannerMessage,
                    catalog = state.catalog.copy(
                        isLoading = false,
                        statusSubtitle = subtitle,
                        errorMessage = res.nonFatalError,
                        sourceKind = res.sourceKind,
                        sourceUrl = res.sourceUrl,
                        lastFetchedEpochMs = res.fetchedAtEpochMs,
                        profiles = res.profiles
                    )
                )
            }
        }.onFailure { err ->
            _uiState.update { state ->
                state.copy(
                    stage = if (hadProfiles) state.stage else WorkflowStage.LAUNCH_LOADING,
                    catalog = state.catalog.copy(
                        isLoading = false,
                        statusSubtitle = "Failed to load board catalog.",
                        errorMessage = err.message ?: "Unable to fetch or parse board catalog."
                    )
                )
            }
        }
    }

    fun useBundledCatalogNow() {
        catalogJob?.cancel()
        catalogJob = scope.launch {
            val res = boardCatalogRepository.loadBundledFallbackOnly()
            res.onSuccess { ok ->
                updateStateAndReplan { state ->
                    state.copy(
                        stage = WorkflowStage.CHIP_SELECTION,
                        catalog = state.catalog.copy(
                            isLoading = false,
                            statusSubtitle = "${ok.profiles.size} board profiles loaded from bundled asset",
                            errorMessage = null,
                            sourceKind = ok.sourceKind,
                            sourceUrl = ok.sourceUrl,
                            lastFetchedEpochMs = null,
                            profiles = ok.profiles
                        )
                    )
                }
            }.onFailure { err ->
                _uiState.update { state ->
                    state.copy(
                        catalog = state.catalog.copy(
                            isLoading = false,
                            errorMessage = err.message ?: "Bundled catalog asset failed validation."
                        )
                    )
                }
            }
        }
    }

    // ---- Screen 2: Chip / Board Selection ----

    fun updateBoardSearchQuery(query: String) {
        _uiState.update { it.copy(boardSearchQuery = query) }
    }

    fun selectBoardProfile(profile: BoardProfile) {
        val current = _uiState.value
        if (current.selectedBoardProfile?.id == profile.id) {
            val csv = current.partitionCsv
            val alreadyTracked = csv.forBoardId == profile.id &&
                (csv.isLoading || csv.parsedTable != null || csv.errorMessage != null)
            if (!alreadyTracked) {
                loadDefaultPartitionCsv(forceReload = false)
            }
            return
        }

        csvJob?.cancel()
        val cap = ChipRegistry.getDefault().findByName(profile.chip)
        val defaultTableOffset = cap?.let { "0x${it.defaultPartitionTableOffset.toString(16).uppercase(Locale.US)}" } ?: "0x8000"
        updateStateAndReplan { state ->
            state.copy(
                selectedBoardProfile = profile,
                partitionTableOffsetHex = defaultTableOffset,
                binRows = state.binRows.map { row ->
                    row.copy(assignedPartitionName = null)
                },
                partitionCsv = PartitionCsvUiState(
                    forBoardId = profile.id,
                    isLoading = true
                )
            )
        }
        loadDefaultPartitionCsv(forceReload = false)
    }

    fun continueToFlashConfigurationFromBoard() {
        val state = _uiState.value
        val board = state.selectedBoardProfile ?: return
        val csv = state.partitionCsv
        val csvTerminal = csv.forBoardId == board.id &&
            !csv.isLoading &&
            (csv.parsedTable != null || csv.errorMessage != null)
        if (!csvTerminal) return
        val cap = ChipRegistry.getDefault().findByName(board.chip)
        val defaultTableOffset = cap?.let { "0x${it.defaultPartitionTableOffset.toString(16).uppercase(Locale.US)}" } ?: "0x8000"
        updateStateAndReplan { s ->
            s.copy(
                stage = WorkflowStage.FLASH_CONFIGURATION,
                partitionTableOffsetHex = s.partitionTableOffsetHex.ifBlank { defaultTableOffset },
                bannerMessage = null
            )
        }
    }

    @Deprecated("Workflow proceeds directly from board selection to unified Flash Configuration", ReplaceWith("continueToFlashConfigurationFromBoard()"))
    fun continueToBinSelection() {
        continueToFlashConfigurationFromBoard()
    }

    fun backToChipSelection() {
        if (_uiState.value.session.isRunning) return
        _uiState.update { it.copy(stage = WorkflowStage.CHIP_SELECTION) }
    }

    // ---- Screen 3/4: Unified Firmware Selection & Flash Configuration ----

    fun continueToFlashConfiguration() {
        if (_uiState.value.binRows.none { it.enabled }) return
        updateStateAndReplan { state ->
            state.copy(
                stage = WorkflowStage.FLASH_CONFIGURATION,
                bannerMessage = null
            )
        }
    }

    fun backToBinSelection() {
        backToChipSelection()
    }

    // ---- Screen 4: USB Devices & Default Partition CSV ----

    fun refreshDevices(
        preferredKey: String? = null,
        allowReassignWhenMissing: Boolean = false
    ) {
        scope.launch {
            val devices = engine.getConnectedDevices()
            updateStateAndReplan { state ->
                if (state.session.isRunning) {
                    // Preserve active selectedDevice and detectedChipInfo while a USB session is active
                    val updatedSelected = state.selectedDevice?.let { current ->
                        UsbDeviceInfo.findLogicalMatch(devices, current, preferredKey = current.uniquePortKey)
                            ?: current
                    }
                    state.copy(
                        connectedDevices = devices,
                        selectedDevice = updatedSelected
                    )
                } else {
                    val chosen = when {
                        preferredKey != null -> {
                            UsbDeviceInfo.findLogicalMatch(
                                devices = devices,
                                target = state.selectedDevice,
                                preferredKey = preferredKey
                            ) ?: devices.firstOrNull()
                        }
                        allowReassignWhenMissing -> {
                            devices.firstOrNull()
                        }
                        else -> {
                            UsbDeviceInfo.findLogicalMatch(
                                devices = devices,
                                target = state.selectedDevice
                            ) ?: devices.firstOrNull()
                        }
                    }
                    val sameChipDevice = chosen != null && chosen.uniquePortKey == state.selectedDevice?.uniquePortKey
                    state.copy(
                        connectedDevices = devices,
                        selectedDevice = chosen,
                        detectedChipInfo = if (sameChipDevice) state.detectedChipInfo else null
                    )
                }
            }
        }
    }

    fun selectDevice(device: UsbDeviceInfo) {
        updateStateAndReplan {
            val same = it.selectedDevice?.uniquePortKey == device.uniquePortKey
            it.copy(
                selectedDevice = device,
                detectedChipInfo = if (same) it.detectedChipInfo else null
            )
        }
    }

    fun requestUsbPermission(device: UsbDeviceInfo) {
        scope.launch {
            val granted = engine.requestUsbPermission(device)
            refreshDevices(preferredKey = device.uniquePortKey)
            _uiState.update {
                it.copy(
                    bannerMessage = if (granted) {
                        "USB permission granted for ${device.displayLabel}."
                    } else {
                        "USB permission denied for ${device.displayLabel}."
                    }
                )
            }
        }
    }

    fun loadDefaultPartitionCsv(forceReload: Boolean = false) {
        val targetProfile = _uiState.value.selectedBoardProfile ?: return
        val currentCsv = _uiState.value.partitionCsv
        if (!forceReload && currentCsv.forBoardId == targetProfile.id) {
            if (csvJob?.isActive == true) return
            if (currentCsv.parsedTable != null) return
        }

        csvJob?.cancel()
        csvJob = scope.launch {
            _uiState.update { state ->
                if (state.selectedBoardProfile?.id != targetProfile.id) {
                    return@update state
                }
                state.copy(
                    partitionCsv = PartitionCsvUiState(
                        forBoardId = targetProfile.id,
                        isLoading = true,
                        errorMessage = null
                    )
                )
            }
            val tableOffset = FlashPlanEngine.parseHexAddress(_uiState.value.partitionTableOffsetHex) ?: 0x8000L
            val result = partitionCsvRemoteRepository.loadBoardPartitionCsv(
                profile = targetProfile,
                partitionTableOffset = tableOffset,
                forceRefresh = forceReload
            )
            result.onSuccess { res ->
                updateStateAndReplan { state ->
                    if (state.selectedBoardProfile?.id != targetProfile.id) {
                        return@updateStateAndReplan state
                    }
                    state.copy(
                        partitionCsv = PartitionCsvUiState(
                            forBoardId = targetProfile.id,
                            isLoading = false,
                            fileName = res.fileName,
                            sourceUrl = res.sourceUrl,
                            csvText = res.csvText,
                            parsedTable = res.parsedTable,
                            isCached = res.isFromCache,
                            isBundledFallback = res.isBundledFallback,
                            loadedAtEpochMs = res.fetchedAtEpochMs,
                            errorMessage = null
                        )
                    )
                }
            }.onFailure { err ->
                updateStateAndReplan { state ->
                    if (state.selectedBoardProfile?.id != targetProfile.id) {
                        return@updateStateAndReplan state
                    }
                    state.copy(
                        partitionCsv = PartitionCsvUiState(
                            forBoardId = targetProfile.id,
                            isLoading = false,
                            fileName = PartitionCsvRemoteRepository.deriveCsvFileName(targetProfile.fileLink),
                            sourceUrl = targetProfile.fileLink,
                            parsedTable = null,
                            isCached = false,
                            isBundledFallback = false,
                            errorMessage = err.message ?: "Unable to download partition CSV."
                        )
                    )
                }
            }
        }
    }

    fun loadPartitionCsvUri(uri: Uri) {
        val board = _uiState.value.selectedBoardProfile ?: return
        scope.launch {
            val offset = FlashPlanEngine.parseHexAddress(_uiState.value.partitionTableOffsetHex) ?: 0x8000L
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val text = appContext.contentResolver.openInputStream(uri)?.use { stream ->
                        val output = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        var total = 0
                        while (true) {
                            val count = stream.read(buffer)
                            if (count < 0) break
                            total += count
                            require(total <= 128 * 1024) { "Partition CSV exceeds the 128 KB safety limit." }
                            output.write(buffer, 0, count)
                        }
                        output.toString(Charsets.UTF_8.name())
                    } ?: error("Unable to open the selected CSV file.")
                    val displayName = appContext.contentResolver.query(
                        uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0) else null
                    }?.takeIf { it.isNotBlank() } ?: "custom-partitions.csv"
                    require(displayName.endsWith(".csv", ignoreCase = true)) {
                        "Select a .csv partition table file."
                    }
                    val parsed = PartitionCsvParser.parse(text, offset)
                    Triple(text, parsed, displayName)
                }
            }
            result.onSuccess { (text, parsed, name) ->
                updateStateAndReplan { state ->
                    if (state.selectedBoardProfile?.id != board.id) return@updateStateAndReplan state
                    state.copy(
                        partitionCsv = PartitionCsvUiState(
                            forBoardId = board.id,
                            isLoading = false,
                            fileName = name,
                            csvText = text,
                            parsedTable = parsed,
                            isCached = false,
                            isBundledFallback = false,
                            loadedAtEpochMs = System.currentTimeMillis()
                        ),
                        bannerMessage = null
                    )
                }
            }.onFailure { error ->
                _uiState.update { it.copy(bannerMessage = "Unable to load partition CSV: ${error.message ?: "Invalid CSV file."}") }
            }
        }
    }

    fun updatePartitionTableOffsetHex(hex: String) {
        updateStateAndReplan { state ->
            state.copy(partitionTableOffsetHex = hex)
        }
    }

    // ---- Screen 3 & 4: BIN File Rows & Start/End Addresses ----

    fun addBinUris(uris: List<Uri>, allowDuplicate: Boolean = false) {
        if (uris.isEmpty()) return
        scope.launch {
            val tableOffset = FlashPlanEngine.parseHexAddress(_uiState.value.partitionTableOffsetHex) ?: 0x8000L
            val existingUriStrings = _uiState.value.binRows.map { it.file.uriString }.toMutableSet()
            val added = mutableListOf<BinEntryRow>()
            val rejectedMessages = mutableListOf<String>()
            var skippedDuplicates = 0

            for (uri in uris) {
                val uriKey = uri.toString()
                if (!allowDuplicate && uriKey in existingUriStrings) {
                    skippedDuplicates++
                    continue
                }
                val res = firmwareInspector.inspectBinaryUri(uri, tableOffset)
                res.onSuccess { inspected ->
                    existingUriStrings.add(uriKey)
                    added += BinEntryRow(
                        id = UUID.randomUUID().toString(),
                        enabled = true,
                        file = inspected
                    )
                }.onFailure { err ->
                    rejectedMessages += err.message ?: "Selected file is not a .bin firmware image."
                }
            }

            updateStateAndReplan { state ->
                val notes = mutableListOf<String>()
                if (added.isNotEmpty() && (rejectedMessages.isNotEmpty() || skippedDuplicates > 0)) {
                    notes += "Added ${added.size} valid .bin file(s)."
                }
                if (skippedDuplicates > 0) {
                    notes += "Skipped $skippedDuplicates duplicate file selection(s)."
                }
                if (rejectedMessages.isNotEmpty()) {
                    notes += rejectedMessages
                }
                val banner = if (notes.isNotEmpty()) notes.joinToString("\n") else state.bannerMessage
                state.copy(
                    binRows = state.binRows + added,
                    bannerMessage = banner
                )
            }
        }
    }

    internal fun addInspectedFile(file: InspectedFile) {
        val extErr = firmwareInspector.validateBinExtension(file.displayName)
        if (extErr != null) {
            _uiState.update { it.copy(bannerMessage = extErr) }
            return
        }
        val row = BinEntryRow(
            id = UUID.randomUUID().toString(),
            enabled = true,
            file = file
        )
        updateStateAndReplan { state ->
            state.copy(binRows = state.binRows + row)
        }
    }

    fun toggleBinRowEnabled(rowId: String, enabled: Boolean) {
        updateStateAndReplan { state ->
            state.copy(
                binRows = state.binRows.map { row ->
                    if (row.id == rowId) row.copy(enabled = enabled) else row
                }
            )
        }
    }

    fun updateBinRowStartHex(rowId: String, startHexInput: String) {
        updateStateAndReplan { state ->
            state.copy(
                binRows = state.binRows.map { row ->
                    if (row.id != rowId) {
                        row
                    } else {
                        val parsedStart = FlashPlanEngine.parseHexAddress(startHexInput)
                        val autoEndLong = if (parsedStart != null && row.file.byteSize > 0L && !row.userEditedEnd) {
                            runCatching { Math.addExact(parsedStart, row.file.byteSize) }.getOrNull()
                                ?.takeIf { it <= 0xFFFFFFFFL }
                        } else {
                            null
                        }
                        val autoEnd = autoEndLong?.let { FlashPlanEngine.formatHex(it) } ?: row.endOffsetExclusiveHex
                        row.copy(
                            startOffsetHex = startHexInput,
                            endOffsetExclusiveHex = autoEnd
                        )
                    }
                }
            )
        }
    }

    fun normalizeBinRowHexFields(rowId: String) {
        updateStateAndReplan { state ->
            state.copy(
                binRows = state.binRows.map { row ->
                    if (row.id != rowId) {
                        row
                    } else {
                        val normStart = FlashPlanEngine.normalizeHexInput(row.startOffsetHex)
                        val parsedStart = FlashPlanEngine.parseHexAddress(normStart)
                        val autoEndLong = if (row.endOffsetExclusiveHex.isBlank() && parsedStart != null && row.file.byteSize > 0L) {
                            runCatching { Math.addExact(parsedStart, row.file.byteSize) }.getOrNull()
                                ?.takeIf { it <= 0xFFFFFFFFL }
                        } else {
                            null
                        }
                        val normEnd = autoEndLong?.let { FlashPlanEngine.formatHex(it) }
                            ?: FlashPlanEngine.normalizeHexInput(row.endOffsetExclusiveHex)
                        row.copy(
                            startOffsetHex = normStart,
                            endOffsetExclusiveHex = normEnd
                        )
                    }
                }
            )
        }
    }

    fun updateBinRowEndHex(rowId: String, endHexInput: String) {
        updateStateAndReplan { state ->
            state.copy(
                binRows = state.binRows.map { row ->
                    if (row.id == rowId) {
                        row.copy(
                            endOffsetExclusiveHex = endHexInput,
                            userEditedEnd = endHexInput.isNotBlank()
                        )
                    } else {
                        row
                    }
                }
            )
        }
    }

    fun syncRowEndToFileSize(rowId: String) {
        updateStateAndReplan { state ->
            state.copy(
                binRows = state.binRows.map { row ->
                    if (row.id != rowId) {
                        row
                    } else {
                        val parsedStart = FlashPlanEngine.parseHexAddress(row.startOffsetHex)
                        val exactEnd = if (parsedStart != null && row.file.byteSize > 0L) {
                            runCatching { Math.addExact(parsedStart, row.file.byteSize) }.getOrNull()
                                ?.takeIf { it <= 0xFFFFFFFFL }
                        } else {
                            null
                        }
                        if (parsedStart != null && exactEnd != null) {
                            row.copy(
                                startOffsetHex = FlashPlanEngine.formatHex(parsedStart),
                                endOffsetExclusiveHex = FlashPlanEngine.formatHex(exactEnd),
                                userEditedEnd = false
                            )
                        } else {
                            row
                        }
                    }
                }
            )
        }
    }

    fun assignRowPartition(rowId: String, partitionName: String?) {
        val parsedTable = _uiState.value.partitionCsv.parsedTable
        updateStateAndReplan { state ->
            state.copy(
                binRows = state.binRows.map { row ->
                    if (row.id != rowId) {
                        row
                    } else if (partitionName == null || parsedTable == null) {
                        row.copy(assignedPartitionName = null)
                    } else {
                        val part = parsedTable.entries.firstOrNull {
                            it.name.equals(partitionName, ignoreCase = true)
                        }
                        if (part != null) {
                            val startHex = FlashPlanEngine.formatHex(part.offset)
                            val exactEnd = if (row.file.byteSize > 0L) {
                                runCatching { Math.addExact(part.offset, row.file.byteSize) }.getOrNull()
                                    ?.takeIf { it <= 0xFFFFFFFFL }
                            } else {
                                null
                            }
                            val endHex = exactEnd?.let { FlashPlanEngine.formatHex(it) } ?: row.endOffsetExclusiveHex
                            row.copy(
                                assignedPartitionName = part.name,
                                startOffsetHex = startHex,
                                endOffsetExclusiveHex = endHex,
                                userEditedEnd = false
                            )
                        } else {
                            row.copy(assignedPartitionName = null)
                        }
                    }
                }
            )
        }
    }

    fun removeBinRow(rowId: String) {
        updateStateAndReplan { state ->
            state.copy(binRows = state.binRows.filterNot { it.id == rowId })
        }
    }

    // ---- Flash Operations (Screen 5 Flashing -> Screen 6 Result) ----

    fun identifyConnectedChip() {
        val device = _uiState.value.selectedDevice
        if (device == null) {
            _uiState.update { it.copy(bannerMessage = "Connect a USB OTG ESP32 device first.") }
            return
        }
        if (_uiState.value.session.isRunning) {
            _uiState.update { it.copy(bannerMessage = "Another session is already running.") }
            return
        }
        activeSessionJob = scope.launch {
            _uiState.update {
                it.copy(
                    session = ActiveSessionUi(
                        operation = ActiveOperationKind.IDENTIFYING,
                        flashState = FlashState.USB_PERMISSION,
                        isRunning = true
                    ),
                    bannerMessage = null
                )
            }
            if (!ensureUsbPermissionBeforeService(device)) {
                val denied = FlashException(
                    FlashErrorCode.USB_PERMISSION_DENIED,
                    "USB permission denied for ${device.displayLabel}."
                )
                _uiState.update {
                    it.copy(
                        session = ActiveSessionUi(
                            operation = ActiveOperationKind.IDENTIFYING,
                            flashState = FlashState.FAILED,
                            isRunning = false,
                            error = denied
                        ),
                        bannerMessage = denied.description
                    )
                }
                return@launch
            }
            _uiState.update {
                it.copy(session = it.session.copy(flashState = FlashState.CHIP_DETECTION))
            }
            startForegroundServiceSafely()
            try {
                val res = engine.identifyChip(device)
                res.onSuccess { chipInfo ->
                    updateStateAndReplan { state ->
                        state.copy(
                            detectedChipInfo = chipInfo,
                            session = ActiveSessionUi(
                                operation = ActiveOperationKind.IDENTIFYING,
                                flashState = FlashState.COMPLETED,
                                isRunning = false
                            ),
                            bannerMessage = "Identified ${chipInfo.chipName} (${chipInfo.architecture})"
                        )
                    }
                }.onFailure { err ->
                    val fe = enrichFailureAdvice(
                        err as? FlashException
                            ?: FlashException(FlashErrorCode.INTERNAL_ERROR, err.message ?: "Identify failed", err),
                        _uiState.value
                    )
                    _uiState.update {
                        it.copy(
                            session = ActiveSessionUi(
                                operation = ActiveOperationKind.IDENTIFYING,
                                flashState = FlashState.FAILED,
                                isRunning = false,
                                error = fe
                            ),
                            bannerMessage = fe.description
                        )
                    }
                }
            } finally {
                stopForegroundServiceSafely()
                refreshDevices(preferredKey = device.uniquePortKey)
            }
        }
    }

    fun pulseManualReset(holdBootPin: Boolean) {
        val device = _uiState.value.selectedDevice
        if (device == null) {
            _uiState.update { it.copy(bannerMessage = "Connect a USB OTG ESP32 device first.") }
            return
        }
        if (_uiState.value.session.isRunning) {
            _uiState.update { it.copy(bannerMessage = "Wait for the active flash session to finish first.") }
            return
        }
        scope.launch {
            if (!ensureUsbPermissionBeforeService(device)) {
                _uiState.update {
                    it.copy(bannerMessage = "USB permission denied for ${device.displayLabel}.")
                }
                return@launch
            }
            val result = engine.pulseManualReset(device, holdBootPin)
            result.onSuccess {
                _uiState.update {
                    it.copy(
                        bannerMessage = if (holdBootPin) {
                            "Manual BOOT + EN bootloader pulse sent to ${device.displayLabel}."
                        } else {
                            "Manual EN/RST pulse sent to ${device.displayLabel}."
                        }
                    )
                }
            }.onFailure { err ->
                val fe = err as? FlashException
                _uiState.update {
                    it.copy(bannerMessage = fe?.description ?: err.message ?: "Manual reset pulse failed.")
                }
            }
        }
    }

    fun startFlash() {
        executeFlashOrVerify(verifyOnly = false)
    }

    fun startVerifyOnly() {
        executeFlashOrVerify(verifyOnly = true)
    }

    private fun executeFlashOrVerify(verifyOnly: Boolean) {
        val state = _uiState.value
        if (state.session.isRunning || activeSessionJob?.isActive == true) {
            _uiState.update { it.copy(bannerMessage = "Another session is already active.") }
            return
        }
        val eval = planEngine.evaluate(state, tempFileManager.getAvailableCacheBytes())
        val initialRequest = eval.flashRequest
        if (!eval.preflightReport.canFlash || initialRequest == null) {
            updateStateAndReplan { it }
            _uiState.update {
                it.copy(
                    bannerMessage = eval.preflightReport.blockingReasons.firstOrNull()
                        ?: "Resolve all blocking preflight items before flashing."
                )
            }
            return
        }

        val opKind = if (verifyOnly) ActiveOperationKind.VERIFYING else ActiveOperationKind.FLASHING
        activeSessionJob = scope.launch {
            val latestState = _uiState.value
            val inaccessibleErrors = LinkedHashMap<String, String>()
            for (row in latestState.binRows) {
                if (!row.enabled) continue
                val accessErr = firmwareInspector.verifyUriAccessible(row.file.uriString)
                if (accessErr != null) {
                    inaccessibleErrors[row.id] = accessErr
                }
            }
            if (inaccessibleErrors.isNotEmpty()) {
                val firstErrRow = latestState.binRows.firstOrNull { it.id in inaccessibleErrors }
                val firstErrMsg = firstErrRow?.let { "${it.file.displayName}: ${inaccessibleErrors[it.id]}" }
                    ?: inaccessibleErrors.values.first()
                updateStateAndReplan { s ->
                    s.copy(
                        stage = WorkflowStage.FLASH_CONFIGURATION,
                        binRows = s.binRows.map { r ->
                            val err = inaccessibleErrors[r.id]
                            if (err != null) {
                                r.copy(file = r.file.copy(inspectionError = err))
                            } else {
                                r
                            }
                        },
                        bannerMessage = firstErrMsg
                    )
                }
                return@launch
            }

            val reEvaluated = planEngine.evaluate(_uiState.value, tempFileManager.getAvailableCacheBytes())
            val request = reEvaluated.flashRequest
            if (!reEvaluated.preflightReport.canFlash || request == null) {
                updateStateAndReplan {
                    it.copy(
                        stage = WorkflowStage.FLASH_CONFIGURATION,
                        bannerMessage = reEvaluated.preflightReport.blockingReasons.firstOrNull()
                            ?: "Resolve all blocking preflight items before flashing."
                    )
                }
                return@launch
            }

            _uiState.update {
                it.copy(
                    stage = WorkflowStage.FLASHING,
                    session = ActiveSessionUi(
                        operation = opKind,
                        flashState = FlashState.USB_PERMISSION,
                        isRunning = true
                    ),
                    bannerMessage = null
                )
            }
            if (!ensureUsbPermissionBeforeService(request.device)) {
                val denied = FlashException(
                    FlashErrorCode.USB_PERMISSION_DENIED,
                    "USB permission denied for ${request.device.displayLabel}."
                )
                _uiState.update {
                    it.copy(
                        stage = WorkflowStage.RESULT,
                        session = ActiveSessionUi(
                            operation = opKind,
                            flashState = FlashState.FAILED,
                            isRunning = false,
                            error = denied
                        )
                    )
                }
                return@launch
            }
            startForegroundServiceSafely()
            try {
                val flow = if (verifyOnly) engine.verifyFlash(request) else engine.flash(request)
                flow.collect { event ->
                    when (event) {
                        is FlashSessionEvent.StateChanged -> {
                            _uiState.update { s ->
                                s.copy(session = s.session.copy(flashState = event.state))
                            }
                        }
                        is FlashSessionEvent.Progress -> {
                            _uiState.update { s ->
                                s.copy(
                                    session = s.session.copy(
                                        flashState = event.progress.state,
                                        progress = event.progress
                                    )
                                )
                            }
                        }
                        is FlashSessionEvent.Completed -> {
                            updateStateAndReplan { s ->
                                s.copy(
                                    stage = WorkflowStage.RESULT,
                                    detectedChipInfo = event.result.chipInfo ?: s.detectedChipInfo,
                                    session = ActiveSessionUi(
                                        operation = opKind,
                                        flashState = FlashState.COMPLETED,
                                        progress = s.session.progress,
                                        isRunning = false,
                                        result = event.result
                                    )
                                )
                            }
                        }
                        is FlashSessionEvent.Failed -> {
                            val enrichedError = enrichFailureAdvice(event.error, _uiState.value)
                            val terminalState = when (enrichedError.errorCode) {
                                FlashErrorCode.CANCELLED -> FlashState.CANCELLED
                                FlashErrorCode.USB_DISCONNECTED -> FlashState.DISCONNECTED
                                else -> if (enrichedError.recoveryAdvice != null) FlashState.RECOVERY_REQUIRED else FlashState.FAILED
                            }
                            _uiState.update { s ->
                                s.copy(
                                    stage = WorkflowStage.RESULT,
                                    session = ActiveSessionUi(
                                        operation = opKind,
                                        flashState = terminalState,
                                        progress = s.session.progress,
                                        isRunning = false,
                                        error = enrichedError
                                    )
                                )
                            }
                        }
                    }
                }
            } finally {
                tempFileManager.purgeStaleTempFiles()
                refreshCacheMetrics()
                stopForegroundServiceSafely()
            }
        }
    }

    fun executeEraseAllFlash() {
        val state = _uiState.value
        val device = state.selectedDevice ?: run {
            _uiState.update { it.copy(bannerMessage = "No USB device connected for erase.") }
            return
        }
        if (state.session.isRunning) {
            _uiState.update { it.copy(bannerMessage = "Another session is active.") }
            return
        }
        activeSessionJob = scope.launch {
            _uiState.update {
                it.copy(
                    stage = WorkflowStage.FLASHING,
                    session = ActiveSessionUi(
                        operation = ActiveOperationKind.ERASING_ALL,
                        flashState = FlashState.USB_PERMISSION,
                        isRunning = true
                    ),
                    bannerMessage = null
                )
            }
            if (!ensureUsbPermissionBeforeService(device)) {
                val denied = FlashException(
                    FlashErrorCode.USB_PERMISSION_DENIED,
                    "USB permission denied for ${device.displayLabel}."
                )
                _uiState.update {
                    it.copy(
                        stage = WorkflowStage.RESULT,
                        session = ActiveSessionUi(
                            operation = ActiveOperationKind.ERASING_ALL,
                            flashState = FlashState.FAILED,
                            isRunning = false,
                            error = denied
                        )
                    )
                }
                return@launch
            }
            _uiState.update {
                it.copy(session = it.session.copy(flashState = FlashState.FLASH_PREPARATION))
            }
            startForegroundServiceSafely()
            try {
                val res = engine.eraseFlash(device, state.settings.explicitFlashSize)
                res.onSuccess {
                    _uiState.update { s ->
                        s.copy(
                            stage = WorkflowStage.RESULT,
                            session = ActiveSessionUi(
                                operation = ActiveOperationKind.ERASING_ALL,
                                flashState = FlashState.COMPLETED,
                                isRunning = false,
                                eraseMessage = "ERASE_FLASH command completed cleanly (erase not read-verified) on ${device.displayLabel}."
                            )
                        )
                    }
                }.onFailure { err ->
                    val fe = enrichFailureAdvice(
                        err as? FlashException
                            ?: FlashException(FlashErrorCode.INTERNAL_ERROR, err.message ?: "Erase failed", err),
                        _uiState.value
                    )
                    _uiState.update { s ->
                        s.copy(
                            stage = WorkflowStage.RESULT,
                            session = ActiveSessionUi(
                                operation = ActiveOperationKind.ERASING_ALL,
                                flashState = if (fe.recoveryAdvice != null) FlashState.RECOVERY_REQUIRED else FlashState.FAILED,
                                isRunning = false,
                                error = fe
                            )
                        )
                    }
                }
            } finally {
                stopForegroundServiceSafely()
            }
        }
    }

    fun cancelActiveSession() {
        engine.cancelActiveSession()
        _uiState.update { s ->
            if (s.session.isRunning) {
                s.copy(session = s.session.copy(flashState = FlashState.CANCELLING))
            } else {
                s
            }
        }
    }

    fun returnFromResultToConfiguration() {
        if (_uiState.value.session.isRunning) return
        _uiState.update {
            it.copy(
                stage = WorkflowStage.FLASH_CONFIGURATION,
                session = ActiveSessionUi()
            )
        }
    }

    fun startAnotherFirmwareSelection() {
        if (_uiState.value.session.isRunning) return
        _uiState.update {
            it.copy(
                stage = WorkflowStage.FLASH_CONFIGURATION,
                session = ActiveSessionUi(),
                eraseAllBeforeFlash = false
            )
        }
    }

    // ---- Logs & Settings ----

    fun setLogFilter(filter: LogFilter) {
        _uiState.update { it.copy(logFilter = filter) }
    }

    fun setLogSearchQuery(query: String) {
        _uiState.update { it.copy(logSearchQuery = query) }
    }

    fun clearLogs() {
        engine.clearLogs()
        _uiState.update { it.copy(logs = emptyList(), bannerMessage = "Session logs cleared.") }
    }

    fun buildRedactedLogBundle(): String {
        val state = _uiState.value
        val sb = StringBuilder()
        val fmt = BUNDLE_TIME_FORMAT.get() ?: SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        val serialToRedact = state.selectedDevice?.serialNumber?.takeIf { it.isNotBlank() }

        sb.appendLine("=== Esp_Droid_Flash Diagnostic Bundle (Redacted) ===")
        sb.appendLine("Selected Board: ${state.selectedBoardProfile?.let { "${it.boardName} (${it.chip}, ${it.flashSizeMb} MB)" } ?: "none"}")
        sb.appendLine("Device: ${state.selectedDevice?.displayLabel ?: "none"}")
        sb.appendLine("Detected Silicon: ${state.detectedChipInfo?.toString() ?: "unprobed"}")
        sb.appendLine("Baud Config: init=${state.settings.initialBaudRate}, target=${state.settings.targetBaudRate}, auto=${state.settings.autoBaudSwitch}")
        sb.appendLine("Flash Override: mode=${state.settings.explicitFlashMode ?: "Keep/Detect"}, freq=${state.settings.explicitFlashFreq?.label ?: "Keep/Detect"}, size=${state.settings.explicitFlashSize?.label ?: "Detect"}")
        sb.appendLine("Verify Mode: ${state.settings.verificationMode}, Reset: ${state.settings.resetProfile}")
        sb.appendLine("Stub: enabled=${state.settings.useStub}, romFallback=${state.settings.allowRomFallback}")
        sb.appendLine("Logs (${state.logs.size} entries, URIs/paths/serials redacted):")
        state.logs.forEach { entry ->
            val msg = LogRedactor.redact(entry.message, extraSerial = serialToRedact)
            val ts = fmt.format(Date(entry.timestampMs))
            val code = entry.errorCode?.let { " [$it]" } ?: ""
            sb.appendLine("$ts ${entry.level.name.padEnd(5)} [${entry.category}]$code: $msg")
        }
        return sb.toString()
    }

    fun writeExportLogFile(): File =
        tempFileManager.writeLogBundleFile(
            "esp_droid_flash_logs_${System.currentTimeMillis()}.txt",
            buildRedactedLogBundle()
        )

    fun updateThemeMode(mode: ThemeModePreference) {
        scope.launch { settingsRepository.update { it.copy(themeMode = mode) } }
    }

    fun updateBaudRates(initial: Int, target: Int, autoSwitch: Boolean) {
        scope.launch {
            settingsRepository.update {
                it.copy(initialBaudRate = initial, targetBaudRate = target, autoBaudSwitch = autoSwitch)
            }
        }
    }

    fun updateExplicitFlashMode(mode: FirmwareMetadata.FlashMode?) {
        scope.launch { settingsRepository.update { it.copy(explicitFlashMode = mode) } }
    }

    fun updateExplicitFlashFreq(freq: FirmwareMetadata.FlashFreq?) {
        scope.launch { settingsRepository.update { it.copy(explicitFlashFreq = freq) } }
    }

    fun updateVerificationMode(mode: FlashConfig.VerificationMode) {
        scope.launch { settingsRepository.update { it.copy(verificationMode = mode) } }
    }

    fun updateResetProfile(profile: FlashConfig.ResetProfile) {
        scope.launch { settingsRepository.update { it.copy(resetProfile = profile) } }
    }

    fun updateStubPolicy(useStub: Boolean, allowRomFallback: Boolean) {
        scope.launch {
            settingsRepository.update { it.copy(useStub = useStub, allowRomFallback = allowRomFallback) }
        }
    }

    fun updateCompression(enabled: Boolean) {
        scope.launch { settingsRepository.update { it.copy(useCompression = enabled) } }
    }

    fun updateHeaderPatchMode(mode: FlashConfig.HeaderPatchMode) {
        scope.launch { settingsRepository.update { it.copy(headerPatchMode = mode) } }
    }

    fun updateRebootAfterFlash(enabled: Boolean) {
        scope.launch { settingsRepository.update { it.copy(rebootAfterFlash = enabled) } }
    }

    fun updateVerboseLogging(enabled: Boolean) {
        scope.launch { settingsRepository.update { it.copy(verboseProtocolLogging = enabled) } }
    }

    fun updateExplicitFlashSize(size: FirmwareMetadata.FlashSize?) {
        scope.launch { settingsRepository.update { it.copy(explicitFlashSize = size) } }
    }

    fun updateIncludeCompiledPartitionTable(include: Boolean) {
        scope.launch { settingsRepository.update { it.copy(includeCompiledPartitionTable = include) } }
    }

    fun resetFlashSettingsToDefaults() {
        scope.launch {
            settingsRepository.resetToDefaults()
            _uiState.update { it.copy(bannerMessage = "Flash settings restored to safe defaults.") }
        }
    }

    fun clearTempCache() {
        if (_uiState.value.session.isRunning) {
            _uiState.update {
                it.copy(bannerMessage = "Cannot clear temporary cache while a session is active.")
            }
            return
        }
        val count = tempFileManager.purgeTransferTempCache()
        refreshCacheMetrics()
        _uiState.update { it.copy(bannerMessage = "Cleared $count temporary buffer file(s).") }
    }

    fun dismissBanner() {
        _uiState.update { it.copy(bannerMessage = null) }
    }

    fun dispose() {
        launchGateJob?.cancel()
        activeSessionJob?.cancel()
        catalogJob?.cancel()
        csvJob?.cancel()
        scope.cancel()
        engine.close()
    }

    private fun updateStateAndReplan(transform: (FlashCoordinatorUiState) -> FlashCoordinatorUiState) {
        _uiState.update { current ->
            val updated = transform(current)
            val eval = planEngine.evaluate(updated, tempFileManager.getAvailableCacheBytes())
            updated.copy(
                binRows = eval.evaluatedRows,
                partitionCsv = updated.partitionCsv.copy(
                    compiledBinarySize = eval.compiledBinarySize,
                    compiledMd5Hex = eval.compiledMd5Hex,
                    compiledPartitionError = eval.compiledPartitionError
                ),
                plannedLayout = eval.layout,
                plannedSegments = eval.plannedSegments,
                preflightReport = eval.preflightReport,
                cacheBytesUsed = tempFileManager.getCacheBytesUsed(),
                availableCacheBytes = tempFileManager.getAvailableCacheBytes()
            )
        }
    }

    private fun refreshCacheMetrics() {
        _uiState.update {
            it.copy(
                cacheBytesUsed = tempFileManager.getCacheBytesUsed(),
                availableCacheBytes = tempFileManager.getAvailableCacheBytes()
            )
        }
    }

    private suspend fun ensureUsbPermissionBeforeService(device: UsbDeviceInfo): Boolean {
        if (engine.hasUsbPermission(device)) return true
        val granted = engine.requestUsbPermission(device)
        if (granted) {
            _uiState.update { s ->
                val sel = s.selectedDevice
                if (sel != null && sel.uniquePortKey == device.uniquePortKey) {
                    s.copy(selectedDevice = sel.copy(isPermissionGranted = true))
                } else {
                    s
                }
            }
        }
        return granted
    }

    private fun enrichFailureAdvice(
        error: FlashException,
        state: FlashCoordinatorUiState
    ): FlashException {
        if (error.errorCode != FlashErrorCode.BOOTLOADER_SYNC_FAILED || error.recoveryAdvice != null) {
            return error
        }
        val advice = EspProtocolSession.buildBootloaderSyncRecoveryAdvice(
            chipName = state.detectedChipInfo?.chipName ?: state.selectedBoardProfile?.chip,
            bridgeType = state.selectedDevice?.bridgeType,
            resetProfile = state.settings.resetProfile
        )
        return FlashException(
            errorCode = error.errorCode,
            description = error.description,
            cause = error.cause,
            technicalDetails = error.technicalDetails,
            recommendedAction = error.recommendedAction ?: advice.summary,
            recoveryAdvice = advice
        )
    }

    private fun hasForegroundConnectedDevicePermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val baseGranted = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.FOREGROUND_SERVICE
            ) == PackageManager.PERMISSION_GRANTED
            if (!baseGranted) return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    private fun startForegroundServiceSafely() {
        if (!foregroundServiceEnabled) return
        if (!hasForegroundConnectedDevicePermission()) return
        try {
            val intent = Intent(appContext, EspFlashForegroundService::class.java).apply {
                action = EspFlashForegroundService.ACTION_START
            }
            ContextCompat.startForegroundService(appContext, intent)
        } catch (_: SecurityException) {
        } catch (_: RuntimeException) {
        }
    }

    private fun stopForegroundServiceSafely() {
        if (!foregroundServiceEnabled) return
        try {
            appContext.stopService(Intent(appContext, EspFlashForegroundService::class.java))
        } catch (_: RuntimeException) {
        }
    }

    companion object {
        private val BUNDLE_TIME_FORMAT = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat =
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        }

        private fun detectUsbHostSupport(context: Context): Boolean {
            return try {
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)
            } catch (_: Throwable) {
                true
            }
        }
    }
}
