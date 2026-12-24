package com.example.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.components.TvNavigationRail
import com.example.ui.screens.ConnectingScreen
import com.example.ui.screens.GamesScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.LogScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.StreamScreen
import com.example.ui.theme.BackgroundDark

@Composable
fun GameDockApp(
    viewModel: MainViewModel,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val showRail = state.currentScreen == AppScreen.HOME ||
        state.currentScreen == AppScreen.GAMES ||
        state.currentScreen == AppScreen.SETTINGS ||
        state.currentScreen == AppScreen.LOG
    val isFullScreenStream = state.currentScreen == AppScreen.STREAM

    // Lightweight static radial gradient background (no blur or heavy shaders for Android 9 TV)
    val backgroundBrush = Brush.radialGradient(
        colors = listOf(
            Color(0xFF1A1B3A),
            BackgroundDark,
        ),
        radius = 1200f,
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(backgroundBrush)
            .then(
                if (isFullScreenStream) {
                    Modifier
                } else {
                    Modifier.windowInsetsPadding(WindowInsets.safeDrawing)
                },
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (showRail) {
                        Modifier.padding(start = 16.dp, top = 14.dp, bottom = 14.dp, end = 8.dp)
                    } else {
                        Modifier
                    },
                ),
        ) {
            if (showRail) {
                TvNavigationRail(
                    currentScreen = state.currentScreen,
                    onNavigate = viewModel::navigateTo,
                )
            }

            AnimatedContent(
                targetState = state.currentScreen,
                modifier = Modifier.weight(1f),
                transitionSpec = {
                    (fadeIn(animationSpec = tween(220)) + scaleIn(
                        initialScale = 0.97f,
                        animationSpec = spring(dampingRatio = 0.85f, stiffness = 420f),
                    )) togetherWith fadeOut(animationSpec = tween(160))
                },
                label = "screenTransition",
            ) { screen ->
                when (screen) {
                    AppScreen.HOME -> HomeScreen(
                        currentTime = state.currentTimeText,
                        currentDate = state.currentDateText,
                        connectionMode = state.connectionMode,
                        wifiHost = state.wifiHost,
                        wifiPort = state.wifiPort,
                        usbState = state.usbState,
                        devices = state.devices,
                        selectedDeviceId = state.selectedDeviceId,
                        settings = state.settings,
                        onConnectionModeChange = viewModel::setConnectionMode,
                        onWifiHostChange = viewModel::setWifiHost,
                        onWifiPortChange = viewModel::setWifiPort,
                        onSelectDevice = viewModel::selectDevice,
                        onRefreshDevices = viewModel::refreshDevices,
                        onRequestUsbPermission = viewModel::requestUsbPermission,
                        onConnectClick = viewModel::startConnection,
                        onOpenSettings = { viewModel.navigateTo(AppScreen.SETTINGS) },
                        onOpenLog = { viewModel.navigateTo(AppScreen.LOG) },
                    )

                    AppScreen.CONNECTING -> ConnectingScreen(
                        device = state.selectedDevice,
                        mode = state.connectionMode,
                        wifiAddress = "${state.wifiHost}:${state.wifiPort}",
                        currentStep = state.connectionStep,
                        errorMessage = state.connectionError,
                        settings = state.settings,
                        onCancel = viewModel::cancelConnecting,
                        onRetry = viewModel::startConnection,
                        onOpenLog = { viewModel.navigateTo(AppScreen.LOG) },
                    )

                    AppScreen.STREAM -> StreamScreen(
                        telemetry = state.telemetry,
                        lastActionMessage = state.lastStreamActionMessage,
                        onAttachSurface = viewModel::attachVideoSurface,
                        onRemoteAction = viewModel::sendRemoteAction,
                        onHidKeyEvent = viewModel::sendHidKeyEvent,
                        onHidMouseMove = viewModel::sendHidMouseMove,
                        onHidMouseButtons = viewModel::sendHidMouseButtons,
                        onHidMouseScroll = viewModel::sendHidMouseScroll,
                        onReleaseAllHidInputs = viewModel::releaseAllHidInputs,
                        onShowMessage = viewModel::showTransientStreamMessage,
                        onDisconnect = viewModel::disconnectStream,
                    )

                    AppScreen.SETTINGS -> SettingsScreen(
                        settings = state.settings,
                        onQualitySelected = viewModel::setVideoQuality,
                        onFrameRateSelected = viewModel::setFrameRate,
                        onStepBitrate = viewModel::stepBitrate,
                        onStepMouseSensitivity = viewModel::stepMouseSensitivity,
                        onResetDefaults = viewModel::resetSettings,
                        onBack = viewModel::navigateHome,
                    )

                    AppScreen.GAMES -> GamesScreen(
                        onBackHome = viewModel::navigateHome,
                    )

                    AppScreen.LOG -> LogScreen(
                        entries = state.logEntries,
                        onClear = viewModel::clearLogs,
                        onBack = viewModel::navigateHome,
                    )
                }
            }
        }
    }
}
