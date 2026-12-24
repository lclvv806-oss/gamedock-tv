package com.example.data.preferences

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.core.model.FrameRate
import com.example.core.model.StreamSettings
import com.example.core.model.VideoQuality
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.gameDockDataStore by preferencesDataStore(name = "gamedock_settings")

data class WifiConnectionConfig(
    val host: String = "192.168.1.3",
    val port: Int = 5555,
)

class SettingsRepository(private val context: Context) {
    private object Keys {
        val QUALITY = stringPreferencesKey("video_quality")
        val FRAME_RATE = intPreferencesKey("frame_rate")
        val BITRATE_MBPS = intPreferencesKey("bitrate_mbps")
        val MOUSE_SENSITIVITY = floatPreferencesKey("mouse_sensitivity")
        val WIFI_HOST = stringPreferencesKey("wifi_host")
        val WIFI_PORT = intPreferencesKey("wifi_port")
    }

    val settingsFlow: Flow<StreamSettings> = context.gameDockDataStore.data.map { prefs ->
        val qualityName = prefs[Keys.QUALITY] ?: VideoQuality.Q720P.name
        val quality = VideoQuality.entries.firstOrNull { it.name == qualityName } ?: VideoQuality.Q720P
        val fpsValue = prefs[Keys.FRAME_RATE] ?: FrameRate.FPS_60.fps
        val fps = FrameRate.entries.firstOrNull { it.fps == fpsValue } ?: FrameRate.FPS_60
        val bitrate = prefs[Keys.BITRATE_MBPS] ?: 8
        val mouseSens = (prefs[Keys.MOUSE_SENSITIVITY] ?: 1.0f)
            .coerceIn(StreamSettings.MIN_MOUSE_SENSITIVITY, StreamSettings.MAX_MOUSE_SENSITIVITY)
        StreamSettings(
            quality = quality,
            frameRate = fps,
            bitrateMbps = bitrate,
            mouseSensitivity = mouseSens,
        )
    }

    suspend fun updateQuality(quality: VideoQuality) {
        context.gameDockDataStore.edit { it[Keys.QUALITY] = quality.name }
    }

    suspend fun updateFrameRate(frameRate: FrameRate) {
        context.gameDockDataStore.edit { it[Keys.FRAME_RATE] = frameRate.fps }
    }

    suspend fun updateBitrate(bitrateMbps: Int) {
        context.gameDockDataStore.edit { it[Keys.BITRATE_MBPS] = bitrateMbps }
    }

    val wifiFlow: Flow<WifiConnectionConfig> = context.gameDockDataStore.data.map { prefs ->
        WifiConnectionConfig(
            host = prefs[Keys.WIFI_HOST] ?: "192.168.1.3",
            port = (prefs[Keys.WIFI_PORT] ?: 5555).coerceIn(1, 65535),
        )
    }

    suspend fun updateWifi(host: String, port: Int) {
        context.gameDockDataStore.edit { prefs ->
            prefs[Keys.WIFI_HOST] = host.trim()
            prefs[Keys.WIFI_PORT] = port.coerceIn(1, 65535)
        }
    }

    suspend fun updateMouseSensitivity(value: Float) {
        val clamped = value.coerceIn(
            StreamSettings.MIN_MOUSE_SENSITIVITY,
            StreamSettings.MAX_MOUSE_SENSITIVITY,
        )
        context.gameDockDataStore.edit { it[Keys.MOUSE_SENSITIVITY] = clamped }
    }

    suspend fun resetDefaults() {
        context.gameDockDataStore.edit { prefs ->
            prefs[Keys.QUALITY] = VideoQuality.Q720P.name
            prefs[Keys.FRAME_RATE] = FrameRate.FPS_60.fps
            prefs[Keys.BITRATE_MBPS] = 8
            prefs[Keys.MOUSE_SENSITIVITY] = 1.0f
        }
    }
}
