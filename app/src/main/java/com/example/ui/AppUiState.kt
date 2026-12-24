package com.example.ui

import com.example.core.logging.LogEntry
import com.example.core.model.ConnectionStep
import com.example.core.model.DeviceInfo
import com.example.core.model.StreamSettings
import com.example.core.model.StreamTelemetry
import com.example.core.model.UsbState

enum class AppScreen {
    HOME,
    CONNECTING,
    STREAM,
    SETTINGS,
    GAMES,
    LOG,
}

enum class ConnectionMode {
    USB,
    WIFI,
}

data class AppUiState(
    val currentScreen: AppScreen = AppScreen.HOME,
    val connectionMode: ConnectionMode = ConnectionMode.USB,
    val wifiHost: String = "192.168.1.3",
    val wifiPort: String = "5555",
    val usbState: UsbState = UsbState.WAITING,
    val devices: List<DeviceInfo> = emptyList(),
    val selectedDeviceId: String? = null,
    val connectionStep: ConnectionStep = ConnectionStep.USB_PERMISSION,
    val connectionError: String? = null,
    val settings: StreamSettings = StreamSettings(),
    val telemetry: StreamTelemetry = StreamTelemetry(),
    val logEntries: List<LogEntry> = emptyList(),
    val lastStreamActionMessage: String? = null,
    val currentTimeText: String = "",
    val currentDateText: String = "",
) {
    val selectedDevice: DeviceInfo?
        get() = devices.firstOrNull { it.id == selectedDeviceId } ?: devices.firstOrNull()
}
