package com.example.ui

import android.view.Surface
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.di.AppContainer
import com.example.core.logging.AppLogger
import com.example.core.model.ConnectionStep
import com.example.core.model.DeviceInfo
import com.example.core.model.FrameRate
import com.example.core.model.RemoteControlAction
import com.example.core.model.StreamSettings
import com.example.core.model.VideoQuality
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

class MainViewModel(
    private val container: AppContainer,
) : ViewModel() {

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        AppLogger.error("APP", "Ошибка выполнения", throwable)
    }

    private val _uiState = MutableStateFlow(AppUiState())
    val uiState: StateFlow<AppUiState> = _uiState.asStateFlow()

    private var connectJob: Job? = null
    private var actionBannerJob: Job? = null

    private val russianLocale = Locale("ru", "RU")
    private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm", russianLocale)
    private val dateFormatter = DateTimeFormatter.ofPattern("EEEE, d MMMM", russianLocale)

    init {
        AppLogger.info("APP", "GameDock запущен (minSdk 28, scrcpy v2.4, UHID)")
        startClock()
        container.usbDiscovery.start()
        observeDevices()
        observeUsbState()
        observeSettings()
        observeWifi()
        observeTelemetry()
        observeLogs()
    }

    private fun observeWifi() {
        viewModelScope.launch(exceptionHandler) {
            container.settingsRepository.wifiFlow.collectLatest { wifi ->
                _uiState.update {
                    it.copy(
                        wifiHost = wifi.host,
                        wifiPort = wifi.port.toString(),
                    )
                }
            }
        }
    }

    private fun idleStep(): ConnectionStep =
        if (_uiState.value.connectionMode == ConnectionMode.WIFI) {
            ConnectionStep.ADB_HANDSHAKE
        } else {
            ConnectionStep.USB_PERMISSION
        }

    private fun startClock() {
        viewModelScope.launch(exceptionHandler) {
            while (isActive) {
                val now = LocalDateTime.now()
                val rawDate = now.format(dateFormatter)
                val formattedDate = rawDate.replaceFirstChar {
                    if (it.isLowerCase()) it.titlecase(russianLocale) else it.toString()
                }
                _uiState.update {
                    it.copy(
                        currentTimeText = now.format(timeFormatter),
                        currentDateText = formattedDate,
                    )
                }
                delay(15_000L)
            }
        }
    }

    private fun observeDevices() {
        viewModelScope.launch(exceptionHandler) {
            container.usbDiscovery.discoveredDevices.collectLatest { devices ->
                _uiState.update { state ->
                    val nextSelected = state.selectedDeviceId?.takeIf { id ->
                        devices.any { it.id == id }
                    } ?: devices.firstOrNull()?.id
                    state.copy(
                        devices = devices,
                        selectedDeviceId = nextSelected,
                    )
                }
            }
        }
    }

    private fun observeUsbState() {
        viewModelScope.launch(exceptionHandler) {
            container.usbDiscovery.usbState.collectLatest { usb ->
                _uiState.update { it.copy(usbState = usb) }
            }
        }
    }

    private fun observeSettings() {
        viewModelScope.launch(exceptionHandler) {
            container.settingsRepository.settingsFlow.collectLatest { settings ->
                _uiState.update { it.copy(settings = settings) }
            }
        }
    }

    private fun observeTelemetry() {
        viewModelScope.launch(exceptionHandler) {
            container.scrcpySession.telemetry.collectLatest { telemetry ->
                _uiState.update { it.copy(telemetry = telemetry) }
            }
        }
    }

    private fun observeLogs() {
        viewModelScope.launch(exceptionHandler) {
            AppLogger.entries.collectLatest { entries ->
                _uiState.update { it.copy(logEntries = entries) }
            }
        }
    }

    fun navigateTo(screen: AppScreen) {
        if (screen != AppScreen.CONNECTING) {
            cancelConnectJob()
        }
        _uiState.update { it.copy(currentScreen = screen) }
    }

    fun navigateHome() {
        cancelConnectJob()
        viewModelScope.launch(Dispatchers.IO + exceptionHandler) {
            container.scrcpySession.stopSession()
        }
        _uiState.update {
            it.copy(
                currentScreen = AppScreen.HOME,
                connectionStep = idleStep(),
                connectionError = null,
                lastStreamActionMessage = null,
            )
        }
    }

    fun selectDevice(deviceId: String) {
        _uiState.update { it.copy(selectedDeviceId = deviceId) }
    }

    fun refreshDevices() {
        container.usbDiscovery.refresh()
    }

    fun requestUsbPermission(device: DeviceInfo) {
        container.usbDiscovery.requestPermission(device) { granted, _ ->
            if (granted) {
                container.usbDiscovery.refresh()
            }
        }
    }

    fun setConnectionMode(mode: ConnectionMode) {
        _uiState.update { it.copy(connectionMode = mode) }
    }

    fun setWifiHost(host: String) {
        _uiState.update { it.copy(wifiHost = host) }
    }

    fun setWifiPort(port: String) {
        _uiState.update { it.copy(wifiPort = port) }
    }

    fun startConnection() {
        if (_uiState.value.connectionMode == ConnectionMode.WIFI) {
            startWifiConnection()
            return
        }
        val device = _uiState.value.selectedDevice ?: run {
            AppLogger.warn("USB", "Нет выбранного устройства для подключения")
            return
        }

        cancelConnectJob()
        _uiState.update {
            it.copy(
                currentScreen = AppScreen.CONNECTING,
                connectionStep = idleStep(),
                connectionError = null,
            )
        }

        if (!device.hasUsbPermission) {
            AppLogger.info("USB", "Запрашиваем разрешение USB перед подключением к ${device.name}")
            container.usbDiscovery.requestPermission(device) { granted, rawDevice ->
                if (granted && rawDevice != null) {
                    launchScrcpyConnection(device.name, rawDevice)
                } else {
                    val msg = "Разрешение USB не предоставлено"
                    AppLogger.error("USB", msg)
                    _uiState.update {
                        it.copy(
                            connectionStep = ConnectionStep.FAILED,
                            connectionError = msg,
                        )
                    }
                }
            }
        } else {
            val rawDevice = container.usbDiscovery.getRawDevice(device.id)
            if (rawDevice == null) {
                val msg = "Устройство USB больше не подключено"
                AppLogger.error("USB", msg)
                _uiState.update {
                    it.copy(
                        connectionStep = ConnectionStep.FAILED,
                        connectionError = msg,
                    )
                }
                return
            }
            launchScrcpyConnection(device.name, rawDevice)
        }
    }

    private fun launchScrcpyConnection(displayName: String, rawDevice: android.hardware.usb.UsbDevice) {
        val settings = _uiState.value.settings
        connectJob = viewModelScope.launch(exceptionHandler) {
            try {
                withContext(Dispatchers.IO) {
                    container.scrcpySession.connectAndStartServer(
                        usbDevice = rawDevice,
                        displayName = displayName,
                        settings = settings,
                        onStep = { step ->
                            _uiState.update { state ->
                                state.copy(
                                    connectionStep = step,
                                    connectionError = null,
                                )
                            }
                        },
                    )
                }
                _uiState.update {
                    it.copy(
                        connectionStep = ConnectionStep.CONNECTED,
                        currentScreen = AppScreen.STREAM,
                        connectionError = null,
                    )
                }
            } catch (t: Throwable) {
                val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                _uiState.update {
                    it.copy(
                        connectionStep = ConnectionStep.FAILED,
                        connectionError = msg,
                    )
                }
            }
        }
    }

    private fun startWifiConnection() {
        val host = _uiState.value.wifiHost.trim()
        val port = _uiState.value.wifiPort.trim().toIntOrNull()
        if (host.isEmpty() || port == null || port !in 1..65535) {
            val msg = "Укажите IP телефона и порт (обычно 5555)"
            AppLogger.error("WIFI", msg)
            _uiState.update {
                it.copy(
                    currentScreen = AppScreen.CONNECTING,
                    connectionStep = ConnectionStep.FAILED,
                    connectionError = msg,
                )
            }
            return
        }

        cancelConnectJob()
        _uiState.update {
            it.copy(
                currentScreen = AppScreen.CONNECTING,
                connectionStep = ConnectionStep.ADB_HANDSHAKE,
                connectionError = null,
            )
        }
        viewModelScope.launch(exceptionHandler) {
            container.settingsRepository.updateWifi(host, port)
        }
        launchScrcpyConnectionTcp(host, port)
    }

    private fun launchScrcpyConnectionTcp(host: String, port: Int) {
        val settings = _uiState.value.settings
        connectJob = viewModelScope.launch(exceptionHandler) {
            try {
                withContext(Dispatchers.IO) {
                    container.scrcpySession.connectAndStartServerTcp(
                        host = host,
                        port = port,
                        displayName = host,
                        settings = settings,
                        onStep = { step ->
                            _uiState.update { state ->
                                state.copy(
                                    connectionStep = step,
                                    connectionError = null,
                                )
                            }
                        },
                    )
                }
                _uiState.update {
                    it.copy(
                        connectionStep = ConnectionStep.CONNECTED,
                        currentScreen = AppScreen.STREAM,
                        connectionError = null,
                    )
                }
            } catch (t: Throwable) {
                val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                _uiState.update {
                    it.copy(
                        connectionStep = ConnectionStep.FAILED,
                        connectionError = msg,
                    )
                }
            }
        }
    }

    fun cancelConnecting() {
        cancelConnectJob()
        viewModelScope.launch(Dispatchers.IO + exceptionHandler) {
            container.scrcpySession.stopSession()
        }
        _uiState.update {
            it.copy(
                currentScreen = AppScreen.HOME,
                connectionStep = idleStep(),
                connectionError = null,
            )
        }
    }

    fun disconnectStream() {
        viewModelScope.launch(Dispatchers.IO + exceptionHandler) {
            container.scrcpySession.stopSession()
        }
        _uiState.update {
            it.copy(
                currentScreen = AppScreen.HOME,
                connectionStep = idleStep(),
                connectionError = null,
                lastStreamActionMessage = null,
            )
        }
    }

    fun attachVideoSurface(surface: Surface?) {
        container.scrcpySession.attachSurface(surface)
    }

    fun sendRemoteAction(action: RemoteControlAction) {
        container.scrcpySession.sendRemoteAction(action)
        showTransientStreamMessage(action.labelRu)
    }

    fun sendHidKeyEvent(keyCode: Int, isDown: Boolean) {
        container.scrcpySession.sendHidKeyEvent(keyCode, isDown)
    }

    fun sendHidMouseMove(rawDx: Float, rawDy: Float) {
        container.scrcpySession.sendHidMouseMove(
            rawDx = rawDx,
            rawDy = rawDy,
            sensitivity = _uiState.value.settings.mouseSensitivity,
        )
    }

    fun sendHidMouseButtons(buttonsMask: Int) {
        container.scrcpySession.sendHidMouseButtons(buttonsMask)
    }

    fun sendHidMouseScroll(vScroll: Float) {
        container.scrcpySession.sendHidMouseScroll(vScroll)
    }

    fun releaseAllHidInputs() {
        container.scrcpySession.releaseAllHidInputs()
    }

    fun showTransientStreamMessage(message: String) {
        actionBannerJob?.cancel()
        _uiState.update { it.copy(lastStreamActionMessage = message) }
        actionBannerJob = viewModelScope.launch(exceptionHandler) {
            delay(2000L)
            _uiState.update { it.copy(lastStreamActionMessage = null) }
        }
    }

    fun setVideoQuality(quality: VideoQuality) {
        viewModelScope.launch(exceptionHandler) {
            container.settingsRepository.updateQuality(quality)
            AppLogger.info("SET", "Качество: ${quality.label} (${quality.shortDesc})")
        }
    }

    fun setFrameRate(frameRate: FrameRate) {
        viewModelScope.launch(exceptionHandler) {
            container.settingsRepository.updateFrameRate(frameRate)
            AppLogger.info("SET", "FPS: ${frameRate.fps}")
        }
    }

    fun stepBitrate(deltaStep: Int) {
        val options = StreamSettings.BITRATE_OPTIONS
        val current = _uiState.value.settings.bitrateMbps
        val index = options.indexOf(current).takeIf { it >= 0 } ?: 3
        val nextIndex = (index + deltaStep).coerceIn(0, options.lastIndex)
        val nextValue = options[nextIndex]
        viewModelScope.launch(exceptionHandler) {
            container.settingsRepository.updateBitrate(nextValue)
            AppLogger.info("SET", "Битрейт: $nextValue Мбит/с")
        }
    }

    fun stepMouseSensitivity(delta: Float) {
        val current = _uiState.value.settings.mouseSensitivity
        val next = (Math.round((current + delta) * 10f) / 10f)
            .coerceIn(StreamSettings.MIN_MOUSE_SENSITIVITY, StreamSettings.MAX_MOUSE_SENSITIVITY)
        viewModelScope.launch(exceptionHandler) {
            container.settingsRepository.updateMouseSensitivity(next)
            AppLogger.info("SET", "Чувствительность мыши: ${String.format(Locale.US, "%.1f", next)}×")
        }
    }

    fun resetSettings() {
        viewModelScope.launch(exceptionHandler) {
            container.settingsRepository.resetDefaults()
            AppLogger.info("SET", "Настройки сброшены по умолчанию")
        }
    }

    fun clearLogs() {
        AppLogger.clear()
    }

    private fun cancelConnectJob() {
        connectJob?.cancel()
        connectJob = null
    }

    override fun onCleared() {
        cancelConnectJob()
        actionBannerJob?.cancel()
        container.scrcpySession.stopSession()
        container.usbDiscovery.stop()
        super.onCleared()
    }

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return MainViewModel(container) as T
        }
    }
}
