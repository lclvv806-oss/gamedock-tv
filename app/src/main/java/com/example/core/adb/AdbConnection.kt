package com.example.core.adb

import java.io.Closeable

/**
 * Common ADB transport contract shared by USB Host and TCP/Wi-Fi implementations.
 * Both carry the exact same ADB packet protocol (CNXN / AUTH / OPEN / OKAY / WRTE / CLSE / SYNC).
 */
interface AdbConnection : Closeable {
    val remoteBanner: String

    fun isConnected(): Boolean

    fun connect(
        onAwaitingUserAllow: () -> Unit,
        authTimeoutMs: Long = 90_000L,
    )

    fun openStream(destination: String, timeoutMs: Long = 10_000L): AdbStream

    fun pushFile(remotePath: String, bytes: ByteArray)

    fun sendStreamWrite(localId: Int, remoteId: Int, data: ByteArray)

    fun sendStreamClose(localId: Int, remoteId: Int)
}

internal data class AdbPacket(
    val command: Int,
    val arg0: Int,
    val arg1: Int,
    val payload: ByteArray,
)

internal object AdbProtocol {
    const val A_SYNC = 0x434e5953
    const val A_CNXN = 0x4e584e43
    const val A_OPEN = 0x4e45504f
    const val A_OKAY = 0x59414b4f
    const val A_CLSE = 0x45534c43
    const val A_WRTE = 0x45545257
    const val A_AUTH = 0x48545541

    const val ADB_VERSION = 0x01000000
    const val HOST_MAX_DATA = 256 * 1024
    const val SAFE_CHUNK_SIZE = 16 * 1024

    const val AUTH_TYPE_TOKEN = 1
    const val AUTH_TYPE_SIGNATURE = 2
    const val AUTH_TYPE_RSAPUBLICKEY = 3

    const val HEADER_SIZE = 24
    val EMPTY_BYTES = ByteArray(0)
}
