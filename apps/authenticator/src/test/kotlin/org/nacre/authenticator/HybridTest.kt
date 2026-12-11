package org.nacre.authenticator

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HybridTest {
    @Test
    fun decodesDigitChunksAsLittleEndian() {
        assertArrayEquals(byteArrayOf(1), digitsToBytes("001"))
        assertArrayEquals(byteArrayOf(0, 1), digitsToBytes("00256"))
        assertArrayEquals(ByteArray(7) { -1 }, digitsToBytes("72057594037927935"))
        assertNull(digitsToBytes("0001"))
        assertNull(digitsToBytes("256"))
    }

    @Test
    fun readsCborMaps() {
        val bytes = Cbor.encode(mapOf(1 to "a", 2 to listOf(true, -7), 3 to byteArrayOf(9)))
        val map = CborReader(bytes).read() as Map<*, *>
        assertEquals("a", map[1L])
        assertEquals(listOf(true, -7L), map[2L])
        assertArrayEquals(byteArrayOf(9), map[3L] as ByteArray)
    }

    @Test
    fun crypterPadsAndRoundTrips() {
        val first = ByteArray(32) { 1 }
        val second = ByteArray(32) { 2 }
        val phone = Crypter(first, second)
        val computer = Crypter(second, first)
        repeat(3) {
            val message = ByteArray(it * 40) { index -> index.toByte() }
            val sealed = phone.encrypt(message)
            assertEquals(0, (sealed.size - 16) % 32)
            assertArrayEquals(message, computer.decrypt(sealed))
        }
    }

    @Test
    fun hkdfMatchesRfc5869() {
        val secret = ByteArray(22) { 0x0b }
        val salt = ByteArray(13) { it.toByte() }
        val info = ByteArray(10) { (0xf0 + it).toByte() }
        val expected = "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf" +
            "34007208d5b887185865"
        val output = hkdf(secret, salt, info, 42).joinToString("") { "%02x".format(it) }
        assertEquals(expected, output)
    }
}
