package com.example.core.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import com.example.core.adb.AdbUsbConnection
import com.example.core.logging.AppLogger
import com.example.core.model.DeviceInfo
import com.example.core.model.UsbState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * Discovers real Android phones connected over USB Host API and handles USB permissions.
 */
class AndroidUsbDeviceDiscovery(private val context: Context) {
    companion object {
        private const val TAG = "USB"
        private const val ACTION_USB_PERMISSION = "com.aistudio.gamedock.USB_PERMISSION"
    }

    val usbManager: UsbManager? = context.getSystemService(Context.USB_SERVICE) as? UsbManager

    private val _usbState = MutableStateFlow(UsbState.WAITING)
    val usbState: StateFlow<UsbState> = _usbState.asStateFlow()

    private val _discoveredDevices = MutableStateFlow<List<DeviceInfo>>(emptyList())
    val discoveredDevices: StateFlow<List<DeviceInfo>> = _discoveredDevices.asStateFlow()

    private val rawDevices = ConcurrentHashMap<String, UsbDevice>()
    private var receiverRegistered = false
    private var pendingPermissionCallback: ((Boolean, UsbDevice?) -> Unit)? = null

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }

            when (action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    AppLogger.info(TAG, "USB-устройство подключено: ${device?.productName ?: device?.deviceName}")
                    refresh()
                }

                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    AppLogger.warn(TAG, "USB-устройство отключено: ${device?.productName ?: device?.deviceName}")
                    refresh()
                }

                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (granted) {
                        AppLogger.ok(TAG, "Разрешение USB получено для ${device?.productName ?: device?.deviceName}")
                    } else {
                        AppLogger.warn(TAG, "Разрешение USB отклонено пользователем")
                    }
                    refresh()
                    val cb = pendingPermissionCallback
                    pendingPermissionCallback = null
                    cb?.invoke(granted, device)
                }
            }
        }
    }

    fun start() {
        if (receiverRegistered) return
        if (usbManager == null) {
            _usbState.value = UsbState.ERROR
            AppLogger.error(TAG, "UsbManager недоступен на этом устройстве")
            return
        }
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_USB_PERMISSION)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(usbReceiver, filter)
            }
            receiverRegistered = true
        }.onFailure { t ->
            AppLogger.error(TAG, "Ошибка регистрации USB BroadcastReceiver", t)
        }
        refresh()
    }

    fun stop() {
        if (!receiverRegistered) return
        runCatching { context.unregisterReceiver(usbReceiver) }
        receiverRegistered = false
    }

    fun refresh() {
        val manager = usbManager ?: run {
            _usbState.value = UsbState.ERROR
            return
        }
        _usbState.value = UsbState.SEARCHING
        runCatching {
            val map = manager.deviceList ?: emptyMap()
            rawDevices.clear()

            val adbDevices = mutableListOf<DeviceInfo>()
            map.values.forEach { dev ->
                val hasAdb = AdbUsbConnection.findAdbInterface(dev) != null
                if (!hasAdb) return@forEach

                val key = dev.deviceName
                rawDevices[key] = dev
                val granted = manager.hasPermission(dev)
                val productName = runCatching { dev.productName }.getOrNull()?.takeIf { it.isNotBlank() }
                    ?: "Android USB (${"%04X:%04X".format(dev.vendorId, dev.productId)})"
                val manufacturer = runCatching { dev.manufacturerName }.getOrNull()?.takeIf { it.isNotBlank() }
                    ?: "USB Host"
                val serial = if (granted) runCatching { dev.serialNumber }.getOrNull() else null

                adbDevices.add(
                    DeviceInfo(
                        id = key,
                        usbDeviceName = dev.deviceName,
                        name = productName,
                        manufacturer = manufacturer,
                        serialNumber = serial,
                        vendorId = dev.vendorId,
                        productId = dev.productId,
                        hasUsbPermission = granted,
                        hasAdbInterface = true,
                    ),
                )
            }

            _discoveredDevices.value = adbDevices
            _usbState.value = if (adbDevices.isNotEmpty()) UsbState.DEVICE_FOUND else UsbState.WAITING
            if (adbDevices.isNotEmpty()) {
                AppLogger.info(TAG, "Найдено ADB-устройств по USB: ${adbDevices.size}")
            } else {
                AppLogger.info(TAG, "ADB-устройств не найдено (всего USB-устройств: ${map.size})")
            }
        }.onFailure { t ->
            _usbState.value = UsbState.ERROR
            AppLogger.error(TAG, "Ошибка сканирования USB", t)
        }
    }

    fun getRawDevice(deviceId: String): UsbDevice? = rawDevices[deviceId]

    fun requestPermission(deviceInfo: DeviceInfo, onResult: (Boolean, UsbDevice?) -> Unit) {
        val manager = usbManager ?: run {
            onResult(false, null)
            return
        }
        val dev = rawDevices[deviceInfo.id] ?: run {
            AppLogger.error(TAG, "USB-устройство исчезло: ${deviceInfo.name}")
            onResult(false, null)
            return
        }
        if (manager.hasPermission(dev)) {
            onResult(true, dev)
            return
        }

        AppLogger.info(TAG, "Запрос разрешения USB для ${deviceInfo.name}…")
        pendingPermissionCallback = onResult

        val intent = Intent(ACTION_USB_PERMISSION).apply {
            setPackage(context.packageName)
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getBroadcast(context, 0, intent, flags)
        runCatching {
            manager.requestPermission(dev, pendingIntent)
        }.onFailure { t ->
            pendingPermissionCallback = null
            AppLogger.error(TAG, "Не удалось запросить разрешение USB", t)
            onResult(false, null)
        }
    }
}
