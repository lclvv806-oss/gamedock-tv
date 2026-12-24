package com.example.core.adb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.example.core.adb.AdbProtocol.*
import com.example.core.logging.AppLogger
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure Kotlin ADB-over-USB Host transport (compatible with Android 9 / API 28+).
 * Supports CNXN, RSA AUTH (token/signature/pubkey), multiplexed streams, and SYNC file push.
 */
class AdbUsbConnection(
    private val usbManager: UsbManager,
    private val device: UsbDevice,
    private val keyStore: AdbKeyStore,
) : AdbConnection {

    companion object {
        private const val TAG = "ADB"

        const val ADB_CLASS = 255
        const val ADB_SUBCLASS = 66
        const val ADB_PROTOCOL = 1

        private const val USB_TIMEOUT_MS = 1500
        private const val READ_BUFFER_SIZE = 32 * 1024

        fun findAdbInterface(device: UsbDevice): UsbInterface? {
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass == ADB_CLASS &&
                    iface.interfaceSubclass == ADB_SUBCLASS &&
                    iface.interfaceProtocol == ADB_PROTOCOL
                ) {
                    return iface
                }
            }
            return null
        }
    }

    private var connection: UsbDeviceConnection? = null
    private var usbInterface: UsbInterface? = null
    private var endpointIn: UsbEndpoint? = null
    private var endpointOut: UsbEndpoint? = null

    private val closed = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private val writeLock = Any()
    private val nextLocalId = AtomicInteger(1)
    private val streams = ConcurrentHashMap<Int, AdbStream>()
    private var readerThread: Thread? = null
    @Volatile
    private var peerMaxPayload = SAFE_CHUNK_SIZE

    @Volatile
    override var remoteBanner: String = ""
        private set

    override fun isConnected(): Boolean = connected.get() && !closed.get()

    /**
     * Opens the USB ADB interface and performs the ADB handshake + RSA authorization.
     * Calls [onAwaitingUserAllow] once the public key is sent to the phone.
     */
    override fun connect(
        onAwaitingUserAllow: () -> Unit,
        authTimeoutMs: Long,
    ) {
        val iface = findAdbInterface(device)
            ?: throw IOException("Не найден ADB-интерфейс (255/66/1). Включите «Отладка по USB» на телефоне.")

        var epIn: UsbEndpoint? = null
        var epOut: UsbEndpoint? = null
        for (i in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN) epIn = ep
                else epOut = ep
            }
        }
        if (epIn == null || epOut == null) {
            throw IOException("Не найдены bulk-каналы USB IN/OUT для ADB")
        }

        val usbConn = usbManager.openDevice(device)
            ?: throw IOException("Не удалось открыть USB-устройство (проверьте разрешение USB)")

        if (!usbConn.claimInterface(iface, true)) {
            usbConn.close()
            throw IOException("Не удалось занять USB-интерфейс ADB (возможно, занят другим приложением)")
        }

        connection = usbConn
        usbInterface = iface
        endpointIn = epIn
        endpointOut = epOut

        AppLogger.info(TAG, "USB-интерфейс открыт (in=${epIn.maxPacketSize}, out=${epOut.maxPacketSize})")

        // Drain stale bytes if any left from previous session on older Android 9 controllers
        drainStaleInput()

        // Send CNXN
        val bannerBytes = "host::\u0000".toByteArray(Charsets.US_ASCII)
        sendPacket(A_CNXN, ADB_VERSION, HOST_MAX_DATA, bannerBytes)
        AppLogger.info(TAG, "Отправлен CNXN, ждём ответ телефона…")

        var sentSignature = false
        var sentPubKey = false
        val deadline = System.currentTimeMillis() + authTimeoutMs

        while (!closed.get() && System.currentTimeMillis() < deadline) {
            val pkt = readPacket(timeoutMs = 2000) ?: continue
            when (pkt.command) {
                A_AUTH -> {
                    if (pkt.arg0 == AUTH_TYPE_TOKEN) {
                        if (!sentSignature) {
                            sentSignature = true
                            AppLogger.info(TAG, "Получен AUTH TOKEN, подписываем ключом RSA…")
                            val signature = keyStore.signToken(pkt.payload)
                            sendPacket(A_AUTH, AUTH_TYPE_SIGNATURE, 0, signature)
                        } else if (!sentPubKey) {
                            sentPubKey = true
                            AppLogger.warn(TAG, "Ключ ещё не подтверждён — отправляем публичный ключ RSA на телефон")
                            onAwaitingUserAllow()
                            val pubKeyPayload = keyStore.getAdbPublicKeyPayload()
                            sendPacket(A_AUTH, AUTH_TYPE_RSAPUBLICKEY, 0, pubKeyPayload)
                        } else {
                            throw IOException("Телефон отклонил ключ RSA. Переподключите кабель и нажмите «Разрешить».")
                        }
                    }
                }

                A_CNXN -> {
                    peerMaxPayload = pkt.arg1.coerceIn(4096, SAFE_CHUNK_SIZE)
                    remoteBanner = String(pkt.payload, Charsets.UTF_8).trimEnd('\u0000')
                    connected.set(true)
                    AppLogger.ok(TAG, "ADB подключён: $remoteBanner (max=$peerMaxPayload)")
                    startReaderLoop()
                    return
                }

                else -> {
                    AppLogger.info(TAG, "Пропущен пакет во время рукопожатия: 0x${pkt.command.toString(16)}")
                }
            }
        }

        if (closed.get()) {
            throw IOException("Подключение отменено")
        }
        throw IOException("Истекло время ожидания подтверждения ADB на телефоне")
    }

    private fun startReaderLoop() {
        val thread = Thread({
            AppLogger.info(TAG, "Поток чтения ADB запущен")
            try {
                while (!closed.get()) {
                    val pkt = readPacket(timeoutMs = 2000) ?: continue
                    handleIncomingPacket(pkt)
                }
            } catch (t: Throwable) {
                if (!closed.get()) {
                    AppLogger.error(TAG, "Разрыв ADB-соединения", t)
                }
            } finally {
                close()
            }
        }, "GameDock-AdbReader")
        thread.isDaemon = true
        readerThread = thread
        thread.start()
    }

    private fun handleIncomingPacket(pkt: AdbPacket) {
        when (pkt.command) {
            A_OKAY -> {
                val stream = streams[pkt.arg1] ?: return
                stream.onOkay(pkt.arg0)
            }

            A_WRTE -> {
                val stream = streams[pkt.arg1]
                if (stream != null) {
                    stream.onWrite(pkt.payload)
                    runCatching { sendPacket(A_OKAY, pkt.arg1, pkt.arg0, EMPTY_BYTES) }
                } else {
                    runCatching { sendPacket(A_CLSE, 0, pkt.arg0, EMPTY_BYTES) }
                }
            }

            A_CLSE -> {
                val stream = streams.remove(pkt.arg1)
                stream?.onRemoteClose()
            }

            A_SYNC -> {
                // Keep-alive / ignore
            }
        }
    }

    override fun openStream(destination: String, timeoutMs: Long): AdbStream {
        check(isConnected()) { "ADB не подключён" }
        val localId = nextLocalId.getAndIncrement()
        val stream = AdbStream(this, localId)
        streams[localId] = stream
        val payload = "$destination\u0000".toByteArray(Charsets.UTF_8)
        sendPacket(A_OPEN, localId, 0, payload)
        if (!stream.awaitOpen(timeoutMs)) {
            streams.remove(localId)
            throw IOException("Не удалось открыть ADB-поток: $destination")
        }
        return stream
    }

    /**
     * Pushes [bytes] to [remotePath] using the standard ADB SYNC protocol (mode 0644).
     */
    override fun pushFile(remotePath: String, bytes: ByteArray) {
        AppLogger.info(TAG, "Отправка файла (${bytes.size / 1024} КБ) -> $remotePath")
        val stream = openStream("sync:")
        try {
            val remoteSpec = "$remotePath,33188".toByteArray(Charsets.UTF_8) // 0100644 octal = 33188
            val sendHdr = ByteBuffer.allocate(8 + remoteSpec.size).order(ByteOrder.LITTLE_ENDIAN)
            sendHdr.put("SEND".toByteArray(Charsets.US_ASCII))
            sendHdr.putInt(remoteSpec.size)
            sendHdr.put(remoteSpec)
            stream.write(sendHdr.array())

            val maxChunk = (peerMaxPayload - 16).coerceIn(1024, 16 * 1024)
            var offset = 0
            while (offset < bytes.size) {
                val count = minOf(maxChunk, bytes.size - offset)
                val dataPkt = ByteBuffer.allocate(8 + count).order(ByteOrder.LITTLE_ENDIAN)
                dataPkt.put("DATA".toByteArray(Charsets.US_ASCII))
                dataPkt.putInt(count)
                dataPkt.put(bytes, offset, count)
                stream.write(dataPkt.array())
                offset += count
            }

            val mtime = (System.currentTimeMillis() / 1000L).toInt()
            val donePkt = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            donePkt.put("DONE".toByteArray(Charsets.US_ASCII))
            donePkt.putInt(mtime)
            stream.write(donePkt.array())

            // Read 8-byte SYNC reply ("OKAY" or "FAIL")
            val reply = ByteArray(8)
            readFullyFromStream(stream, reply)
            val id = String(reply, 0, 4, Charsets.US_ASCII)
            if (id != "OKAY") {
                val msgLen = ByteBuffer.wrap(reply, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.coerceIn(0, 256)
                val msgBytes = ByteArray(msgLen)
                if (msgLen > 0) readFullyFromStream(stream, msgBytes)
                throw IOException("SYNC $id: ${String(msgBytes, Charsets.UTF_8)}")
            }

            val quitPkt = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            quitPkt.put("QUIT".toByteArray(Charsets.US_ASCII))
            quitPkt.putInt(0)
            runCatching { stream.write(quitPkt.array()) }

            AppLogger.ok(TAG, "Файл успешно загружен: $remotePath")
        } finally {
            runCatching { stream.close() }
        }
    }

    private fun readFullyFromStream(stream: AdbStream, out: ByteArray) {
        var offset = 0
        while (offset < out.size) {
            val n = stream.read(out, offset, out.size - offset)
            if (n <= 0) throw EOFException("SYNC-поток неожиданно закрыт")
            offset += n
        }
    }

    override fun sendStreamWrite(localId: Int, remoteId: Int, data: ByteArray) {
        var offset = 0
        val chunkLimit = peerMaxPayload.coerceIn(1024, SAFE_CHUNK_SIZE)
        while (offset < data.size) {
            val len = minOf(chunkLimit, data.size - offset)
            val slice = if (offset == 0 && len == data.size) data else data.copyOfRange(offset, offset + len)
            sendPacket(A_WRTE, localId, remoteId, slice)
            offset += len
        }
    }

    override fun sendStreamClose(localId: Int, remoteId: Int) {
        streams.remove(localId)
        if (!closed.get()) {
            runCatching { sendPacket(A_CLSE, localId, remoteId, EMPTY_BYTES) }
        }
    }

    private fun sendPacket(command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
        val conn = connection ?: throw IOException("USB-соединение закрыто")
        val epOut = endpointOut ?: throw IOException("USB OUT endpoint недоступен")

        var checksum = 0
        for (b in payload) {
            checksum += (b.toInt() and 0xFF)
        }

        val header = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(command)
        header.putInt(arg0)
        header.putInt(arg1)
        header.putInt(payload.size)
        header.putInt(checksum)
        header.putInt(command xor -1)
        val headerBytes = header.array()

        synchronized(writeLock) {
            bulkTransferAll(conn, epOut, headerBytes)
            if (payload.isNotEmpty()) {
                bulkTransferAll(conn, epOut, payload)
            }
        }
    }

    private fun bulkTransferAll(conn: UsbDeviceConnection, epOut: UsbEndpoint, data: ByteArray) {
        var offset = 0
        val maxPkt = epOut.maxPacketSize.coerceAtLeast(64)
        while (offset < data.size) {
            val chunk = minOf(16 * 1024, data.size - offset)
            val sent = conn.bulkTransfer(epOut, data, offset, chunk, 5000)
            if (sent < 0) {
                throw IOException("Ошибка USB bulkTransfer OUT (код=$sent)")
            }
            offset += sent
        }
        // Send zero-length packet if total transfer is an exact multiple of maxPacketSize
        if (data.isNotEmpty() && data.size % maxPkt == 0) {
            conn.bulkTransfer(epOut, EMPTY_BYTES, 0, 0, 1000)
        }
    }

    private val incomingBytes = ByteArray(READ_BUFFER_SIZE)
    private var inStart = 0
    private var inEnd = 0

    private fun readUsbBytes(target: ByteArray, timeoutMs: Int): Boolean {
        val conn = connection ?: throw IOException("USB-соединение закрыто")
        val epIn = endpointIn ?: throw IOException("USB IN endpoint недоступен")
        var offset = 0
        val deadline = System.currentTimeMillis() + timeoutMs
        while (offset < target.size) {
            val avail = inEnd - inStart
            if (avail > 0) {
                val copy = minOf(avail, target.size - offset)
                System.arraycopy(incomingBytes, inStart, target, offset, copy)
                inStart += copy
                offset += copy
            } else {
                val remaining = (deadline - System.currentTimeMillis()).toInt()
                if (offset == 0 && remaining <= 0) return false
                val waitMs = if (offset == 0) remaining.coerceIn(50, USB_TIMEOUT_MS) else USB_TIMEOUT_MS
                val n = conn.bulkTransfer(epIn, incomingBytes, 0, incomingBytes.size, waitMs)
                if (n < 0) {
                    if (offset == 0 && System.currentTimeMillis() < deadline) return false
                    if (closed.get()) throw IOException("USB закрыт")
                    if (offset == 0) return false
                    continue
                }
                if (n == 0) {
                    if (offset == 0) return false
                    continue
                }
                inStart = 0
                inEnd = n
            }
        }
        return true
    }

    private fun drainStaleInput() {
        val conn = connection ?: return
        val epIn = endpointIn ?: return
        val buf = ByteArray(4096)
        for (i in 0 until 4) {
            val n = conn.bulkTransfer(epIn, buf, 0, buf.size, 80)
            if (n <= 0) break
        }
    }

    private fun readPacket(timeoutMs: Int): AdbPacket? {
        val hdr = ByteArray(HEADER_SIZE)
        if (!readUsbBytes(hdr, timeoutMs)) return null
        val buf = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = buf.int
        val arg0 = buf.int
        val arg1 = buf.int
        val dataLen = buf.int
        buf.int // checksum
        val magic = buf.int

        if ((cmd xor -1) != magic) {
            AppLogger.warn(TAG, "Неверный magic в заголовке ADB: cmd=0x${cmd.toString(16)}")
            return null
        }
        if (dataLen < 0 || dataLen > HOST_MAX_DATA) {
            throw IOException("Некорректный размер пакета ADB: $dataLen")
        }

        val payload = ByteArray(dataLen)
        if (dataLen > 0) {
            if (!readUsbBytes(payload, 8000)) {
                throw IOException("Обрыв при чтении полезной нагрузки ADB ($dataLen байт)")
            }
        }
        return AdbPacket(cmd, arg0, arg1, payload)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        connected.set(false)
        streams.values.forEach { it.onRemoteClose() }
        streams.clear()
        runCatching {
            val iface = usbInterface
            if (iface != null) connection?.releaseInterface(iface)
        }
        runCatching { connection?.close() }
        connection = null
        usbInterface = null
        endpointIn = null
        endpointOut = null
    }

}

