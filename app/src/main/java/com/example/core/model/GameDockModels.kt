package com.example.core.model

enum class UsbState {
    WAITING,
    SEARCHING,
    DEVICE_FOUND,
    ERROR,
}

data class DeviceInfo(
    val id: String,
    val usbDeviceName: String,
    val name: String,
    val manufacturer: String,
    val serialNumber: String?,
    val vendorId: Int,
    val productId: Int,
    val hasUsbPermission: Boolean,
    val hasAdbInterface: Boolean,
) {
    val vidPidLabel: String
        get() = "%04X:%04X".format(vendorId, productId)
}

enum class ConnectionStep(val stepIndex: Int) {
    USB_PERMISSION(0),
    ADB_HANDSHAKE(1),
    USER_ALLOW_ON_PHONE(2),
    PUSH_AND_START_SCRCPY(3),
    CONNECTED(4),
    FAILED(-1),
}

enum class VideoQuality(
    val label: String,
    val shortDesc: String,
    val maxSize: Int,
) {
    Q480P("480p", "max_size=854", 854),
    Q720P("720p", "max_size=1280", 1280),
    Q1080P("1080p", "max_size=1920", 1920),
}

enum class FrameRate(val fps: Int, val label: String) {
    FPS_30(30, "30 FPS"),
    FPS_60(60, "60 FPS"),
}

data class StreamSettings(
    val quality: VideoQuality = VideoQuality.Q720P,
    val frameRate: FrameRate = FrameRate.FPS_60,
    val bitrateMbps: Int = 8,
    val mouseSensitivity: Float = 1.0f,
) {
    companion object {
        val BITRATE_OPTIONS = listOf(2, 4, 6, 8, 12, 16, 20)
        const val MIN_MOUSE_SENSITIVITY = 0.5f
        const val MAX_MOUSE_SENSITIVITY = 2.0f
        const val MOUSE_SENSITIVITY_STEP = 0.1f
    }
}

enum class RemoteControlAction(val labelRu: String) {
    BACK("Назад"),
    HOME("Домой"),
    MENU("Меню"),
}

data class StreamTelemetry(
    val deviceName: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val fps: Int = 0,
    val bitrateMbps: Int = 0,
    val waitingForFirstFrame: Boolean = true,
    val errorMessage: String? = null,
)
