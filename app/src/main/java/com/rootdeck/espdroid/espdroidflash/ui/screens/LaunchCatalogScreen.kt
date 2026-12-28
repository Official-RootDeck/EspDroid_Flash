package com.rootdeck.espdroid.espdroidflash.ui.screens

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.rootdeck.espdroid.espdroidflash.R
import com.rootdeck.espdroid.espdroidflash.domain.CatalogUiState
import com.rootdeck.espdroid.espdroidflash.domain.OtgProbeStatus
import com.rootdeck.espdroid.espdroidflash.ui.theme.MonoStyle
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun LaunchCatalogScreen(
    catalog: CatalogUiState,
    onRetry: () -> Unit,
    onUseBundledFallback: () -> Unit,
    modifier: Modifier = Modifier,
    otgProbeStatus: OtgProbeStatus = OtgProbeStatus.AVAILABLE,
    launchStatusMessage: String? = null
) {
    val cs = MaterialTheme.colorScheme
    val isShowingLoading = otgProbeStatus == OtgProbeStatus.CHECKING || catalog.isLoading
    val statusText = when {
        otgProbeStatus == OtgProbeStatus.CHECKING ->
            launchStatusMessage?.takeIf { it.isNotBlank() } ?: "Checking USB OTG access…"
        !launchStatusMessage.isNullOrBlank() && catalog.isLoading ->
            launchStatusMessage
        else ->
            catalog.statusSubtitle.ifBlank { "Checking board list…" }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(cs.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 380.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            Image(
                painter = painterResource(id = R.drawable.esp_droid_flash_emblem),
                contentDescription = "Esp_Droid_Flash official logo",
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .size(96.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .border(1.dp, cs.outlineVariant, RoundedCornerShape(22.dp))
                    .testTag("launch_brand_logo")
            )

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "Esp_Droid_Flash",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = cs.onBackground,
                    textAlign = TextAlign.Center
                )
            }

            if (isShowingLoading) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    RotatingCyanLoadingBall(
                        modifier = Modifier
                            .size(52.dp)
                            .testTag("launch_catalog_spinner")
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.testTag("launch_catalog_status")
                    )
                }
            } else {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow),
                    border = BorderStroke(1.dp, cs.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            imageVector = Icons.Filled.CloudOff,
                            contentDescription = null,
                            tint = cs.error,
                            modifier = Modifier.size(28.dp)
                        )
                        Text(
                            text = "Unable to Load Board List",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = cs.onSurface,
                            textAlign = TextAlign.Center
                        )
                        Text(
                            text = catalog.errorMessage ?: "Network unavailable and no saved board list was found.",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = onRetry,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = cs.primary,
                                    contentColor = cs.onPrimary
                                ),
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("catalog_retry_button")
                            ) {
                                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Retry")
                            }
                            OutlinedButton(
                                onClick = onUseBundledFallback,
                                border = BorderStroke(1.dp, cs.outlineVariant),
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("catalog_use_bundled_button")
                            ) {
                                Text("Offline List")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RotatingCyanLoadingBall(modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val transition = rememberInfiniteTransition(label = "launch_ball_orbit")
    val angleDeg by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "orbit_angle"
    )

    val trackColor = cs.outlineVariant
    val accentCyan = cs.primary
    val glowCyan = cs.primary.copy(alpha = 0.28f)

    Canvas(modifier = modifier) {
        val strokePx = 3.dp.toPx()
        val ballRadius = 5.5.dp.toPx()
        val orbitRadius = (size.minDimension / 2f) - ballRadius - 2.dp.toPx()
        val center = Offset(size.width / 2f, size.height / 2f)

        drawCircle(
            color = trackColor,
            radius = orbitRadius,
            center = center,
            style = Stroke(width = strokePx)
        )

        drawArc(
            color = accentCyan.copy(alpha = 0.55f),
            startAngle = angleDeg - 100f,
            sweepAngle = 100f,
            useCenter = false,
            style = Stroke(width = strokePx, cap = StrokeCap.Round),
            topLeft = Offset(center.x - orbitRadius, center.y - orbitRadius),
            size = androidx.compose.ui.geometry.Size(orbitRadius * 2f, orbitRadius * 2f)
        )

        val rad = Math.toRadians(angleDeg.toDouble())
        val ballOffset = Offset(
            x = center.x + (orbitRadius * cos(rad)).toFloat(),
            y = center.y + (orbitRadius * sin(rad)).toFloat()
        )
        drawCircle(
            color = glowCyan,
            radius = ballRadius * 1.75f,
            center = ballOffset
        )
        drawCircle(
            color = accentCyan,
            radius = ballRadius,
            center = ballOffset
        )
    }
}
