package org.nacre.authenticator

import app.keemobile.kotpass.cryptography.format.BaseCiphers
import app.keemobile.kotpass.cryptography.format.CipherProvider
import app.keemobile.kotpass.cryptography.format.TwofishCipher
import app.keemobile.kotpass.cryptography.EncryptedValue
import app.keemobile.kotpass.database.Credentials
import app.keemobile.kotpass.database.KeePassDatabase
import app.keemobile.kotpass.database.encode
import app.keemobile.kotpass.database.header.KdfParameters
import app.keemobile.kotpass.models.DatabaseContent
import app.keemobile.kotpass.models.Meta
import app.keemobile.kotpass.models.XmlContext
import app.keemobile.kotpass.xml.DefaultXmlContentParser
import app.keemobile.kotpass.xml.XmlContentParser
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import app.keemobile.kotpass.models.Entry as KeePassEntry

class KeePassTest {
    private val token = parseUri("otpauth://totp/Example:alice?secret=JBSWY3DPEHPK3PXP")!!

    private val entries = listOf(
        Entry(title = "Mail", username = "alice", password = "s3cret", url = "https://m"),
        Entry(title = "Bank", password = "pin", notes = "a\nb", group = "Finance"),
        Entry.of(token)
    )

    private fun export(
        cipher: CipherProvider = BaseCiphers.Aes,
        memory: ULong = 1UL shl 20,
        iterations: ULong = 2UL
    ) = ByteArrayOutputStream().also {
        KeePass.export(entries, "hunter2", it, cipher, memory, iterations)
    }.toByteArray()

    private fun withKdfValue(bytes: ByteArray, key: Char, value: Long): ByteArray {
        val marker = byteArrayOf(5, 1, 0, 0, 0, key.code.toByte(), 8, 0, 0, 0)
        return patch(bytes, marker, value)
    }

    private fun patch(bytes: ByteArray, marker: ByteArray, value: Long, size: Int = 8) =
        bytes.copyOf().also { patched ->
            val start = (0..bytes.size - marker.size).first {
                bytes.copyOfRange(it, it + marker.size).contentEquals(marker)
            }
            val buffer = ByteBuffer.wrap(patched, start + marker.size, size)
                .order(ByteOrder.LITTLE_ENDIAN)
            if (size == 8) buffer.putLong(value) else buffer.putInt(value.toInt())
        }

    private val credentials = Credentials.from(EncryptedValue.fromString("hunter2"))

    private fun kdbx4(transformXml: (String) -> String): ByteArray {
        val parser = object : XmlContentParser by DefaultXmlContentParser {
            override fun marshalContent(
                context: XmlContext.Encode,
                content: DatabaseContent,
                pretty: Boolean
            ) = transformXml(
                DefaultXmlContentParser.marshalContent(context, content, pretty)
            )
        }
        val database = KeePassDatabase.Ver4x.create("Root", Meta(), credentials)
        val kdf = (database.header.kdfParameters as KdfParameters.Argon2)
            .copy(memory = 1UL shl 20, iterations = 1UL)
        val cheap = database.copy(header = database.header.copy(kdfParameters = kdf))
        return ByteArrayOutputStream().also { cheap.encode(it, contentParser = parser) }
            .toByteArray()
    }

    private fun kdbx3() = ByteArrayOutputStream().also {
        val entry = KeePassEntry(UUID.randomUUID())
        val database = KeePassDatabase.Ver3x.create("Root", Meta(), credentials)
        val root = database.content.group.copy(entries = listOf(entry))
        database.copy(content = database.content.copy(group = root)).encode(it)
    }.toByteArray()

    private fun assertRoundTrip(bytes: ByteArray) {
        val imported = KeePass.parse(bytes, "hunter2")
        assertEquals(entries.toSet(), imported.toSet())
    }

    @Test
    fun roundTripsAes() = assertRoundTrip(export())

    @Test
    fun roundTripsChaCha20() = assertRoundTrip(export(BaseCiphers.ChaCha20))

    @Test
    fun importsTwofishWithArgon2id() = assertRoundTrip(export(TwofishCipher))

    @Test
    fun acceptsUserKdfSettings() {
        val bytes = export(TwofishCipher, memory = 64UL shl 20, iterations = 1UL)
        assertEquals(3, KeePass.parse(bytes, "hunter2").size)
    }

    @Test
    fun rejectsWrongPassword() {
        assertThrows(WrongPasswordException::class.java) {
            KeePass.parse(export(), "wrong")
        }
    }

    @Test
    fun rejectsExcessiveMemory() {
        assertThrows(KdfTooExpensiveException::class.java) {
            KeePass.parse(withKdfValue(export(), 'M', 2L shl 30), "hunter2")
        }
    }

    @Test
    fun rejectsMemoryAbove256MiB() {
        assertThrows(KdfTooExpensiveException::class.java) {
            KeePass.parse(withKdfValue(export(), 'M', 257L shl 20), "hunter2")
        }
    }

