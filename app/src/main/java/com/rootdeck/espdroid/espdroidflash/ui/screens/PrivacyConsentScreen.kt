package com.rootdeck.espdroid.espdroidflash.ui.screens

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Policy
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.rootdeck.espdroid.espdroidflash.data.PersistentConsentReceiptStore
import com.rootdeck.espdroid.espdroidflash.data.PrivacyConsentManager
import com.rootdeck.espdroid.espdroidflash.domain.ConsentGateStatus
import com.rootdeck.espdroid.espdroidflash.domain.ConsentUiState
import com.rootdeck.espdroid.espdroidflash.ui.theme.DarkDisabledText
import com.rootdeck.espdroid.espdroidflash.ui.theme.MonoStyle

@Composable
fun PrivacyConsentScreen(
    consent: ConsentUiState,
    deviceInfoWriteError: String?,
    onOpenPrivacyTerms: () -> Unit,
    onPreparePolicyUri: (() -> Uri)? = null,
    onPolicyAccepted: (() -> Unit)? = null,
    onCheckSavedConsent: (() -> Unit)? = null,
    onRestoreConsentDocument: ((Uri) -> Unit)? = null,
    onDismissWithoutAccepting: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    var showPolicyWebView by rememberSaveable { mutableStateOf(false) }
    var storagePermissionError by remember { mutableStateOf<String?>(null) }
    var pendingStorageAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    val storagePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        val pending = pendingStorageAction
        pendingStorageAction = null
        if (granted) {
            storagePermissionError = null
            pending?.invoke()
        } else {
            storagePermissionError = "Storage permission was not granted. On Android 9 and earlier it is required to check or save the consent receipt in Downloads."
        }
    }

    val consentReceiptPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) onRestoreConsentDocument?.invoke(uri)
    }

    fun withRequiredStorageAccess(action: () -> Unit) {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingStorageAction = action
            storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            action()
        }
    }

    if (showPolicyWebView && onPreparePolicyUri != null && onPolicyAccepted != null) {
        val policyUri = remember { onPreparePolicyUri() }
        PrivacyPolicyWebViewOverlay(
            policyUri = policyUri,
            consentError = consent.errorMessage,
            storagePermissionError = storagePermissionError,
            onAccepted = { withRequiredStorageAccess(onPolicyAccepted) },
            onCloseWithoutAccepting = {
                showPolicyWebView = false
                onDismissWithoutAccepting?.invoke()
            }
        )
        return
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 500.dp)
                .verticalScroll(rememberScrollState())
                .testTag("privacy_consent_card"),
            colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerLow),
            border = BorderStroke(1.dp, colors.outlineVariant)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = Icons.Filled.Policy,
                    contentDescription = "Privacy Policy and Terms",
                    tint = colors.primary,
                    modifier = Modifier.size(44.dp)
                )
                Text(
                    text = "Privacy Policy & Terms",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = "Review the current online policy before using Esp_Droid_Flash. The policy page is loaded directly from the Official-RootDeck website; no bundled HTML copy is used.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )

                NoticeCard(
                    title = "Device compatibility & diagnostics notice",
                    body = "The app stores some device details locally for compatibility reporting. If the diagnostics feature runs after consent, limited metrics (Android version, RAM/ROM capacity, storage capacity, OTG availability and root availability) are transmitted over HTTPS to the developer-managed Supabase service. Public board definitions and partition data are retrieved from GitHub."
                )
                NoticeCard(
                    title = "Persistent consent receipt",
                    body = "After you explicitly agree, the app creates Downloads/${PersistentConsentReceiptStore.SUBDIRECTORY}/${PersistentConsentReceiptStore.FILE_NAME}. The JSON contains the policy version and the date/time of your agreement. It is written locally to shared Downloads and is not uploaded by this consent flow. It is intended to remain after the app is uninstalled so a later installation of this same app can restore your agreement."
                )
                Text(
                    text = "On Android 10 and later, the app checks and writes its Downloads receipt through Android MediaStore. On Android 9 and earlier, Android requires the storage permission to check or save the shared Downloads file.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )

                if (!deviceInfoWriteError.isNullOrBlank()) {
                    Text(
                        text = "Device info export warning: $deviceInfoWriteError",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.error,
                        modifier = Modifier.testTag("device_info_write_error_text")
                    )
                }
                if (!storagePermissionError.isNullOrBlank()) {
                    Text(
                        text = storagePermissionError.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.error,
                        modifier = Modifier.testTag("storage_permission_error_text")
                    )
                }
                if (!consent.errorMessage.isNullOrBlank()) {
                    Surface(
                        color = colors.surfaceContainerHigh,
                        border = BorderStroke(1.dp, colors.error),
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth().testTag("consent_error_banner")
                    ) {
                        Text(
                            text = consent.errorMessage.orEmpty(),
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.error
                        )
                    }
                }
                if (!consent.statusMessage.isNullOrBlank()) {
                    Text(
                        text = consent.statusMessage.orEmpty(),
                        style = MonoStyle,
                        color = colors.tertiary,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.testTag("consent_status_message")
                    )
                }

                Button(
                    onClick = {
                        onOpenPrivacyTerms()
                        if (onPreparePolicyUri != null && onPolicyAccepted != null) {
                            showPolicyWebView = true
                        }
                    },
                    enabled = consent.isPolicyUrlConfigured && onPreparePolicyUri != null && onPolicyAccepted != null,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.primary,
                        contentColor = colors.onPrimary,
                        disabledContainerColor = colors.surfaceContainerHigh,
                        disabledContentColor = DarkDisabledText
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .minimumInteractiveComponentSize()
                        .testTag("open_privacy_terms_button")
                ) {
                    Icon(Icons.Filled.Policy, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Review Privacy Policy & Terms", fontWeight = FontWeight.SemiBold)
                }

                if (onCheckSavedConsent != null || onRestoreConsentDocument != null) {
                    OutlinedButton(
                        onClick = {
                            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P && onCheckSavedConsent != null) {
                                withRequiredStorageAccess(onCheckSavedConsent)
                            } else if (onRestoreConsentDocument != null) {
                                consentReceiptPicker.launch(arrayOf("application/json"))
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(48.dp).testTag("restore_saved_consent_button")
                    ) {
                        Text(
                            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                                "Check Downloads for a previous agreement"
                            } else {
                                "Restore previous consent JSON from Downloads"
                            }
                        )
                    }
                }

                if (onDismissWithoutAccepting != null) {
                    OutlinedButton(
                        onClick = onDismissWithoutAccepting,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .minimumInteractiveComponentSize()
                            .testTag("decline_privacy_terms_button")
                    ) {
                        Text("Close Without Accepting")
                    }
                }
            }
        }
    }
}

