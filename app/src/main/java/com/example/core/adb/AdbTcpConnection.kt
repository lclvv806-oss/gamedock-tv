package com.example.core.adb

import com.example.core.adb.AdbProtocol.*
import com.example.core.logging.AppLogger
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure Kotlin ADB-over-TCP (Wi-Fi) transport compatible with Android 9+ adbd.
 * Uses the same CNXN / RSA AUTH / multiplexed stream / SYNC protocol as the USB transport.
 *
 * On the phone enable "Wireless debugging" (Android 11+) or "ADB over Wi-Fi" via Developer
 * options, or run `adb tcpip 5555` once over USB. The RSA key from [AdbKeyStore] is shared
 * with the USB path, so an already authorized key connects without a prompt.
 */
class AdbTcpConnection(
    private val host: String,
    private val port: Int,
    private val keyStore: AdbKeyStore,
) : AdbConnection {

    companion object {
        private const val TAG = "ADB-WIFI"
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val SOCKET_TIMEOUT_MS = 2_000
        private const val PAYLOAD_TIMEOUT_MS = 10_000
    }

    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null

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

    override fun connect(
        onAwaitingUserAllow: () -> Unit,
        authTimeoutMs: Long,
    ) {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) throw IOException("Не указан IP-адрес телефона")
        val cleanPort = port.coerceIn(1, 65535)

        AppLogger.info(TAG, "TCP-подключение к $cleanHost:$cleanPort…")
        val sock = Socket()
        runCatching {
            sock.tcpNoDelay = true
            sock.soTimeout = SOCKET_TIMEOUT_MS
            sock.connect(InetSocketAddress(cleanHost, cleanPort), CONNECT_TIMEOUT_MS)
        }.onFailure { t ->
            runCatching { sock.close() }
            throw IOException(
                "Не удалось подключиться к $cleanHost:$cleanPort. " +
                    "Включите «Отладка по Wi-Fi» на телефоне (или adb tcpip 5555) и проверьте IP: ${t.message}",
                t,
            )
        }

        socket = sock
        input = sock.getInputStream()
        output = sock.getOutputStream()

        val bannerBytes = "host::\u0000".toByteArray(Charsets.US_ASCII)
        sendPacket(A_CNXN, ADB_VERSION, HOST_MAX_DATA, bannerBytes)
        AppLogger.info(TAG, "Отправлен CNXN, ждём ответ телефона…")

        var sentSignature = false
        var sentPubKey = false
        val deadline = System.currentTimeMillis() + authTimeoutMs

        while (!closed.get() && System.currentTimeMillis() < deadline) {
            val pkt = readPacket(SOCKET_TIMEOUT_MS) ?: continue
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
                            throw IOException("Телефон отклонил ключ RSA. Разрешите отладку по Wi-Fi на телефоне.")
                        }
                    }
                }

                A_CNXN -> {
                    peerMaxPayload = pkt.arg1.coerceIn(4096, SAFE_CHUNK_SIZE)
                    remoteBanner = String(pkt.payload, Charsets.UTF_8).trimEnd('\u0000')
                    connected.set(true)
                    AppLogger.ok(TAG, "ADB Wi-Fi подключён: $remoteBanner (max=$peerMaxPayload)")
                    startReaderLoop()
                    return
                }

                else -> {
                    AppLogger.info(TAG, "Пропущен пакет во время рукопожатия: 0x${pkt.command.toString(16)}")
                }
            }
        }

        if (closed.get()) throw IOException("Подключение отменено")
        throw IOException("Истекло время ожидания подтверждения ADB на телефоне")
    }

    private fun startReaderLoop() {
        val thread = Thread({
            AppLogger.info(TAG, "Поток чтения ADB (TCP) запущен")
            try {
                while (!closed.get()) {
                    val pkt = readPacket(SOCKET_TIMEOUT_MS) ?: continue
                    handleIncomingPacket(pkt)
                }
            } catch (t: Throwable) {
                if (!closed.get()) {
                    AppLogger.error(TAG, "Разрыв ADB Wi-Fi-соединения", t)
                }
            } finally {
                close()
            }
        }, "GameDock-AdbTcpReader")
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

    override fun pushFile(remotePath: String, bytes: ByteArray) {
        AppLogger.info(TAG, "Отправка файла (${bytes.size / 1024} КБ) -> $remotePath")
        val stream = openStream("sync:")
        try {
            val remoteSpec = "$remotePath,33188".toByteArray(Charsets.UTF_8)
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
        val out = output ?: throw IOException("TCP-соединение закрыто")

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
            out.write(headerBytes)
            if (payload.isNotEmpty()) {
                out.write(payload)
            }
            out.flush()
        }
    }

    private fun readPacket(timeoutMs: Int): AdbPacket? {
        val inp = input ?: throw IOException("TCP-соединение закрыто")
        runCatching { (socket ?: return null).soTimeout = timeoutMs }
        val hdr = ByteArray(HEADER_SIZE)
        if (!readFullyOrNull(inp, hdr)) return null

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
            runCatching { (socket ?: return null).soTimeout = PAYLOAD_TIMEOUT_MS }
            if (!readFullyOrNull(inp, payload)) {
                throw IOException("Обрыв при чтении полезной нагрузки ADB ($dataLen байт)")
            }
        }
        return AdbPacket(cmd, arg0, arg1, payload)
    }

    private fun readFullyOrNull(inp: InputStream, target: ByteArray): Boolean {
        var offset = 0
        while (offset < target.size) {
            val n = try {
                inp.read(target, offset, target.size - offset)
            } catch (t: SocketTimeoutException) {
                return false
            }
            if (n < 0) throw EOFException("ADB Wi-Fi-соединение закрыто телефоном")
            offset += n
        }
        return true
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        connected.set(false)
        streams.values.forEach { it.onRemoteClose() }
        streams.clear()
        runCatching { socket?.close() }
        socket = null
        input = null
        output = null
        readerThread = null
    }
}
