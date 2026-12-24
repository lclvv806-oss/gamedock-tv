package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.model.ConnectionStep
import com.example.core.model.DeviceInfo
import com.example.core.model.StreamSettings
import com.example.ui.ConnectionMode
import com.example.ui.components.TvFocusableCard
import com.example.ui.theme.PrimaryViolet
import com.example.ui.theme.SecondaryBlue
import com.example.ui.theme.StatusError
import com.example.ui.theme.StatusErrorContainer
import com.example.ui.theme.StatusReady
import com.example.ui.theme.StatusWarning
import com.example.ui.theme.StatusWarningContainer
import com.example.ui.theme.TertiaryContainerDark

private data class StepDisplay(
    val step: ConnectionStep,
    val title: String,
    val description: String,
    val isActionHighlight: Boolean = false,
)

@Composable
fun ConnectingScreen(
    device: DeviceInfo?,
    mode: ConnectionMode,
    wifiAddress: String = "",
    currentStep: ConnectionStep,
    errorMessage: String?,
    settings: StreamSettings,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onOpenLog: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onCancel)

    val isWifi = mode == ConnectionMode.WIFI
    val deviceName = if (isWifi) {
        wifiAddress.ifBlank { "Android" }
    } else {
        device?.name ?: "Android"
    }
    val isFailed = currentStep == ConnectionStep.FAILED

    val steps = listOf(
        StepDisplay(
            step = ConnectionStep.USB_PERMISSION,
            title = if (isWifi) {
                stringResource(R.string.connecting_step_1_wifi_title)
            } else {
                stringResource(R.string.connecting_step_1_title)
            },
            description = if (isWifi) {
                stringResource(R.string.connecting_step_1_wifi_desc)
            } else {
                stringResource(R.string.connecting_step_1_desc)
            },
        ),
        StepDisplay(
            step = ConnectionStep.ADB_HANDSHAKE,
            title = stringResource(R.string.connecting_step_2_title),
            description = stringResource(R.string.connecting_step_2_desc),
        ),
        StepDisplay(
            step = ConnectionStep.USER_ALLOW_ON_PHONE,
            title = stringResource(R.string.connecting_step_3_title),
            description = if (isWifi) {
                stringResource(R.string.connecting_step_3_wifi_desc)
            } else {
                stringResource(R.string.connecting_step_3_desc)
            },
            isActionHighlight = true,
        ),
        StepDisplay(
            step = ConnectionStep.PUSH_AND_START_SCRCPY,
            title = stringResource(R.string.connecting_step_4_title),
            description = stringResource(R.string.connecting_step_4_desc, settings.quality.label),
        ),
    )

    Row(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Left visual column: lightweight animated USB connection bridge
        Surface(
            modifier = Modifier
                .weight(0.38f)
                .heightIn(min = 280.dp),
            shape = RoundedCornerShape(30.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, if (isFailed) StatusError.copy(alpha = 0.6f) else MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                ConnectionPulseBridge(
                    wifiMode = isWifi,
                    highlightWarning = currentStep == ConnectionStep.USER_ALLOW_ON_PHONE,
                    highlightError = isFailed,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp),
                )

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = deviceName,
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = when {
                            isFailed -> stringResource(R.string.connecting_status_error)
                            currentStep == ConnectionStep.USER_ALLOW_ON_PHONE -> stringResource(R.string.connecting_status_waiting)
                            currentStep == ConnectionStep.PUSH_AND_START_SCRCPY -> stringResource(R.string.connecting_status_starting)
                            else -> if (isWifi) {
                                stringResource(R.string.connecting_subtitle_wifi)
                            } else {
                                stringResource(R.string.connecting_subtitle)
                            }
                        },
                        style = MaterialTheme.typography.bodyLarge,
                        color = when {
                            isFailed -> StatusError
                            currentStep == ConnectionStep.USER_ALLOW_ON_PHONE -> StatusWarning
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
        }

        // Right column: Clear step checklist, real error box, and buttons
        Column(
            modifier = Modifier.weight(0.62f),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.connecting_title, deviceName),
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            steps.forEachIndexed { index, item ->
                val isDone = !isFailed && currentStep.stepIndex > item.step.stepIndex
                val isActive = !isFailed && currentStep == item.step
                ConnectionStepCard(
                    number = index + 1,
                    item = item,
                    isDone = isDone,
                    isActive = isActive,
                )
            }

            if (isFailed && !errorMessage.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = StatusErrorContainer,
                    border = BorderStroke(1.dp, StatusError.copy(alpha = 0.6f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            tint = StatusError,
                            modifier = Modifier.size(22.dp),
                        )
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.bodyMedium,
                            color = StatusError,
                        )
                    }
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TvFocusableCard(
                    onClick = onCancel,
                    shape = RoundedCornerShape(22.dp),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("connecting_cancel_button"),
                ) { _ ->
                    Row(
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = stringResource(R.string.connecting_action_cancel),
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }

                if (isFailed) {
                    TvFocusableCard(
                        onClick = onRetry,
                        shape = RoundedCornerShape(22.dp),
                        containerColor = MaterialTheme.colorScheme.primary,
                        unfocusedBorderColor = MaterialTheme.colorScheme.primary,
                        focusBorderColor = Color.White,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("connecting_retry_button"),
                    ) { _ ->
                        Row(
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = stringResource(R.string.connecting_action_retry),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onPrimary,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }

                TvFocusableCard(
                    onClick = onOpenLog,
                    shape = RoundedCornerShape(22.dp),
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("connecting_open_log_button"),
                ) { _ ->
                    Row(
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Terminal,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = stringResource(R.string.connecting_action_log),
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectionStepCard(
    number: Int,
    item: StepDisplay,
    isDone: Boolean,
    isActive: Boolean,
) {
    val bgColor by animateColorAsState(
        targetValue = when {
            isDone -> TertiaryContainerDark.copy(alpha = 0.72f)
            isActive && item.isActionHighlight -> StatusWarningContainer
            isActive -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f)
            else -> MaterialTheme.colorScheme.surfaceContainerLow
        },
        animationSpec = spring(),
        label = "stepBg",
    )

    val borderColor by animateColorAsState(
        targetValue = when {
            isDone -> StatusReady.copy(alpha = 0.55f)
            isActive && item.isActionHighlight -> StatusWarning
            isActive -> PrimaryViolet
            else -> MaterialTheme.colorScheme.outlineVariant
        },
        animationSpec = spring(),
        label = "stepBorder",
    )

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = bgColor,
        border = BorderStroke(if (isActive) 2.dp else 1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .background(
                        color = when {
                            isDone -> StatusReady.copy(alpha = 0.2f)
                            isActive && item.isActionHighlight -> StatusWarning.copy(alpha = 0.25f)
                            isActive -> PrimaryViolet.copy(alpha = 0.25f)
                            else -> MaterialTheme.colorScheme.surfaceContainerHighest
                        },
                        shape = CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    isDone -> Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = StatusReady,
                        modifier = Modifier.size(22.dp),
                    )
                    isActive -> CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.5.dp,
                        color = if (item.isActionHighlight) StatusWarning else PrimaryViolet,
                    )
                    else -> Text(
                        text = "$number",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = when {
                        isDone -> StatusReady
                        isActive && item.isActionHighlight -> StatusWarning
                        isActive -> MaterialTheme.colorScheme.onSurface
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = item.description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (item.isActionHighlight && isActive) {
                Icon(
                    imageVector = Icons.Rounded.Security,
                    contentDescription = null,
                    tint = StatusWarning,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}

@Composable
private fun ConnectionPulseBridge(
    wifiMode: Boolean,
    highlightWarning: Boolean,
    highlightError: Boolean,
    modifier: Modifier = Modifier,
) {
    val infiniteTransition = rememberInfiniteTransition(label = "connectBridge")
    val pulse by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "pulseProgress",
    )

    val ringColor = when {
        highlightError -> StatusError
        highlightWarning -> StatusWarning
        else -> PrimaryViolet
    }

    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val centerY = size.height / 2f
            val leftX = size.width * 0.16f
            val rightX = size.width * 0.84f
            val midX = size.width / 2f

            if (!highlightError) {
                for (i in 0..1) {
                    val p = (pulse + i * 0.5f) % 1f
                    val radius = 22.dp.toPx() + p * 36.dp.toPx()
                    drawCircle(
                        color = ringColor.copy(alpha = (1f - p) * 0.45f),
                        radius = radius,
                        center = Offset(midX, centerY),
                        style = Stroke(width = 2.dp.toPx()),
                    )
                }
            }

            drawLine(
                color = ringColor.copy(alpha = 0.28f),
                start = Offset(leftX + 30.dp.toPx(), centerY),
                end = Offset(rightX - 30.dp.toPx(), centerY),
                strokeWidth = 4.dp.toPx(),
                cap = StrokeCap.Round,
            )

            if (!highlightError) {
                val startX = leftX + 30.dp.toPx()
                val endX = rightX - 30.dp.toPx()
                for (i in 0..2) {
                    val t = (pulse + i * 0.33f) % 1f
                    val x = startX + (endX - startX) * t
                    drawCircle(
                        color = if (i % 2 == 0) SecondaryBlue else ringColor,
                        radius = 4.dp.toPx(),
                        center = Offset(x, centerY),
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(modifier = Modifier.width(2.dp))
            Box(
                modifier = Modifier
                    .size(58.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(18.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Smartphone,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(30.dp),
                )
            }

            Box(
                modifier = Modifier
                    .size(46.dp)
                    .background(ringColor.copy(alpha = 0.2f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (highlightError) {
                        Icons.Rounded.ErrorOutline
                    } else if (wifiMode) {
                        Icons.Rounded.Wifi
                    } else {
                        Icons.Rounded.Usb
                    },
                    contentDescription = null,
                    tint = ringColor,
                    modifier = Modifier.size(24.dp),
                )
            }

            Box(
                modifier = Modifier
                    .size(58.dp)
                    .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(18.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Tv,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(30.dp),
                )
            }
            Spacer(modifier = Modifier.width(2.dp))
        }
    }
}
