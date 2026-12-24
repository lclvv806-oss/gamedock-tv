package com.example.core.scrcpy

import android.content.Context
import android.hardware.usb.UsbDevice
import android.media.MediaCodec
import android.media.MediaFormat
import android.view.KeyEvent
import android.view.Surface
import com.example.core.adb.AdbConnection
import com.example.core.adb.AdbKeyStore
import com.example.core.adb.AdbStream
import com.example.core.adb.AdbTcpConnection
import com.example.core.adb.AdbUsbConnection
import com.example.core.logging.AppLogger
import com.example.core.model.ConnectionStep
import com.example.core.model.RemoteControlAction
import com.example.core.model.StreamSettings
import com.example.core.model.StreamTelemetry
import com.example.core.usb.AndroidUsbDeviceDiscovery
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedReader
import java.io.EOFException
import java.io.IOException
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Orchestrates a real ADB-over-USB -> scrcpy-server v2.4 -> MediaCodec H.264 + UHID session.
 */
class ScrcpySessionManager(
    private val context: Context,
    private val usbDiscovery: AndroidUsbDeviceDiscovery,
    private val keyStore: AdbKeyStore,
) {
    companion object {
        private const val TAG = "SCRCPY"
        private const val SERVER_ASSET_NAME = "scrcpy-server.jar"
        private const val REMOTE_SERVER_PATH = "/data/local/tmp/scrcpy-server.jar"
        private const val SCRCPY_VERSION = "2.4"

        private const val PACKET_FLAG_CONFIG = 1L shl 63
        private const val PACKET_FLAG_KEY_FRAME = 1L shl 62
        private const val CODEC_ID_H264 = 0x68323634 // "h264"
    }

    private val _telemetry = MutableStateFlow(StreamTelemetry())
    val telemetry: StateFlow<StreamTelemetry> = _telemetry.asStateFlow()

    private val running = AtomicBoolean(false)
    private val decoderStarted = AtomicBoolean(false)

    @Volatile
    private var adbConnection: AdbConnection? = null
    @Volatile
    private var shellStream: AdbStream? = null
    @Volatile
    private var videoStream: AdbStream? = null
    @Volatile
    private var controlStream: AdbStream? = null
    @Volatile
    private var mediaCodec: MediaCodec? = null
    @Volatile
    private var activeSurface: Surface? = null
    @Volatile
    private var currentSettings: StreamSettings = StreamSettings()
    @Volatile
    private var activeDeviceName: String = ""

    private val controlQueue = LinkedBlockingQueue<ByteArray>(512)
    private val keyboardState = HidKeyboardState()
    private var currentMouseButtons: Int = 0
    private var videoThread: Thread? = null
    private var controlThread: Thread? = null
    private var shellLogThread: Thread? = null

    /**
     * Connects ADB, pushes official scrcpy-server v2.4, starts the server process,
     * and opens video + control streams. Call [attachSurface] once SurfaceView is ready.
     */
    fun connectAndStartServer(
        usbDevice: UsbDevice,
        displayName: String,
        settings: StreamSettings,
        onStep: (ConnectionStep) -> Unit,
    ) {
        val manager = usbDiscovery.usbManager
            ?: throw IOException("UsbManager недоступен на этом устройстве")
        connectAndStart(AdbUsbConnection(manager, usbDevice, keyStore), displayName, settings, onStep)
    }

    fun connectAndStartServerTcp(
        host: String,
        port: Int,
        displayName: String,
        settings: StreamSettings,
        onStep: (ConnectionStep) -> Unit,
    ) {
        connectAndStart(AdbTcpConnection(host, port, keyStore), displayName, settings, onStep)
    }

    private fun connectAndStart(
        adb: AdbConnection,
        displayName: String,
        settings: StreamSettings,
        onStep: (ConnectionStep) -> Unit,
    ) {
        stopSession()

        currentSettings = settings
        activeDeviceName = displayName
        running.set(true)
        decoderStarted.set(false)
        controlQueue.clear()
        currentMouseButtons = 0
        keyboardState.releaseAll()

        _telemetry.value = StreamTelemetry(
            deviceName = displayName,
            fps = settings.frameRate.fps,
            bitrateMbps = settings.bitrateMbps,
            waitingForFirstFrame = true,
            errorMessage = null,
        )

        try {
            onStep(ConnectionStep.ADB_HANDSHAKE)
            adbConnection = adb
            adb.connect(
                onAwaitingUserAllow = { onStep(ConnectionStep.USER_ALLOW_ON_PHONE) },
                authTimeoutMs = 90_000L,
            )

            if (!running.get()) throw IOException("Подключение отменено")
            onStep(ConnectionStep.PUSH_AND_START_SCRCPY)

            // Push bundled official scrcpy-server v2.4 from assets
            val serverBytes = context.assets.open(SERVER_ASSET_NAME).use { it.readBytes() }
            if (serverBytes.isEmpty()) {
                throw IOException("Пустой файл $SERVER_ASSET_NAME в assets")
            }
            adb.pushFile(REMOTE_SERVER_PATH, serverBytes)

            val scid = SecureRandom().nextInt(Int.MAX_VALUE)
            val scidHex = "%08x".format(scid)
            val socketName = "localabstract:scrcpy_$scidHex"
            val bitrateBps = settings.bitrateMbps * 1_000_000
            val maxSize = settings.quality.maxSize
            val maxFps = settings.frameRate.fps

            val command = buildString {
                append("CLASSPATH=$REMOTE_SERVER_PATH app_process / com.genymobile.scrcpy.Server $SCRCPY_VERSION ")
                append("scid=$scidHex ")
                append("log_level=info ")
                append("tunnel_forward=true ")
                append("audio=false ")
                append("video=true ")
                append("video_codec=h264 ")
                append("control=true ")
                append("max_size=$maxSize ")
                append("video_bit_rate=$bitrateBps ")
                append("max_fps=$maxFps ")
                append("send_dummy_byte=true ")
                append("send_device_meta=true ")
                append("send_codec_meta=true ")
                append("send_frame_meta=true ")
                append("cleanup=true ")
                append("power_on=true")
            }

            AppLogger.info(TAG, "Запуск scrcpy-server v$SCRCPY_VERSION: ${maxSize}px, $maxFps FPS, ${settings.bitrateMbps} Мбит/с")
            val shell = adb.openStream("shell:$command")
            shellStream = shell
            startShellLogThread(shell)

            // Retry opening localabstract video socket while scrcpy-server starts up
            val vStream = openSocketWithRetry(adb, socketName, attempts = 25, delayMs = 200L)
            videoStream = vStream

            // Read dummy byte sent on the first accepted socket
            val dummy = ByteArray(1)
            readFully(vStream, dummy)
            AppLogger.ok(TAG, "Видеосокет scrcpy открыт")

            // Open control socket
            val cStream = openSocketWithRetry(adb, socketName, attempts = 15, delayMs = 150L)
            controlStream = cStream
            AppLogger.ok(TAG, "Канал управления UHID открыт")

            // Read 64-byte device name sent by scrcpy-server
            val nameBuf = ByteArray(64)
            readFully(cStream = vStream, out = nameBuf)
            val phoneName = String(nameBuf, Charsets.UTF_8).substringBefore('\u0000').trim()
            if (phoneName.isNotEmpty()) {
                activeDeviceName = phoneName
                _telemetry.value = _telemetry.value.copy(deviceName = phoneName)
                AppLogger.ok(TAG, "Телефон: $phoneName")
            }

            // Read 12-byte video codec metadata header
            val codecHdr = ByteArray(12)
            readFully(vStream, codecHdr)
            val hdrBuf = ByteBuffer.wrap(codecHdr).order(ByteOrder.BIG_ENDIAN)
            val codecId = hdrBuf.int
            val width = hdrBuf.int
            val height = hdrBuf.int

            if (codecId != CODEC_ID_H264) {
                throw IOException("Неожиданный кодек от scrcpy-server: 0x${codecId.toString(16)} (ожидался H.264)")
            }
            AppLogger.ok(TAG, "Видеопоток H.264 готов: ${width}×${height}")
            _telemetry.value = _telemetry.value.copy(
                deviceName = activeDeviceName,
                width = width,
                height = height,
                waitingForFirstFrame = true,
            )

            // Start control writer & register UHID keyboard + mouse
            startControlThread(cStream)
            enqueueControl(
                HidDescriptors.buildUhidCreatePacket(
                    HidDescriptors.DEVICE_ID_KEYBOARD,
                    HidDescriptors.KEYBOARD_REPORT_DESCRIPTOR,
                ),
            )
            enqueueControl(
                HidDescriptors.buildUhidCreatePacket(
                    HidDescriptors.DEVICE_ID_MOUSE,
                    HidDescriptors.MOUSE_REPORT_DESCRIPTOR,
                ),
            )
            AppLogger.ok(TAG, "UHID клавиатура и мышь зарегистрированы")

            // Start H.264 video loop (waits cleanly for Surface attachment if needed)
            startVideoThread(vStream, width, height)
            onStep(ConnectionStep.CONNECTED)
        } catch (t: Throwable) {
            AppLogger.error(TAG, "Ошибка запуска сессии scrcpy", t)
            _telemetry.value = _telemetry.value.copy(errorMessage = t.message ?: "Ошибка подключения")
            stopSession()
            throw t
        }
    }

    private fun openSocketWithRetry(
        adb: AdbConnection,
        destination: String,
        attempts: Int,
        delayMs: Long,
    ): AdbStream {
        var lastError: Throwable? = null
        repeat(attempts) {
            if (!running.get()) throw IOException("Подключение отменено")
            try {
                return adb.openStream(destination, timeoutMs = 2000L)
            } catch (t: Throwable) {
                lastError = t
                Thread.sleep(delayMs)
            }
        }
        throw IOException("Не удалось подключиться к $destination: ${lastError?.message}")
    }

    fun attachSurface(surface: Surface?) {
        activeSurface = surface
        if (surface == null) {
            releaseCodec()
        }
    }

    private fun startShellLogThread(shell: AdbStream) {
        val thread = Thread({
            runCatching {
                BufferedReader(InputStreamReader(shell.asInputStream(), Charsets.UTF_8)).use { reader ->
                    while (running.get() && !shell.isClosed()) {
                        val line = reader.readLine() ?: break
                        if (line.isNotBlank()) {
                            AppLogger.info("SCRCPY-SRV", line)
                        }
                    }
                }
            }
        }, "GameDock-ScrcpyLog")
        thread.isDaemon = true
        shellLogThread = thread
        thread.start()
    }

    private fun startControlThread(stream: AdbStream) {
        val thread = Thread({
            try {
                while (running.get() && !stream.isClosed()) {
                    val packet = controlQueue.poll(500L, TimeUnit.MILLISECONDS) ?: continue
                    stream.write(packet)
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    AppLogger.error(TAG, "Ошибка канала управления UHID", t)
                }
            }
        }, "GameDock-ScrcpyControl")
        thread.isDaemon = true
        controlThread = thread
        thread.start()
    }

    private fun startVideoThread(stream: AdbStream, initialWidth: Int, initialHeight: Int) {
        val thread = Thread({
            var width = initialWidth.coerceAtLeast(320)
            var height = initialHeight.coerceAtLeast(240)
            val metaBuf = ByteArray(12)
            var codecConfigData: ByteArray? = null
            var framesCount = 0
            var lastFpsTimestamp = System.currentTimeMillis()
            var firstFrameLogged = false
            val bufferInfo = MediaCodec.BufferInfo()

            try {
                while (running.get() && !stream.isClosed()) {
                    readFully(stream, metaBuf)
                    val hdr = ByteBuffer.wrap(metaBuf).order(ByteOrder.BIG_ENDIAN)
                    val ptsAndFlags = hdr.long
                    val packetSize = hdr.int

                    if (packetSize <= 0 || packetSize > 8 * 1024 * 1024) {
                        throw IOException("Неверный размер H.264 пакета: $packetSize")
                    }

                    val payload = ByteArray(packetSize)
                    readFully(stream, payload)

                    val isConfig = (ptsAndFlags and PACKET_FLAG_CONFIG) != 0L
                    val isKeyFrame = (ptsAndFlags and PACKET_FLAG_KEY_FRAME) != 0L
                    val pts = if (isConfig) 0L else (ptsAndFlags and ((1L shl 62) - 1L))

                    if (isConfig) {
                        codecConfigData = payload
                    }

                    val surface = activeSurface
                    if (surface == null || !surface.isValid) {
                        // Drop video frames gently until SurfaceView is attached
                        continue
                    }

                    val codec = ensureCodec(surface, width, height, codecConfigData)
                    if (codec == null) continue

                    val inputIndex = codec.dequeueInputBuffer(10_000L)
                    if (inputIndex >= 0) {
                        val inBuffer = codec.getInputBuffer(inputIndex)
                        if (inBuffer != null) {
                            inBuffer.clear()
                            if (payload.size <= inBuffer.remaining()) {
                                inBuffer.put(payload)
                                val flags = when {
                                    isConfig -> MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                                    isKeyFrame -> MediaCodec.BUFFER_FLAG_KEY_FRAME
                                    else -> 0
                                }
                                codec.queueInputBuffer(inputIndex, 0, payload.size, pts, flags)
                            } else {
                                codec.queueInputBuffer(inputIndex, 0, 0, 0, 0)
                            }
                        }
                    }

                    // Drain all ready decoded frames directly to Surface
                    var outIndex = codec.dequeueOutputBuffer(bufferInfo, 0L)
                    while (outIndex >= 0) {
                        codec.releaseOutputBuffer(outIndex, true)
                        framesCount++
                        if (!firstFrameLogged) {
                            firstFrameLogged = true
                            _telemetry.value = _telemetry.value.copy(waitingForFirstFrame = false)
                            AppLogger.ok(TAG, "Первый кадр H.264 выведен на экран ТВ")
                        }
                        outIndex = codec.dequeueOutputBuffer(bufferInfo, 0L)
                    }

                    if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val fmt = codec.outputFormat
                        val w = fmt.getInteger(MediaFormat.KEY_WIDTH)
                        val h = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                        if (w > 0 && h > 0) {
                            width = w
                            height = h
                            _telemetry.value = _telemetry.value.copy(width = w, height = h)
                            AppLogger.info(TAG, "Формат видео изменён: ${w}×${h}")
                        }
                    }

                    val now = System.currentTimeMillis()
                    if (now - lastFpsTimestamp >= 1000L) {
                        val measuredFps = framesCount
                        framesCount = 0
                        lastFpsTimestamp = now
                        _telemetry.value = _telemetry.value.copy(fps = measuredFps)
                    }
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    AppLogger.error(TAG, "Ошибка декодирования H.264", t)
                    _telemetry.value = _telemetry.value.copy(
                        errorMessage = t.message ?: "Ошибка видеопотока",
                    )
                }
            } finally {
                releaseCodec()
            }
        }, "GameDock-H264Decoder")
        thread.isDaemon = true
        videoThread = thread
        thread.start()
    }

    private fun ensureCodec(
        surface: Surface,
        width: Int,
        height: Int,
        csdData: ByteArray?,
    ): MediaCodec? {
        mediaCodec?.let { return it }
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            if (csdData != null) {
                format.setByteBuffer("csd-0", ByteBuffer.wrap(csdData))
            }
            val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(format, surface, null, 0)
            codec.start()
            mediaCodec = codec
            decoderStarted.set(true)
            AppLogger.ok(TAG, "MediaCodec H.264 запущен (${width}×${height})")
            codec
        } catch (t: Throwable) {
            AppLogger.error(TAG, "Не удалось запустить MediaCodec", t)
            _telemetry.value = _telemetry.value.copy(errorMessage = "Ошибка MediaCodec: ${t.message}")
            null
        }
    }

    private fun releaseCodec() {
        val codec = mediaCodec ?: return
        mediaCodec = null
        decoderStarted.set(false)
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    private fun readFully(cStream: AdbStream, out: ByteArray) {
        var offset = 0
        while (offset < out.size) {
            val n = cStream.read(out, offset, out.size - offset)
            if (n <= 0) throw EOFException("Поток scrcpy закрыт")
            offset += n
        }
    }

    private fun enqueueControl(packet: ByteArray) {
        if (!running.get()) return
        if (!controlQueue.offer(packet)) {
            controlQueue.poll()
            controlQueue.offer(packet)
        }
    }

    fun sendRemoteAction(action: RemoteControlAction) {
        val keycode = when (action) {
            RemoteControlAction.BACK -> KeyEvent.KEYCODE_BACK
            RemoteControlAction.HOME -> KeyEvent.KEYCODE_HOME
            RemoteControlAction.MENU -> KeyEvent.KEYCODE_APP_SWITCH
        }
        enqueueControl(HidDescriptors.buildInjectKeycodePacket(KeyEvent.ACTION_DOWN, keycode))
        enqueueControl(HidDescriptors.buildInjectKeycodePacket(KeyEvent.ACTION_UP, keycode))
        AppLogger.info(TAG, "Кнопка: ${action.labelRu}")
    }

    fun sendHidKeyEvent(keyCode: Int, isDown: Boolean) {
        val report = keyboardState.onKeyEvent(keyCode, isDown) ?: return
        enqueueControl(HidDescriptors.buildUhidInputPacket(HidDescriptors.DEVICE_ID_KEYBOARD, report))
    }

    fun sendHidMouseMove(rawDx: Float, rawDy: Float, sensitivity: Float) {
        var remX = (rawDx * sensitivity).toInt()
        var remY = (rawDy * sensitivity).toInt()
        if (remX == 0 && remY == 0) return

        // Split fast mouse flicks into HID-safe signed byte chunks [-127, 127]
        while (remX != 0 || remY != 0) {
            val stepX = remX.coerceIn(-127, 127)
            val stepY = remY.coerceIn(-127, 127)
            remX -= stepX
            remY -= stepY
            val report = byteArrayOf(
                currentMouseButtons.toByte(),
                stepX.toByte(),
                stepY.toByte(),
                0,
            )
            enqueueControl(HidDescriptors.buildUhidInputPacket(HidDescriptors.DEVICE_ID_MOUSE, report))
        }
    }

    fun sendHidMouseButtons(buttonsMask: Int) {
        currentMouseButtons = buttonsMask
        val report = byteArrayOf(
            buttonsMask.toByte(),
            0,
            0,
            0,
        )
        enqueueControl(HidDescriptors.buildUhidInputPacket(HidDescriptors.DEVICE_ID_MOUSE, report))
    }

    fun sendHidMouseScroll(vScroll: Float) {
        val wheel = vScroll.toInt().coerceIn(-127, 127)
        if (wheel == 0) return
        val report = byteArrayOf(
            currentMouseButtons.toByte(),
            0,
            0,
            wheel.toByte(),
        )
        enqueueControl(HidDescriptors.buildUhidInputPacket(HidDescriptors.DEVICE_ID_MOUSE, report))
    }

    fun releaseAllHidInputs() {
        currentMouseButtons = 0
        enqueueControl(HidDescriptors.buildUhidInputPacket(HidDescriptors.DEVICE_ID_KEYBOARD, keyboardState.releaseAll()))
        enqueueControl(HidDescriptors.buildUhidInputPacket(HidDescriptors.DEVICE_ID_MOUSE, ByteArray(4)))
    }

    fun stopSession() {
        val wasRunning = running.getAndSet(false)
        controlQueue.clear()
        releaseCodec()
        runCatching { controlStream?.close() }
        runCatching { videoStream?.close() }
        runCatching { shellStream?.close() }
        runCatching { adbConnection?.close() }
        controlStream = null
        videoStream = null
        shellStream = null
        adbConnection = null
        if (wasRunning) {
            AppLogger.info(TAG, "Сессия трансляции остановлена")
        }
    }
}
