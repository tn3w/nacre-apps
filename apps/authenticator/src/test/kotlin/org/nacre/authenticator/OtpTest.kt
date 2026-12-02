package org.nacre.authenticator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OtpTest {
    private val seeds = mapOf(
        "SHA1" to "12345678901234567890",
        "SHA256" to "12345678901234567890123456789012",
        "SHA512" to "1234567890".repeat(6) + "1234"
    )

    private val vectors = listOf(
        59L to listOf("94287082", "46119246", "90693936"),
        1111111109L to listOf("07081804", "68084774", "25091201"),
        1111111111L to listOf("14050471", "67062674", "99943326"),
        1234567890L to listOf("89005924", "91819424", "93441116"),
        2000000000L to listOf("69279037", "90698825", "38618901"),
        20000000000L to listOf("65353130", "77737706", "47863826")
    )

    @Test
    fun matchesRfc6238Vectors() {
        for ((time, codes) in vectors) {
            ALGORITHMS.zip(codes).forEach { (algorithm, expected) ->
                val secret = seeds.getValue(algorithm).toByteArray()
                val token = Token("", "", secret, algorithm = algorithm, digits = 8)
                assertEquals(expected, token.code(time))
            }
        }
    }

    @Test
    fun matchesRfc4226Vectors() {
        val expected = listOf("755224", "287082", "359152", "969429", "338314")
        expected.forEachIndexed { counter, code ->
            val secret = "12345678901234567890".toByteArray()
            assertEquals(code, hotp(secret, counter.toLong(), "SHA1", 6))
        }
    }

    @Test
    fun parsesAndRebuildsUri() {
        val link = "otpauth://totp/ACME%20Co:john@example.com?secret=JBSWY3DPEHPK3PXP" +
            "&issuer=ACME%20Co&algorithm=SHA256&digits=7&period=60"
        val token = parseUri(link)!!
        assertEquals("ACME Co", token.issuer)
        assertEquals("john@example.com", token.name)
        assertEquals("SHA256", token.algorithm)
        assertEquals(7, token.digits)
        assertEquals(60, token.period)
        assertEquals("JBSWY3DPEHPK3PXP", base32Encode(token.secret))
        assertEquals(token, parseUri(token.uri()))
    }

    @Test
    fun parsesHotpUri() {
        val token = parseUri("otpauth://hotp/Bank?secret=GEZDGNBV&counter=4")!!
        assertEquals(true, token.counterBased)
        assertEquals(4L, token.counter)
        assertEquals("Bank", token.name)
    }

    @Test
    fun rejectsInvalidUris() {
        assertNull(parseUri("https://example.com"))
        assertNull(parseUri("otpauth://totp/x?secret=not!base32"))
        assertNull(parseUri("otpauth://totp/x?secret=JBSWY3DP&digits=9"))
        assertNull(parseUri("otpauth://totp/x?secret=JBSWY3DP&algorithm=MD5"))
    }
}
