package org.nacre.authenticator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AegisTest {
    private val plain = fixture("aegis-plain.json")
    private val encrypted = fixture("aegis-encrypted.json")

    private fun fixture(name: String) =
        javaClass.classLoader!!.getResource(name)!!.readText()

    private fun assertEntries(tokens: List<Token>) {
        assertEquals(3, tokens.size)

        val (example, forge, bank) = tokens
        assertEquals("Example", example.issuer)
        assertEquals("alice@example.com", example.name)
        assertEquals("JBSWY3DPEHPK3PXP", base32Encode(example.secret))

        assertEquals("SHA256", forge.algorithm)
        assertEquals(8, forge.digits)
        assertEquals(60, forge.period)

        assertTrue(bank.counterBased)
        assertEquals(5L, bank.counter)
    }

    @Test
    fun parsesPlainExport() {
        assertFalse(Aegis.isEncrypted(plain))
        assertEntries(Aegis.parse(plain))
    }

    @Test
    fun decryptsEncryptedVault() {
        assertTrue(Aegis.isEncrypted(encrypted))
        assertEntries(Aegis.parse(encrypted, "hunter2"))
    }

    @Test
    fun rejectsWrongPassword() {
        assertThrows(WrongPasswordException::class.java) {
            Aegis.parse(encrypted, "wrong")
        }
    }

    @Test
    fun rejectsExcessiveScryptCost() {
        val hostile = encrypted.replace("\"n\": 1024", "\"n\": 1073741824")
        assertThrows(IllegalArgumentException::class.java) {
            Aegis.parse(hostile, "hunter2")
        }
    }

    @Test
    fun matchesRfc7914ScryptVector() {
        val key = scrypt("password".toByteArray(), "NaCl".toByteArray(), 1024, 8, 16, 64)
        val expected = "fdbabe1c9d3472007856e7190d01e9fe7c6ad7cbc8237830e7737663" +
            "4b3731622eaf30d92e22a3886ff109279d9830dac727afb94a83ee6d8360cbdfa2cc0640"
        assertEquals(expected, key.toHexString())
    }
}