class AdbStream internal constructor(
    private val connection: AdbConnection,
    val localId: Int,
) : Closeable {

    private val openLock = Object()
    private val writeReadyLock = Object()

    @Volatile
    private var remoteId: Int = 0

    @Volatile
    private var opened: Boolean = false

    @Volatile
    private var closed: Boolean = false

    @Volatile
    private var readyToWrite: Boolean = true

    private val incomingChunks = LinkedBlockingQueue<ByteArray>()
    private var currentChunk: ByteArray? = null
    private var currentOffset = 0

    internal fun onOkay(remoteId: Int) {
        synchronized(openLock) {
            this.remoteId = remoteId
            this.opened = true
            openLock.notifyAll()
        }
        synchronized(writeReadyLock) {
            this.readyToWrite = true
            writeReadyLock.notifyAll()
        }
    }

    internal fun onWrite(data: ByteArray) {
        if (!closed && data.isNotEmpty()) {
            incomingChunks.offer(data)
        }
    }

    internal fun onRemoteClose() {
        closed = true
        synchronized(openLock) { openLock.notifyAll() }
        synchronized(writeReadyLock) { writeReadyLock.notifyAll() }
        incomingChunks.offer(EOF_SENTINEL)
    }

    internal fun awaitOpen(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(openLock) {
            while (!opened && !closed) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) return false
                openLock.wait(left)
            }
            return opened && !closed
        }
    }

    fun write(data: ByteArray) {
        if (closed) throw IOException("ADB-поток закрыт")
        synchronized(writeReadyLock) {
            val deadline = System.currentTimeMillis() + 8000L
            while (!readyToWrite && !closed) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) throw IOException("Таймаут ожидания OKAY от ADB")
                writeReadyLock.wait(left)
            }
            if (closed) throw IOException("ADB-поток закрыт")
            readyToWrite = false
        }
        connection.sendStreamWrite(localId, remoteId, data)
    }

    fun read(buffer: ByteArray, offset: Int, maxLength: Int): Int {
        if (maxLength == 0) return 0
        while (true) {
            val chunk = currentChunk
            if (chunk != null && currentOffset < chunk.size) {
                val copy = minOf(maxLength, chunk.size - currentOffset)
                System.arraycopy(chunk, currentOffset, buffer, offset, copy)
                currentOffset += copy
                if (currentOffset >= chunk.size) {
                    currentChunk = null
                    currentOffset = 0
                }
                return copy
            }
            val next = incomingChunks.poll(1000L, TimeUnit.MILLISECONDS)
            if (next == null) {
                if (closed) return -1
                continue
            }
            if (next === EOF_SENTINEL) return -1
            currentChunk = next
            currentOffset = 0
        }
    }

    fun asInputStream(): InputStream = object : InputStream() {
        private val single = ByteArray(1)
        override fun read(): Int {
            val n = read(single, 0, 1)
            return if (n <= 0) -1 else (single[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int =
            this@AdbStream.read(b, off, len)

        override fun close() = this@AdbStream.close()
    }

    fun isClosed(): Boolean = closed

    override fun close() {
        if (closed) return
        closed = true
        synchronized(openLock) { openLock.notifyAll() }
        synchronized(writeReadyLock) { writeReadyLock.notifyAll() }
        incomingChunks.offer(EOF_SENTINEL)
        connection.sendStreamClose(localId, remoteId)
    }

    companion object {
        private val EOF_SENTINEL = ByteArray(0)
    }
}
