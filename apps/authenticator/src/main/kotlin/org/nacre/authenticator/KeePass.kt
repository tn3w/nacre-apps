package org.nacre.authenticator

import app.keemobile.kotpass.constants.BasicField
import app.keemobile.kotpass.cryptography.EncryptedValue
import app.keemobile.kotpass.cryptography.format.BaseCiphers
import app.keemobile.kotpass.cryptography.format.CipherProvider
import app.keemobile.kotpass.cryptography.format.KdfProvider
import app.keemobile.kotpass.cryptography.format.TwofishCipher
import app.keemobile.kotpass.database.Credentials
import app.keemobile.kotpass.database.KeePassDatabase
import app.keemobile.kotpass.database.decode
import app.keemobile.kotpass.database.encode
import app.keemobile.kotpass.database.header.KdfParameters
import app.keemobile.kotpass.errors.CryptoError
import app.keemobile.kotpass.models.EntryFields
import app.keemobile.kotpass.models.EntryValue
import app.keemobile.kotpass.models.Meta
import app.keemobile.kotpass.models.XmlContext
import app.keemobile.kotpass.xml.DefaultXmlContentParser
import app.keemobile.kotpass.xml.XmlContentParser
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID
import java.util.zip.GZIPInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import app.keemobile.kotpass.models.Entry as KeePassEntry
import app.keemobile.kotpass.models.Group as KeePassGroup

class KdfTooExpensiveException : Exception("Key derivation settings are too expensive")

const val MAX_KDBX_BYTES = 32 shl 20
const val EXPORT_MEMORY = 67_108_864UL
const val EXPORT_ITERATIONS = 10UL

private const val MAX_MEMORY = 268_435_456UL
private const val MAX_INFLATED_BYTES = 64L shl 20
const val MAX_XML_BYTES = 16 shl 20
private const val MAX_ITERATIONS = 100UL
private const val MAX_PARALLELISM = 64U
private const val MAX_AES_ROUNDS = 50_000_000UL

private val ciphers = BaseCiphers.entries + TwofishCipher

private class InflationLimitedCipher(private val cipher: CipherProvider) :
    CipherProvider by cipher {
    override fun decrypt(key: ByteArray, iv: ByteArray, data: ByteArray) =
        cipher.decrypt(key, iv, data).also(::checkInflatedSize)
}

private open class LimitedInputStream(input: InputStream, private val limit: Long) :
    FilterInputStream(input) {
    private var total = 0L

    override fun read() =
        super.read().also { if (it >= 0) inspect(byteArrayOf(it.toByte())) }

    override fun read(buffer: ByteArray, offset: Int, length: Int) =
        super.read(buffer, offset, length).also {
            if (it > 0) inspect(buffer.copyOfRange(offset, offset + it))
        }

    protected open fun inspect(bytes: ByteArray) {
        total += bytes.size
        if (total > limit) throw DatabaseTooLargeException()
    }
}

private class XmlGuardStream(input: InputStream) :
    LimitedInputStream(input, MAX_XML_BYTES.toLong()) {
    private var window = 0

    override fun inspect(bytes: ByteArray) {
        super.inspect(bytes)
        bytes.forEach { byte ->
            window = (window shl 8 or (byte.toInt() and 0xFF)) and 0xFFFFFF
            if (window in declarations) throw UnsafeXmlException()
        }
    }

    private val declarations = listOf("<!D", "<!E").map {
        it.fold(0) { result, char -> result shl 8 or char.code }
    }
}

private object LimitedXmlParser : XmlContentParser by DefaultXmlContentParser {
    override fun unmarshalContent(
        source: InputStream,
        contextBlock: (Meta) -> XmlContext.Decode
    ) = DefaultXmlContentParser.unmarshalContent(XmlGuardStream(source), contextBlock)
}

class DatabaseTooLargeException : IOException("Database content is too large")

class UnsafeXmlException : IOException("Database uses a forbidden DOCTYPE or ENTITY")

fun checkInflatedSize(data: ByteArray) {
    val gzip = data.size > 2 && data[0] == 0x1f.toByte() && data[1] == 0x8b.toByte()
    if (!gzip) return
    val buffer = ByteArray(8192)
    LimitedInputStream(GZIPInputStream(data.inputStream()), MAX_INFLATED_BYTES).use {
        while (it.read(buffer) >= 0) continue
    }
}

private class KdfAccepted : Exception()

