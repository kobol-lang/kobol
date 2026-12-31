package org.kobol_lang.stdlib

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class KobolSecurityTest {
    @Test fun `encrypt uses authenticated randomized format`() {
        val first = KobolSecurity.encrypt("customer-42", "any strong password")
        val second = KobolSecurity.encrypt("customer-42", "any strong password")

        assertTrue(first.startsWith("KSG1:"))
        assertNotEquals(first, second)
        assertEquals("customer-42", KobolSecurity.decrypt(first, "any strong password"))
        val payload = Base64.getDecoder().decode(first.substringAfter("KSG1:"))
        val iterations = ((payload[16].toInt() and 0xff) shl 24) or
            ((payload[17].toInt() and 0xff) shl 16) or
            ((payload[18].toInt() and 0xff) shl 8) or
            (payload[19].toInt() and 0xff)
        assertEquals(600_000, iterations)
    }

    @Test fun `decrypt rejects tampering and legacy ciphertext`() {
        val encrypted = KobolSecurity.encrypt("secret", "password")
        val bytes = Base64.getDecoder().decode(encrypted.substringAfter("KSG1:"))
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        val tampered = "KSG1:" + Base64.getEncoder().encodeToString(bytes)

        assertFailsWith<Exception> { KobolSecurity.decrypt(tampered, "password") }
        assertFailsWith<IllegalArgumentException> {
            KobolSecurity.decrypt(Base64.getEncoder().encodeToString(byteArrayOf(1)), "password")
        }
    }
}
