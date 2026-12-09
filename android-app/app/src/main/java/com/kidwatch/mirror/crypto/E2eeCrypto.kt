package com.kidwatch.mirror.crypto

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-End Encryption (AES-256-GCM) derived from Device ID + Parent PIN.
 * Compatible 1:1 with WebCrypto SubtleCrypto in the Web Viewer.
 *
 * Wire format when encrypted:
 *   byte[0]      = originalFrameType | 0x80 (relay routes/caches keyframes without decrypting)
 *   byte[1..12]  = 12-byte random IV
 *   byte[13..N]  = AES-256-GCM ciphertext + 16-byte authentication tag
 */
class E2eeCrypto(deviceId: String, pin: String) {

    private val keySpec: SecretKeySpec
    private val secureRandom = SecureRandom()

    init {
        val material = "kidwatch-e2ee-v1:${deviceId.trim().uppercase()}:${pin.trim()}"
        val keyBytes = MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
        keySpec = SecretKeySpec(keyBytes, "AES")
    }

    fun encryptFramedPacket(plainPacket: ByteArray): ByteArray {
        if (plainPacket.size < 2) return plainPacket
        val iv = ByteArray(IV_SIZE)
        secureRandom.nextBytes(iv)

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, iv))
        val encrypted = cipher.doFinal(plainPacket, 1, plainPacket.size - 1)

        val out = ByteArray(1 + IV_SIZE + encrypted.size)
        out[0] = (plainPacket[0].toInt() or E2EE_FLAG).toByte()
        System.arraycopy(iv, 0, out, 1, IV_SIZE)
        System.arraycopy(encrypted, 0, out, 1 + IV_SIZE, encrypted.size)
        return out
    }

    fun decryptFramedPacket(rawPacket: ByteArray): Pair<Byte, ByteArray>? {
        if (rawPacket.size < 2) return null
        val header = rawPacket[0].toInt() and 0xff
        val isEncrypted = (header and E2EE_FLAG) != 0
        val baseType = (header and 0x7f).toByte()

        if (!isEncrypted) {
            return Pair(baseType, rawPacket.copyOfRange(1, rawPacket.size))
        }

        if (rawPacket.size < 1 + IV_SIZE + 16) return null
        return try {
            val iv = rawPacket.copyOfRange(1, 1 + IV_SIZE)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, iv))
            val plain = cipher.doFinal(rawPacket, 1 + IV_SIZE, rawPacket.size - (1 + IV_SIZE))
            Pair(baseType, plain)
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_SIZE = 12
        private const val TAG_BITS = 128
        private const val E2EE_FLAG = 0x80
    }
}
