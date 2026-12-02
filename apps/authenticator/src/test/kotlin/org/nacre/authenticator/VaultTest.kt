package org.nacre.authenticator

import java.io.FileNotFoundException
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultTest {
    @Test
    fun roundTripsJson() {
        val token = parseUri("otpauth://hotp/Bank?secret=GEZDGNBV&counter=4")!!
        val vault = Vault(
            listOf(Entry(title = "Mail", password = "p", group = "W"), Entry.of(token)),
            "kdbx"
        )
        assertEquals(vault, Vault.fromJson(vault.toJson()))
    }

    @Test
    fun dropsDuplicateIdsWhenLoading() {
        val entry = Entry(title = "Mail")
        val json = Vault(listOf(entry, entry.copy(title = "Copy"))).toJson()
        assertEquals(listOf(entry), Vault.fromJson(json).entries)
    }

    @Test
    fun treatsOnlyMissingFilesAsAbsent() {
        assertNull(readOrNull { throw FileNotFoundException() })
        assertThrows(IOException::class.java) { readOrNull { throw IOException("busy") } }
    }

    @Test
    fun generatesPasswordWithEveryClass() {
        repeat(100) {
            val password = generatePassword(12, CHARACTER_CLASSES.keys)
            assertEquals(12, password.length)
            CHARACTER_CLASSES.values.forEach { pool ->
                assertTrue(password.any { it in pool })
            }
        }
    }

    @Test
    fun generatesFromSelectedClassesOnly() {
        val password = generatePassword(32, listOf("0-9"))
        assertTrue(password.all(Char::isDigit))
    }
}
