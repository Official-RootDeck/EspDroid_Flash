package com.rootdeck.espdroid.espdroidflash

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.net.Uri
import android.os.Bundle
import android.graphics.Color as AndroidColor
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rootdeck.espdroid.espdroidflash.domain.AboutAssetLoader
import com.rootdeck.espdroid.espdroidflash.domain.FlashCoordinatorUiState
import com.rootdeck.espdroid.espdroidflash.domain.FlashSessionCoordinator
import com.rootdeck.espdroid.espdroidflash.domain.WorkflowStage
import com.rootdeck.espdroid.espdroidflash.ui.screens.AboutScreen
import com.rootdeck.espdroid.espdroidflash.ui.screens.BoardSelectionScreen
import com.rootdeck.espdroid.espdroidflash.ui.screens.FlashConfigurationScreen
import com.rootdeck.espdroid.espdroidflash.ui.screens.FlashResultScreen
import com.rootdeck.espdroid.espdroidflash.ui.screens.FlashingProgressScreen
import com.rootdeck.espdroid.espdroidflash.ui.screens.LaunchCatalogScreen
import com.rootdeck.espdroid.espdroidflash.ui.screens.LogsScreen
import com.rootdeck.espdroid.espdroidflash.ui.screens.OtgUnavailableScreen
import com.rootdeck.espdroid.espdroidflash.ui.screens.PrivacyConsentScreen
import com.rootdeck.espdroid.espdroidflash.ui.screens.ReportIssueChoiceScreen
import com.rootdeck.espdroid.espdroidflash.ui.screens.ReportIssueFormScreen
import com.rootdeck.espdroid.espdroidflash.ui.screens.SettingsScreen
import com.rootdeck.espdroid.espdroidflash.ui.theme.EspDroidFlashTheme
import com.rootdeck.espdroid.espdroidflash.ui.theme.MonoStyle
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private lateinit var coordinator: FlashSessionCoordinator

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        coordinator = AppContainer.getCoordinator(applicationContext)

        setContent {
            val state by coordinator.uiState.collectAsStateWithLifecycle()
            val activity = this
            EspDroidFlashApp(
                state = state,
                coordinator = coordinator,
                onThemeResolved = { isDark, barArgb ->
                    activity.enableEdgeToEdge(
                        statusBarStyle = if (isDark) {
                            SystemBarStyle.dark(barArgb)
                        } else {
                            SystemBarStyle.light(barArgb, AndroidColor.argb(0x80, 0x00, 0x00, 0x00))
                        },
                        navigationBarStyle = if (isDark) {
                            SystemBarStyle.dark(barArgb)
                        } else {
                            SystemBarStyle.light(barArgb, AndroidColor.argb(0x80, 0x00, 0x00, 0x00))
                        }
                    )
                }
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (::coordinator.isInitialized && !coordinator.uiState.value.session.isRunning) {
            coordinator.refreshDevices()
        }
    }
}

private val BIN_DOCUMENT_MIME_TYPES = arrayOf("*/*")

private enum class SecondaryOverlay {
    NONE,
    LOGS,
    SETTINGS,
    REPORT_OPTIONS,
    REPORT_FORM,
    ABOUT
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EspDroidFlashApp(
    state: FlashCoordinatorUiState,
    coordinator: FlashSessionCoordinator,
    onThemeResolved: ((isDark: Boolean, backgroundArgb: Int) -> Unit)? = null,
    onOpenReportErrorUrl: ((String) -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    var secondaryOverlay by remember { mutableStateOf(SecondaryOverlay.NONE) }
    var overflowMenuExpanded by remember { mutableStateOf(false) }
    var reportIssueCategory by remember { mutableStateOf("Other") }
    var reportIssueTitle by remember { mutableStateOf("") }
    var reportIssueDescription by remember { mutableStateOf("") }
    var reportContactEmail by remember { mutableStateOf("") }
    var reportScreenshotUris by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var pendingNotificationAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        pendingNotificationAction?.invoke()
        pendingNotificationAction = null
    }

    fun runWithOptionalNotificationPermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                pendingNotificationAction = action
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        action()
    }