    @Test
    fun rejectsArgon2Parallelism() {
        val marker = byteArrayOf(4, 1, 0, 0, 0, 'P'.code.toByte(), 4, 0, 0, 0)
        assertThrows(KdfTooExpensiveException::class.java) {
            KeePass.parse(patch(export(), marker, 65, 4), "hunter2")
        }
    }

    @Test
    fun rejectsZeroIterations() {
        assertThrows(KdfTooExpensiveException::class.java) {
            KeePass.parse(withKdfValue(export(), 'I', 0), "hunter2")
        }
    }

    @Test
    fun importsKdbx3() = assertEquals(1, KeePass.parse(kdbx3(), "hunter2").size)

    @Test
    fun rejectsKdbx3AesKdfRounds() {
        val marker = byteArrayOf(6, 8, 0)
        assertThrows(KdfTooExpensiveException::class.java) {
            KeePass.parse(patch(kdbx3(), marker, 100_000_000), "hunter2")
        }
    }

    @Test
    fun rejectsDoctypeInDatabase() {
        val doctype = "<!DOCTYPE KeePassFile [<!ENTITY bomb \"boom\">]>"
        val bytes = kdbx4 { it.replaceFirst("<KeePassFile>", "$doctype<KeePassFile>") }
        assertThrows(UnsafeXmlException::class.java) { KeePass.parse(bytes, "hunter2") }
    }

    @Test
    fun rejectsInflatedDatabaseThroughImport() {
        val bytes = kdbx4 { it + " ".repeat(65 shl 20) }
        assertThrows(DatabaseTooLargeException::class.java) {
            KeePass.parse(bytes, "hunter2")
        }
    }

    @Test
    fun keepsHigherHotpCounterOnReimport() {
        val hotp = Entry.of(parseUri("otpauth://hotp/Bank?secret=GEZDGNBV&counter=9")!!)
        val older = hotp.copy(otp = hotp.otp!!.copy(counter = 2))
        val vault = Vault(listOf(hotp))
        assertEquals(1, vault.replacedBy(listOf(older)))
        assertEquals(9L, vault.merge(listOf(older)).entries.single().otp!!.counter)
    }

    @Test
    fun rejectsDecompressionBomb() {
        val bomb = ByteArrayOutputStream().also { output ->
            GZIPOutputStream(output).use { gzip ->
                val chunk = ByteArray(1 shl 20)
                repeat(65) { gzip.write(chunk) }
            }
        }.toByteArray()
        assertThrows(DatabaseTooLargeException::class.java) { checkInflatedSize(bomb) }
    }

    @Test
    fun reimportUpdatesInsteadOfDuplicating() {
        val first = KeePass.parse(export(), "hunter2")
        val edited = first.map { it.copy(notes = "changed") }
        val vault = Vault().merge(first).merge(edited).merge(first)
        assertEquals(first.size, vault.entries.distinctBy { it.id }.size)
        assertEquals(vault.entries.size, vault.entries.distinctBy { it.id }.size)
    }

    @Test
    fun rejectsExcessiveIterations() {
        assertThrows(KdfTooExpensiveException::class.java) {
            KeePass.parse(withKdfValue(export(), 'I', 1_000_000L), "hunter2")
        }
    }

    @Test
    fun rejectsOversizedFile() {
        assertThrows(IllegalArgumentException::class.java) {
            KeePass.parse(ByteArray(MAX_KDBX_BYTES + 1), "hunter2")
        }
    }

    @Test
    fun parsesKeePassXcOtpField() {
        val parsed = parseOtp(mapOf("otp" to token.uri()))
        assertEquals(token, parsed)
    }

    @Test
    fun parsesKeePass2TimeOtpFields() {
        val parsed = parseOtp(
            mapOf(
                "TimeOtp-Secret-Base32" to "JBSWY3DPEHPK3PXP",
                "TimeOtp-Algorithm" to "HMAC-SHA-256",
                "TimeOtp-Length" to "8",
                "TimeOtp-Period" to "60"
            ),
            "Site",
            "bob"
        )!!
        assertEquals("JBSWY3DPEHPK3PXP", base32Encode(parsed.secret))
        assertEquals("SHA256", parsed.algorithm)
        assertEquals(8, parsed.digits)
        assertEquals(60, parsed.period)
        assertEquals("Site: bob", parsed.label)
    }

    @Test
    fun parsesTimeOtpSecretEncodings() {
        val expected = "12345678901234567890".toByteArray()
        val hex = parseOtp(mapOf("TimeOtp-Secret-Hex" to expected.toHexString()))!!
        val encoded = "MTIzNDU2Nzg5MDEyMzQ1Njc4OTA="
        val base64 = parseOtp(mapOf("TimeOtp-Secret-Base64" to encoded))!!
        val text = parseOtp(mapOf("TimeOtp-Secret" to "12345678901234567890"))!!
        listOf(hex, base64, text).forEach {
            assertTrue(expected.contentEquals(it.secret))
        }
    }

    @Test
    fun ignoresEntriesWithoutOtp() {
        assertNull(parseOtp(mapOf("Title" to "x")))
    }
}
