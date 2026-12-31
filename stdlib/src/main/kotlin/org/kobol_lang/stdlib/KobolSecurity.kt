package org.kobol_lang.stdlib

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Security helpers for Kobol programs.
 *
 * Kobol syntax (all methods are @JvmStatic — called via CALL kobol.security.*):
 *   CALL kobol.security.sha256    USING input GIVING hash
 *   CALL kobol.security.md5       USING input GIVING hash
 *   CALL kobol.security.encrypt   USING plaintext, key GIVING ciphertext
 *   CALL kobol.security.decrypt   USING ciphertext, key GIVING plaintext
 *   CALL kobol.security.base64enc USING input GIVING encoded
 *   CALL kobol.security.base64dec USING encoded GIVING decoded
 */
object KobolSecurity {
    private const val AUTHENTICATED_FORMAT = "KSG1:"
    private const val SALT_BYTES = 16
    private const val NONCE_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val PBKDF2_ITERATIONS = 600_000
    private val random = SecureRandom()

    /** SHA-256 hash of [input], returned as lowercase hex string. */
    @JvmStatic fun sha256(input: String): String =
        digest("SHA-256", input)

    /**
     * MD5 hash of [input], returned as lowercase hex string.
     * Kept for legacy checksums and migration. Not safe for passwords, signatures, or integrity.
     */
    @JvmStatic fun md5(input: String): String =
        digest("MD5", input)

    private fun digest(algorithm: String, input: String): String {
        val bytes = MessageDigest.getInstance(algorithm).digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /**
     * AES-256-GCM encryption with PBKDF2-HMAC-SHA256 key derivation.
     * A random salt and 96-bit nonce are stored with each ciphertext.
     * Returns Base64-encoded ciphertext.
     */
    @JvmStatic fun encrypt(plaintext: String, key: String): String {
        require(key.isNotEmpty()) { "Encryption key is required" }
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            deriveKey(key, salt),
            GCMParameterSpec(GCM_TAG_BITS, nonce),
        )
        val body = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val iterations = intBytes(PBKDF2_ITERATIONS)
        return AUTHENTICATED_FORMAT + Base64.getEncoder()
            .encodeToString(salt + iterations + nonce + body)
    }

    /**
     * AES-256-GCM decryption.
     * Legacy unauthenticated AES-ECB ciphertext is rejected.
     */
    @JvmStatic fun decrypt(ciphertext: String, key: String): String {
        require(ciphertext.startsWith(AUTHENTICATED_FORMAT)) {
            "Legacy unauthenticated ciphertext is not supported"
        }
        require(key.isNotEmpty()) { "Encryption key is required" }
        val encoded = Base64.getDecoder()
            .decode(ciphertext.substring(AUTHENTICATED_FORMAT.length))
        require(encoded.size > SALT_BYTES + 4 + NONCE_BYTES + GCM_TAG_BITS / 8) {
            "Authenticated ciphertext is invalid"
        }
        val salt = encoded.copyOfRange(0, SALT_BYTES)
        val iterations = intValue(encoded, SALT_BYTES)
        require(iterations in 600_000..2_000_000) {
            "Authenticated ciphertext uses an unsupported KDF work factor"
        }
        val nonceOffset = SALT_BYTES + 4
        val nonce = encoded.copyOfRange(nonceOffset, nonceOffset + NONCE_BYTES)
        val body = encoded.copyOfRange(nonceOffset + NONCE_BYTES, encoded.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            deriveKey(key, salt, iterations),
            GCMParameterSpec(GCM_TAG_BITS, nonce),
        )
        return String(cipher.doFinal(body), Charsets.UTF_8)
    }

    /** Base64-encode [input]. */
    @JvmStatic fun base64enc(input: String): String =
        Base64.getEncoder().encodeToString(input.toByteArray(Charsets.UTF_8))

    /** Base64-decode [encoded] to plain text. */
    @JvmStatic fun base64dec(encoded: String): String =
        String(Base64.getDecoder().decode(encoded), Charsets.UTF_8)

    private fun deriveKey(
        password: String,
        salt: ByteArray,
        iterations: Int = PBKDF2_ITERATIONS,
    ): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(
            password.toCharArray(),
            salt,
            iterations,
            256,
        )
        return try {
            SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    private fun intBytes(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(),
        (value ushr 16).toByte(),
        (value ushr 8).toByte(),
        value.toByte(),
    )

    private fun intValue(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 24) or
            ((bytes[offset + 1].toInt() and 0xff) shl 16) or
            ((bytes[offset + 2].toInt() and 0xff) shl 8) or
            (bytes[offset + 3].toInt() and 0xff)
}
