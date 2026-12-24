package com.example.core.adb

import android.content.Context
import android.util.Base64
import com.example.core.logging.AppLogger
import java.io.File
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher

/**
 * Generates, saves, and loads an RSA-2048 ADB keypair in app internal storage.
 * Produces AOSP-compatible RSAPublicKey structs and raw PKCS#1 v1.5 SHA-1 DigestInfo signatures
 * accepted by Android 10–15 adbd without requiring any companion app on the phone.
 */
class AdbKeyStore(context: Context) {
    companion object {
        private const val TAG = "RSA"
        private const val DIR_NAME = "adb_keys"
        private const val PRIVATE_KEY_FILE = "adb_private.pk8"
        private const val PUBLIC_KEY_FILE = "adb_public.der"
        private const val RSA_KEY_BITS = 2048
        private const val ANDROID_PUBKEY_MODULUS_WORDS = 64 // 2048 / 32

        // ASN.1 DigestInfo header for SHA-1 (RFC 8017 §9.2)
        private val SHA1_DIGEST_INFO_PREFIX = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
            0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
        )
    }

    private val keyDir = File(context.applicationContext.filesDir, DIR_NAME)
    private val privateFile = File(keyDir, PRIVATE_KEY_FILE)
    private val publicFile = File(keyDir, PUBLIC_KEY_FILE)

    @Volatile
    private var cachedKeyPair: KeyPair? = null

    @Synchronized
    fun getOrCreateKeyPair(): KeyPair {
        cachedKeyPair?.let { return it }

        if (privateFile.exists() && publicFile.exists()) {
            try {
                val kf = KeyFactory.getInstance("RSA")
                val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privateFile.readBytes()))
                val pub = kf.generatePublic(X509EncodedKeySpec(publicFile.readBytes()))
                val loaded = KeyPair(pub, priv)
                cachedKeyPair = loaded
                AppLogger.info(TAG, "Загружены сохранённые ключи RSA-2048")
                return loaded
            } catch (t: Throwable) {
                AppLogger.warn(TAG, "Не удалось прочитать старые ключи RSA, создаём новые: ${t.message}")
            }
        }

        AppLogger.info(TAG, "Генерация новой пары ключей RSA-2048…")
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(RSA_KEY_BITS)
        val kp = kpg.generateKeyPair()

        runCatching {
            if (!keyDir.exists()) keyDir.mkdirs()
            privateFile.writeBytes(kp.private.encoded)
            publicFile.writeBytes(kp.public.encoded)
            AppLogger.ok(TAG, "Ключи RSA-2048 сохранены в памяти ТВ")
        }.onFailure { t ->
            AppLogger.error(TAG, "Ошибка сохранения ключей RSA", t)
        }

        cachedKeyPair = kp
        return kp
    }

    /**
     * Signs a 20-byte ADB AUTH token using exact AOSP RSA-PKCS#1 v1.5 padding + SHA-1 DigestInfo.
     */
    fun signToken(token: ByteArray): ByteArray {
        val kp = getOrCreateKeyPair()
        val digestInfo = ByteArray(SHA1_DIGEST_INFO_PREFIX.size + token.size)
        System.arraycopy(SHA1_DIGEST_INFO_PREFIX, 0, digestInfo, 0, SHA1_DIGEST_INFO_PREFIX.size)
        System.arraycopy(token, 0, digestInfo, SHA1_DIGEST_INFO_PREFIX.size, token.size)

        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, kp.private)
        return cipher.doFinal(digestInfo)
    }

    /**
     * Encodes the public key in Android's `RSAPublicKey` base64 format terminated with `\0`.
     */
    fun getAdbPublicKeyPayload(identifier: String = "gamedock@tv"): ByteArray {
        val pubKey = getOrCreateKeyPair().public as RSAPublicKey
        val rawStruct = encodeAndroidRsaPublicKey(pubKey)
        val b64 = Base64.encodeToString(rawStruct, Base64.NO_WRAP)
        return "$b64 $identifier\u0000".toByteArray(Charsets.US_ASCII)
    }

    private fun encodeAndroidRsaPublicKey(pubKey: RSAPublicKey): ByteArray {
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n = pubKey.modulus
        val r = BigInteger.ONE.shiftLeft(RSA_KEY_BITS)
        val rr = r.multiply(r).mod(n)
        val rem = n.remainder(r32)
        val n0inv = rem.modInverse(r32).negate().and(BigInteger.valueOf(0xFFFFFFFFL)).toInt()

        val buffer = ByteBuffer.allocate(4 + 4 + ANDROID_PUBKEY_MODULUS_WORDS * 4 * 2 + 4)
            .order(ByteOrder.LITTLE_ENDIAN)

        buffer.putInt(ANDROID_PUBKEY_MODULUS_WORDS)
        buffer.putInt(n0inv)

        var nCopy = n
        for (i in 0 until ANDROID_PUBKEY_MODULUS_WORDS) {
            val dr = nCopy.divideAndRemainder(r32)
            nCopy = dr[0]
            buffer.putInt(dr[1].toInt())
        }

        var rrCopy = rr
        for (i in 0 until ANDROID_PUBKEY_MODULUS_WORDS) {
            val dr = rrCopy.divideAndRemainder(r32)
            rrCopy = dr[0]
            buffer.putInt(dr[1].toInt())
        }

        buffer.putInt(pubKey.publicExponent.toInt())
        return buffer.array()
    }
}