private val limits = object : KdfProvider {
    override fun transformKey(
        kdfParameters: KdfParameters,
        compositeKey: ByteArray
    ): ByteArray {
        if (!isAffordable(kdfParameters)) throw KdfTooExpensiveException()
        throw KdfAccepted()
    }

    private fun isAffordable(parameters: KdfParameters) = when (parameters) {
        is KdfParameters.Aes -> parameters.rounds <= MAX_AES_ROUNDS
        is KdfParameters.Argon2 -> parameters.memory <= MAX_MEMORY &&
            parameters.iterations in 1UL..MAX_ITERATIONS &&
            parameters.parallelism in 1U..MAX_PARALLELISM
    }
}

object KeePass {
    fun parse(bytes: ByteArray, password: String, keyFile: ByteArray? = null) =
        decode(bytes, credentials(password, keyFile)).let {
            entries(it.content.group, "", it.content.meta.recycleBinUuid)
        }

    private fun decode(bytes: ByteArray, credentials: Credentials): KeePassDatabase {
        require(bytes.size <= MAX_KDBX_BYTES)
        try {
            KeePassDatabase.decode(bytes.inputStream(), credentials, kdfProvider = limits)
        } catch (_: KdfAccepted) {
        }

        return try {
            KeePassDatabase.decode(
                bytes.inputStream(),
                credentials,
                contentParser = LimitedXmlParser,
                cipherProviders = ciphers.map(::InflationLimitedCipher)
            )
        } catch (_: CryptoError) {
            throw WrongPasswordException()
        }
    }

    fun export(
        entries: List<Entry>,
        password: String,
        output: OutputStream,
        cipher: CipherProvider = BaseCiphers.Aes,
        memory: ULong = EXPORT_MEMORY,
        iterations: ULong = EXPORT_ITERATIONS
    ) {
        val credentials = Credentials.from(EncryptedValue.fromString(password))
        val database = KeePassDatabase.Ver4x.create("Authenticator", Meta(), credentials)
        val header = database.header
        val kdf = (header.kdfParameters as KdfParameters.Argon2).copy(
            variant = KdfParameters.Argon2.Variant.Argon2id,
            memory = memory,
            iterations = iterations
        )
        val (grouped, ungrouped) = entries.partition { it.group.isNotBlank() }
        val groups = grouped.groupBy { it.group }.map { (name, members) ->
            KeePassGroup(UUID.randomUUID(), name, entries = members.map(::keePassEntry))
        }
        val root = database.content.group.copy(
            entries = ungrouped.map(::keePassEntry),
            groups = groups
        )
        database.copy(
            header = header.copy(cipherId = cipher.uuid, kdfParameters = kdf),
            content = database.content.copy(group = root)
        ).encode(output, cipherProviders = ciphers)
    }

    private fun credentials(password: String, keyFile: ByteArray?): Credentials {
        val passphrase = EncryptedValue.fromString(password)
        if (keyFile == null) return Credentials.from(passphrase)
        if (password.isEmpty()) return Credentials.from(keyFile)
        return Credentials.from(passphrase, keyFile)
    }

    private fun entries(group: KeePassGroup, name: String, bin: UUID?): List<Entry> {
        val children = group.groups.filter { it.uuid != bin }
        return group.entries.map { entry(it, name) } +
            children.flatMap { entries(it, it.name, bin) }
    }

    private fun entry(entry: KeePassEntry, group: String): Entry {
        val fields = entry.fields.entries.associate { it.key to it.value.content }
        return entryOf(entry.uuid, fields, group)
    }

    private fun keePassEntry(entry: Entry): KeePassEntry {
        val fields = listOf(
            BasicField.Title() to entry.title,
            BasicField.UserName() to entry.username,
            BasicField.Password() to entry.password,
            BasicField.Url() to entry.url,
            BasicField.Notes() to entry.notes
        ) + entry.otp?.let(::otpFields).orEmpty() +
            entry.passkey?.let(::passkeyFields).orEmpty()
        val values = fields.associate { (key, value) ->
            val visible = key in listOf(BasicField.Title(), BasicField.Url())
            key to if (visible) EntryValue.Plain(value) else protected(value)
        }
        return KeePassEntry(UUID.fromString(entry.id), fields = EntryFields(values))
    }

    private fun protected(value: String) =
        EntryValue.Encrypted(EncryptedValue.fromString(value))
}

private fun entryOf(id: UUID, fields: Map<String, String>, group: String): Entry {
    val title = fields[BasicField.Title()].orEmpty()
    val username = fields[BasicField.UserName()].orEmpty()
    return Entry(
        id = id.toString(),
        title = title,
        username = username,
        password = fields[BasicField.Password()].orEmpty(),
        url = fields[BasicField.Url()].orEmpty(),
        notes = fields[BasicField.Notes()].orEmpty(),
        group = group,
        otp = parseOtp(fields, title, username),
        passkey = passkeyOf(fields)
    )
}