@Composable
private fun NoticeCard(title: String, body: String) {
    val colors = MaterialTheme.colorScheme
    Surface(
        color = colors.surfaceContainerHigh,
        border = BorderStroke(1.dp, colors.outlineVariant),
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(title, style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
            Text(body, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PrivacyPolicyWebViewOverlay(
    policyUri: Uri,
    consentError: String?,
    storagePermissionError: String?,
    onAccepted: () -> Unit,
    onCloseWithoutAccepting: () -> Unit
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    var pageLoaded by remember(policyUri) { mutableStateOf(false) }
    var pageError by remember(policyUri) { mutableStateOf<String?>(null) }
    var policyRead by rememberSaveable(policyUri.toString()) { mutableStateOf(false) }
    var diagnosticsAgreed by rememberSaveable(policyUri.toString()) { mutableStateOf(false) }
    var termsAgreed by rememberSaveable(policyUri.toString()) { mutableStateOf(false) }
    var authorizeReceipt by rememberSaveable(policyUri.toString()) { mutableStateOf(false) }

    BackHandler(onBack = onCloseWithoutAccepting)

    val webView = remember(policyUri) {
        createHardenedPolicyWebView(
            context = context,
            policyUri = policyUri,
            onPageLoaded = { pageLoaded = true },
            onError = { message -> pageError = message }
        )
    }

    DisposableEffect(webView) {
        onDispose {
            runCatching {
                webView.stopLoading()
                webView.destroy()
            }
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize().testTag("privacy_policy_webview_screen"),
        containerColor = colors.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = colors.surfaceContainerLow,
                    titleContentColor = colors.onSurface,
                    actionIconContentColor = colors.onSurface
                ),
                title = {
                    Column {
                        Text(
                            "Privacy Policy & Terms",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "Policy ${PrivacyConsentManager.CURRENT_POLICY_VERSION}",
                            style = MonoStyle,
                            color = colors.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = onCloseWithoutAccepting,
                        modifier = Modifier.minimumInteractiveComponentSize().testTag("close_policy_webview_button")
                    ) {
                        Icon(Icons.Filled.Close, contentDescription = "Close privacy policy without accepting")
                    }
                }
            )
        },
        bottomBar = {
            Surface(
                color = colors.surfaceContainerLow,
                tonalElevation = 2.dp,
                border = BorderStroke(1.dp, colors.outlineVariant)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    ConsentCheckRow(
                        checked = policyRead,
                        onCheckedChange = { policyRead = it },
                        text = "I have read and understood the complete Privacy Policy."
                    )
                    ConsentCheckRow(
                        checked = diagnosticsAgreed,
                        onCheckedChange = { diagnosticsAgreed = it },
                        text = "I understand and agree that the five technical compatibility fields described above may be sent over HTTPS to the developer-managed Supabase service after consent."
                    )
                    ConsentCheckRow(
                        checked = termsAgreed,
                        onCheckedChange = { termsAgreed = it },
                        text = "I understand and agree to the Terms & Conditions, including the firmware-flashing risks and authorized-hardware requirement."
                    )
                    ConsentCheckRow(
                        checked = authorizeReceipt,
                        onCheckedChange = { authorizeReceipt = it },
                        text = "I explicitly authorize saving the date/time and policy version of this agreement to the shared Downloads consent JSON file so it can survive app uninstall."
                    )
                    Text(
                        "The consent receipt itself stays on this device. Separate diagnostic submissions described in the policy may be sent to Supabase after consent.",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant
                    )
                    if (!consentError.isNullOrBlank()) {
                        Text(consentError, style = MaterialTheme.typography.bodySmall, color = colors.error)
                    }
                    if (!storagePermissionError.isNullOrBlank()) {
                        Text(storagePermissionError, style = MaterialTheme.typography.bodySmall, color = colors.error)
                    }
                    if (!pageError.isNullOrBlank()) {
                        Text(pageError.orEmpty(), style = MaterialTheme.typography.bodySmall, color = colors.error)
                    }
                    Button(
                        onClick = onAccepted,
                        enabled = pageLoaded && pageError == null && policyRead && diagnosticsAgreed && termsAgreed && authorizeReceipt,
                        modifier = Modifier.fillMaxWidth().height(46.dp).testTag("accept_privacy_terms_button")
                    ) {
                        Text("Agree & Continue")
                    }
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier.fillMaxSize().padding(innerPadding)
        ) {
            AndroidView(
                factory = { webView },
                modifier = Modifier.fillMaxSize().testTag("privacy_policy_webview")
            )
            if (!pageLoaded && pageError == null) {
                Text(
                    "Loading the official privacy policy…",
                    modifier = Modifier.align(Alignment.Center).background(colors.surface.copy(alpha = 0.9f)).padding(12.dp),
                    color = colors.onSurface,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }
}

@Composable
private fun ConsentCheckRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    text: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(checked = checked, onCheckedChange = onCheckedChange)
        Text(
            text = text,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Suppress("DEPRECATION")
private fun createHardenedPolicyWebView(
    context: android.content.Context,
    policyUri: Uri,
    onPageLoaded: () -> Unit,
    onError: (String) -> Unit
): WebView {
    return WebView(context).apply {
        setBackgroundColor(android.graphics.Color.parseColor("#07111B"))
        settings.apply {
            javaScriptEnabled = false
            domStorageEnabled = false
            databaseEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportMultipleWindows(false)
            setGeolocationEnabled(false)
            javaScriptCanOpenWindowsAutomatically = false
            loadsImagesAutomatically = true
            blockNetworkLoads = false
            builtInZoomControls = true
            displayZoomControls = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) safeBrowsingEnabled = true
        }

        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                return !PrivacyConsentManager.isAllowedPolicyUri(request?.url)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                return !PrivacyConsentManager.isAllowedPolicyUri(url?.let(Uri::parse))
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                if (!PrivacyConsentManager.isAllowedPolicyUri(url?.let(Uri::parse))) {
                    view?.stopLoading()
                    onError("Blocked an unexpected policy page location. Only the official HTTPS policy page is allowed.")
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (PrivacyConsentManager.isAllowedPolicyUri(url?.let(Uri::parse))) {
                    onPageLoaded()
                } else {
                    onError("The policy page did not finish at the approved HTTPS address.")
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: android.webkit.WebResourceResponse?
            ) {
                if (request?.isForMainFrame == true) {
                    val code = errorResponse?.statusCode ?: 0
                    if (code >= 400 || code < 200) {
                        onError("The official Privacy Policy server returned HTTP $code. Review cannot continue until the page loads successfully.")
                    }
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    onError(error?.description?.toString() ?: "Unable to load the online Privacy Policy.")
                }
            }
        }

        val safeUri = if (PrivacyConsentManager.isAllowedPolicyUri(policyUri)) policyUri else null
        if (safeUri == null) {
            onError("The configured Privacy Policy URL is not the approved HTTPS policy address.")
        } else {
            loadUrl(safeUri.toString())
        }
    }
}