    val binDocumentPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            coordinator.addBinUris(uris)
        }
    }

    val partitionCsvPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) coordinator.loadPartitionCsvUri(uri)
    }

    val reportScreenshotPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            reportScreenshotUris = uris.take(5)
            if (uris.size > 5) {
                scope.launch {
                    snackbarHostState.showSnackbar("Only the first 5 screenshots were selected.")
                }
            }
        }
    }

    val sendIssueReport: () -> Unit = {
        val safeIssueTitle = reportIssueTitle.trim().replace(Regex("[\\r\\n]+"), " ")
        val emailBody = buildString {
            appendLine("Hello Official-RootDeck,")
            appendLine()
            appendLine("I would like to report an issue with Esp_Droid_Flash.")
            appendLine()
            appendLine("Issue category: $reportIssueCategory")
            appendLine("Issue title: $safeIssueTitle")
            appendLine()
            appendLine("Description:")
            appendLine(reportIssueDescription.trim())
            appendLine()
            appendLine("Contact email: ${reportContactEmail.trim().ifBlank { "Not provided" }}")
            appendLine("App version: ${BuildConfig.VERSION_NAME}")
            appendLine("Android version: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Screenshots attached: ${reportScreenshotUris.size}")
            appendLine()
            appendLine("Regards,")
            append("Esp_Droid_Flash User")
        }
        val sendIntent = Intent(
            if (reportScreenshotUris.isEmpty()) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE
        ).apply {
            type = "message/rfc822"
            putExtra(Intent.EXTRA_EMAIL, arrayOf("rootdeckdev01@gmail.com"))
            putExtra(Intent.EXTRA_SUBJECT, "[Esp_Droid_Flash] Issue Report: $safeIssueTitle")
            putExtra(Intent.EXTRA_TEXT, emailBody)
            if (reportScreenshotUris.isNotEmpty()) {
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(reportScreenshotUris))
                clipData = ClipData.newUri(
                    context.contentResolver,
                    "Esp_Droid_Flash issue screenshots",
                    reportScreenshotUris.first()
                ).apply {
                    reportScreenshotUris.drop(1).forEach { uri ->
                        addItem(ClipData.Item(uri))
                    }
                }
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        try {
            context.startActivity(Intent.createChooser(sendIntent, "Send issue report"))
        } catch (_: Exception) {
            scope.launch {
                snackbarHostState.showSnackbar(
                    "No compatible email app was found. Install or enable an email app and try again."
                )
            }
        }
    }

    val copyLogsToClipboard: () -> Unit = {
        val bundle = coordinator.buildRedactedLogBundle()
        val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cb?.setPrimaryClip(ClipData.newPlainText("Esp_Droid_Flash_Logs", bundle))
        scope.launch {
            snackbarHostState.showSnackbar("Copied redacted diagnostic logs (${state.logs.size} entries).")
        }
    }

    val shareLogsViaFileProvider: () -> Unit = {
        try {
            val outFile = coordinator.writeExportLogFile()
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                outFile
            )
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "Esp_Droid_Flash Diagnostic Bundle")
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(shareIntent, "Share Diagnostic Logs"))
        } catch (e: Exception) {
            scope.launch {
                snackbarHostState.showSnackbar("Unable to share logs: ${e.message}")
            }
        }
    }

    BackHandler(enabled = secondaryOverlay != SecondaryOverlay.NONE) {
        secondaryOverlay = if (secondaryOverlay == SecondaryOverlay.REPORT_FORM) {
            SecondaryOverlay.REPORT_OPTIONS
        } else {
            SecondaryOverlay.NONE
        }
    }

    BackHandler(
        enabled = secondaryOverlay == SecondaryOverlay.NONE &&
            state.stage != WorkflowStage.LAUNCH_LOADING &&
            state.stage != WorkflowStage.CHIP_SELECTION
    ) {
        when (state.stage) {
            WorkflowStage.BIN_SELECTION,
            WorkflowStage.FLASH_CONFIGURATION -> coordinator.backToChipSelection()
            WorkflowStage.RESULT -> coordinator.returnFromResultToConfiguration()
            WorkflowStage.FLASHING -> Unit // Protected during active session; user cancels via Stop button
            else -> Unit
        }
    }

    val resolvedDark = false
    EspDroidFlashTheme(themeMode = com.rootdeck.espdroid.espdroidflash.ui.theme.ThemeModePreference.LIGHT) {
        val barArgb = MaterialTheme.colorScheme.background.toArgb()
        SideEffect {
            onThemeResolved?.invoke(resolvedDark, barArgb)
        }
        if (secondaryOverlay == SecondaryOverlay.NONE) {
            when (state.stage) {
                WorkflowStage.LAUNCH_LOADING -> {
                    LaunchCatalogScreen(
                        catalog = state.catalog,
                        otgProbeStatus = state.otgProbeStatus,
                        launchStatusMessage = state.launchStatusMessage,
                        onRetry = { coordinator.loadBoardCatalogAsync(forceRefresh = false) },
                        onUseBundledFallback = coordinator::useBundledCatalogNow
                    )
                    return@EspDroidFlashTheme
                }
                WorkflowStage.OTG_UNAVAILABLE -> {
                    OtgUnavailableScreen(
                        probeStatus = state.otgProbeStatus,
                        statusMessage = state.launchStatusMessage,
                        onRetry = coordinator::retryOtgCheck
                    )
                    return@EspDroidFlashTheme
                }
                WorkflowStage.PRIVACY_CONSENT -> {
                    PrivacyConsentScreen(
                        consent = state.consent,
                        deviceInfoWriteError = state.deviceInfoWriteError,
                        onOpenPrivacyTerms = coordinator::openPrivacyPolicyAndTerms,
                        onPreparePolicyUri = coordinator::preparePrivacyPolicyUri,
                        onPolicyAccepted = coordinator::handlePolicyConsentAccepted,
                        onCheckSavedConsent = { coordinator.loadBoardCatalogAsync(forceRefresh = false) },
                        onRestoreConsentDocument = coordinator::restorePrivacyConsentReceipt,
                        onDismissWithoutAccepting = coordinator::handleConsentDismissedWithoutAccepting
                    )
                    return@EspDroidFlashTheme
                }
                else -> Unit
            }
        }

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                TopAppBar(
                    colors = androidx.compose.material3.TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background,
                        titleContentColor = MaterialTheme.colorScheme.onBackground,
                        navigationIconContentColor = MaterialTheme.colorScheme.onBackground,
                        actionIconContentColor = MaterialTheme.colorScheme.onBackground
                    ),
                    navigationIcon = {
                        val canNavigateBack = when {
                            secondaryOverlay != SecondaryOverlay.NONE -> true
                            state.stage == WorkflowStage.BIN_SELECTION && !state.session.isRunning -> true
                            state.stage == WorkflowStage.FLASH_CONFIGURATION && !state.session.isRunning -> true
                            state.stage == WorkflowStage.RESULT && !state.session.isRunning -> true
                            else -> false
                        }
                        if (canNavigateBack) {
                            IconButton(
                                onClick = {
                                    when {
                                        secondaryOverlay == SecondaryOverlay.REPORT_FORM -> secondaryOverlay = SecondaryOverlay.REPORT_OPTIONS
                                        secondaryOverlay != SecondaryOverlay.NONE -> secondaryOverlay = SecondaryOverlay.NONE
                                        state.stage == WorkflowStage.BIN_SELECTION ||
                                            state.stage == WorkflowStage.FLASH_CONFIGURATION -> coordinator.backToChipSelection()
                                        state.stage == WorkflowStage.RESULT -> coordinator.returnFromResultToConfiguration()
                                    }
                                },
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("top_back_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "Navigate back"
                                )
                            }
                        }
                    },
                    title = {
                        Column {
                            val titleText = when (secondaryOverlay) {
                                SecondaryOverlay.LOGS -> "Protocol Logs"
                                SecondaryOverlay.SETTINGS -> "Settings"
                                SecondaryOverlay.REPORT_OPTIONS -> "Report an Issue"
                                SecondaryOverlay.REPORT_FORM -> "Direct to Developer"
                                SecondaryOverlay.ABOUT -> "About Esp_Droid_Flash"
                                SecondaryOverlay.NONE -> when (state.stage) {
                                    WorkflowStage.LAUNCH_LOADING -> "Esp_Droid_Flash"
                                    WorkflowStage.OTG_UNAVAILABLE -> "USB OTG Required"
                                    WorkflowStage.PRIVACY_CONSENT -> "Privacy Policy & Terms"
                                    WorkflowStage.CHIP_SELECTION -> "Select Board"
                                    WorkflowStage.BIN_SELECTION -> "Select Firmware"
                                    WorkflowStage.FLASH_CONFIGURATION -> "Flash Configuration"
                                    WorkflowStage.FLASHING -> "Flashing Target"
                                    WorkflowStage.RESULT -> "Flash Result"
                                }
                            }
                            val subtitleText = when (secondaryOverlay) {
                                SecondaryOverlay.LOGS -> "Protocol diagnostics and session output"
                                SecondaryOverlay.SETTINGS -> "Flash and device preferences"
                                SecondaryOverlay.REPORT_OPTIONS -> "GitHub or direct email report"
                                SecondaryOverlay.REPORT_FORM -> "Email rootdeckdev01@gmail.com"
                                SecondaryOverlay.ABOUT -> "Application information and project links"
                                SecondaryOverlay.NONE -> when (state.stage) {
                                    WorkflowStage.LAUNCH_LOADING -> "Checking board list…"
                                    WorkflowStage.OTG_UNAVAILABLE -> "USB Host capability missing"
                                    WorkflowStage.PRIVACY_CONSENT -> "Acceptance required"
                                    WorkflowStage.CHIP_SELECTION -> "Esp_Droid_Flash"
                                    WorkflowStage.BIN_SELECTION -> "Only .bin firmware files"
                                    WorkflowStage.FLASH_CONFIGURATION -> "Firmware, addresses and USB"
                                    WorkflowStage.FLASHING -> state.selectedBoardProfile?.boardName ?: "USB OTG Transfer"
                                    WorkflowStage.RESULT -> "Flash operation summary"
                                }
                            }
                            Text(
                                text = titleText,
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = subtitleText,
                                style = MonoStyle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    },
                    actions = {
                        Box {
                            IconButton(
                                onClick = { overflowMenuExpanded = true },
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("overflow_menu_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.MoreVert,
                                    contentDescription = "Open menu"
                                )
                            }
                            DropdownMenu(
                                expanded = overflowMenuExpanded,
                                onDismissRequest = { overflowMenuExpanded = false }
                            ) {
                                DropdownMenuItem(
                                    leadingIcon = { Icon(Icons.Filled.Info, contentDescription = null) },
                                    text = { Text("About") },
                                    onClick = {
                                        overflowMenuExpanded = false
                                        secondaryOverlay = SecondaryOverlay.ABOUT
                                    },
                                    modifier = Modifier.testTag("menu_about")
                                )
                                DropdownMenuItem(
                                    leadingIcon = { Icon(Icons.Filled.Settings, contentDescription = null) },
                                    text = { Text("Setting") },
                                    onClick = {
                                        overflowMenuExpanded = false
                                        secondaryOverlay = SecondaryOverlay.SETTINGS
                                    },
                                    modifier = Modifier.testTag("menu_settings")
                                )
                                DropdownMenuItem(
                                    leadingIcon = { Icon(Icons.Filled.BugReport, contentDescription = null) },
                                    text = { Text("Report Error") },
                                    onClick = {
                                        overflowMenuExpanded = false
                                        secondaryOverlay = SecondaryOverlay.REPORT_OPTIONS
                                    },
                                    modifier = Modifier.testTag("menu_report_error")
                                )
                            }
                        }
                    }
                )
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                when (secondaryOverlay) {
                    SecondaryOverlay.LOGS -> LogsScreen(
                        state = state,
                        onSelectFilter = coordinator::setLogFilter,
                        onSearchQueryChange = coordinator::setLogSearchQuery,
                        onToggleVerboseLogging = coordinator::updateVerboseLogging,
                        onCopyLogs = copyLogsToClipboard,
                        onShareLogs = shareLogsViaFileProvider,
                        onClearLogs = coordinator::clearLogs
                    )

                    SecondaryOverlay.SETTINGS -> SettingsScreen(
                        state = state,
                        onUpdateBaudRates = coordinator::updateBaudRates,
                        onUpdateExplicitFlashMode = coordinator::updateExplicitFlashMode,
                        onUpdateExplicitFlashFreq = coordinator::updateExplicitFlashFreq,
                        onUpdateVerificationMode = coordinator::updateVerificationMode,
                        onUpdateResetProfile = coordinator::updateResetProfile,
                        onUpdateStubPolicy = coordinator::updateStubPolicy,
                        onUpdateCompression = coordinator::updateCompression,
                        onUpdateHeaderPatchMode = coordinator::updateHeaderPatchMode,
                        onUpdateRebootAfterFlash = coordinator::updateRebootAfterFlash,
                        onUpdateExplicitFlashSize = coordinator::updateExplicitFlashSize,
                        onClearTempCache = coordinator::clearTempCache,
                        onResetToDefaults = coordinator::resetFlashSettingsToDefaults,
                        onDismissBanner = coordinator::dismissBanner
                    )

                    SecondaryOverlay.ABOUT -> AboutScreen(
                        aboutText = AboutAssetLoader.loadAboutText(context),
                        modifier = Modifier.fillMaxSize()
                    )

                    SecondaryOverlay.REPORT_OPTIONS -> ReportIssueChoiceScreen(
                        onOpenGitHub = {
                            val issuesUrl = AboutAssetLoader.REPORT_ERROR_URL
                            if (onOpenReportErrorUrl != null) {
                                onOpenReportErrorUrl(issuesUrl)
                            } else {
                                try {
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW, issuesUrl.toUri())
                                    )
                                } catch (_: Exception) {
                                    scope.launch {
                                        snackbarHostState.showSnackbar(
                                            "Unable to open GitHub Issues: $issuesUrl"
                                        )
                                    }
                                }
                            }
                        },
                        onDirectToDeveloper = {
                            secondaryOverlay = SecondaryOverlay.REPORT_FORM
                        }
                    )

                    SecondaryOverlay.REPORT_FORM -> ReportIssueFormScreen(
                        category = reportIssueCategory,
                        onCategoryChange = { reportIssueCategory = it },
                        title = reportIssueTitle,
                        onTitleChange = { reportIssueTitle = it },
                        description = reportIssueDescription,
                        onDescriptionChange = { reportIssueDescription = it },
                        contactEmail = reportContactEmail,
                        onContactEmailChange = { reportContactEmail = it },
                        screenshotUris = reportScreenshotUris,
                        onPickScreenshots = {
                            reportScreenshotPicker.launch(arrayOf("image/*"))
                        },
                        onRemoveScreenshot = { index ->
                            reportScreenshotUris = reportScreenshotUris.filterIndexed { i, _ -> i != index }
                        },
                        onSubmit = sendIssueReport
                    )

                    SecondaryOverlay.NONE -> when (state.stage) {
                        WorkflowStage.CHIP_SELECTION -> BoardSelectionScreen(
                            state = state,
                            onSearchQueryChange = coordinator::updateBoardSearchQuery,
                            onSelectBoard = coordinator::selectBoardProfile,
                            onContinue = coordinator::continueToFlashConfigurationFromBoard,
                            onRefreshCatalog = { coordinator.loadBoardCatalogAsync(forceRefresh = true) },
                            onRetryCsv = { coordinator.loadDefaultPartitionCsv(forceReload = true) },
                            onDismissBanner = coordinator::dismissBanner
                        )

                        WorkflowStage.BIN_SELECTION,
                        WorkflowStage.FLASH_CONFIGURATION -> FlashConfigurationScreen(
                            state = state,
                            onRefreshDevices = { coordinator.refreshDevices() },
                            onSelectDevice = coordinator::selectDevice,
                            onRequestPermission = coordinator::requestUsbPermission,
                            onIdentifyChip = {
                                runWithOptionalNotificationPermission { coordinator.identifyConnectedChip() }
                            },
                            onLoadDefaultPartitionCsv = coordinator::loadDefaultPartitionCsv,
                            onPickBinFiles = {
                                binDocumentPicker.launch(BIN_DOCUMENT_MIME_TYPES)
                            },
                            onPickPartitionCsv = {
                                partitionCsvPicker.launch(arrayOf("text/csv", "text/comma-separated-values", "text/plain", "application/octet-stream"))
                            },
                            onToggleRowEnabled = coordinator::toggleBinRowEnabled,
                            onUpdateStartHex = coordinator::updateBinRowStartHex,
                            onUpdateEndHex = coordinator::updateBinRowEndHex,
                            onNormalizeHexFields = coordinator::normalizeBinRowHexFields,
                            onSyncRowEndToSize = coordinator::syncRowEndToFileSize,
                            onAssignPartition = coordinator::assignRowPartition,
                            onRemoveRow = coordinator::removeBinRow,
                            onUpdateBaudRates = coordinator::updateBaudRates,
                            onUpdateExplicitFlashMode = coordinator::updateExplicitFlashMode,
                            onUpdateExplicitFlashFreq = coordinator::updateExplicitFlashFreq,
                            onUpdateExplicitFlashSize = coordinator::updateExplicitFlashSize,
                            onUpdateVerificationMode = coordinator::updateVerificationMode,
                            onUpdateResetProfile = coordinator::updateResetProfile,
                            onUpdateHeaderPatchMode = coordinator::updateHeaderPatchMode,
                            onUpdateStubPolicy = coordinator::updateStubPolicy,
                            onToggleIncludeCompiledPartitionTable = coordinator::updateIncludeCompiledPartitionTable,
                            onUpdatePartitionTableOffsetHex = coordinator::updatePartitionTableOffsetHex,
                            onResetToDefaults = coordinator::resetFlashSettingsToDefaults,
                            onFlashNow = {
                                runWithOptionalNotificationPermission { coordinator.startFlash() }
                            },
                            onCancelSession = coordinator::cancelActiveSession,
                            onEraseAllNow = {
                                runWithOptionalNotificationPermission { coordinator.executeEraseAllFlash() }
                            },
                            onDismissBanner = coordinator::dismissBanner,
                            onPulseManualReset = coordinator::pulseManualReset,
                            onOpenFullLogs = { secondaryOverlay = SecondaryOverlay.LOGS }
                        )

                        WorkflowStage.FLASHING -> FlashingProgressScreen(
                            state = state,
                            onCancelSession = coordinator::cancelActiveSession
                        )

                        WorkflowStage.RESULT -> FlashResultScreen(
                            state = state,
                            onRetryFlash = {
                                runWithOptionalNotificationPermission { coordinator.startFlash() }
                            },
                            onFlashAnother = coordinator::startAnotherFirmwareSelection,
                            onBackToConfiguration = coordinator::returnFromResultToConfiguration,
                            onOpenLogs = { secondaryOverlay = SecondaryOverlay.LOGS },
                            onCopyLogs = copyLogsToClipboard
                        )

                        WorkflowStage.LAUNCH_LOADING,
                        WorkflowStage.OTG_UNAVAILABLE,
                        WorkflowStage.PRIVACY_CONSENT -> Unit
                    }
                }
            }
        }


    }
}