object KeePassXml {
    private const val MAX_ENTRIES = 50_000
    private const val MAX_FIELD_CHARS = 1 shl 20
    private const val MAX_DEPTH = 64

    fun isXml(bytes: ByteArray): Boolean {
        val start = bytes.copyOf(minOf(bytes.size, 64)).decodeToString()
            .trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        return start.startsWith("<?xml") || start.startsWith("<KeePassFile")
    }

    fun parse(bytes: ByteArray): List<Entry> {
        if (bytes.size > MAX_XML_BYTES) throw DatabaseTooLargeException()
        val factory = DocumentBuilderFactory.newInstance()
        factory.isExpandEntityReferences = false
        val input = XmlGuardStream(bytes.inputStream())
        val document = factory.newDocumentBuilder().parse(input)
        val file = document.documentElement
        require(file.tagName == "KeePassFile")

        val bin = file.child("Meta")?.child("RecycleBinUUID")?.textContent
        val root = file.child("Root")?.child("Group") ?: return emptyList()
        val entries = entries(root, "", bin, 0)
        if (entries.size > MAX_ENTRIES) throw DatabaseTooLargeException()
        return entries
    }

    private fun entries(
        group: Element,
        name: String,
        bin: String?,
        depth: Int
    ): List<Entry> {
        if (depth > MAX_DEPTH) throw DatabaseTooLargeException()
        val children = group.children("Group").filter {
            bin == null || it.child("UUID")?.textContent != bin
        }
        return group.children("Entry").map { entry(it, name) } + children.flatMap {
            entries(it, it.child("Name")?.textContent.orEmpty(), bin, depth + 1)
        }
    }

    private fun entry(element: Element, group: String): Entry {
        val fields = element.children("String").associate { field ->
            val value = field.child("Value")?.textContent.orEmpty()
            if (value.length > MAX_FIELD_CHARS) throw DatabaseTooLargeException()
            field.child("Key")?.textContent.orEmpty() to value
        }
        return entryOf(uuid(element.child("UUID")?.textContent), fields, group)
    }

    private fun uuid(text: String?): UUID {
        val bytes = runCatching { Base64.getDecoder().decode(text.orEmpty()) }.getOrNull()
        if (bytes?.size != 16) return UUID.randomUUID()
        val buffer = ByteBuffer.wrap(bytes)
        return UUID(buffer.long, buffer.long)
    }

    private fun Element.children(name: String) = List(childNodes.length, childNodes::item)
        .filterIsInstance<Element>()
        .filter { it.tagName == name }

    private fun Element.child(name: String) = children(name).firstOrNull()
}

fun parseOtp(
    fields: Map<String, String>,
    title: String = "",
    username: String = ""
): Token? {
    fields["otp"]?.let { return parseUri(it) }

    val secret = fields["TimeOtp-Secret-Base32"]?.let(::base32Decode)
        ?: fields["TimeOtp-Secret-Hex"]?.let { decodeOrNull(it::hexToByteArray) }
        ?: fields["TimeOtp-Secret-Base64"]?.let { decodeOrNull { decodeBase64(it) } }
        ?: fields["TimeOtp-Secret"]?.toByteArray()
        ?: return null
    return Token(
        issuer = title,
        name = username,
        secret = secret,
        algorithm = fields["TimeOtp-Algorithm"]?.removePrefix("HMAC-")?.replace("-", "")
            ?: "SHA1",
        digits = fields["TimeOtp-Length"]?.toIntOrNull() ?: 6,
        period = fields["TimeOtp-Period"]?.toIntOrNull() ?: 30
    ).takeIf(::isValid)
}

private fun decodeOrNull(decode: () -> ByteArray) = runCatching(decode).getOrNull()

private fun decodeBase64(text: String) = Base64.getMimeDecoder().decode(text)

private fun otpFields(token: Token): List<Pair<String, String>> {
    val uri = listOf("otp" to token.uri())
    if (token.counterBased) return uri
    return uri + listOf(
        "TimeOtp-Secret-Base32" to base32Encode(token.secret),
        "TimeOtp-Algorithm" to "HMAC-" + token.algorithm.replace("SHA", "SHA-"),
        "TimeOtp-Length" to "${token.digits}",
        "TimeOtp-Period" to "${token.period}"
    )
}
