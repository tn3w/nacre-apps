package org.nacre.chat

import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Optional
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.signal.libsignal.metadata.SealedSessionCipher
import org.signal.libsignal.metadata.SealedSessionCipher.DecryptionResult
import org.signal.libsignal.metadata.certificate.CertificateValidator
import org.signal.libsignal.metadata.certificate.InvalidCertificateException
import org.signal.libsignal.metadata.certificate.SenderCertificate
import org.signal.libsignal.metadata.protocol.UnidentifiedSenderMessageContent
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.InvalidKeyIdException
import org.signal.libsignal.protocol.NoSessionException
import org.signal.libsignal.protocol.ReusedBaseKeyException
import org.signal.libsignal.protocol.SessionBuilder
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.UntrustedIdentityException
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.fingerprint.NumericFingerprintGenerator
import org.signal.libsignal.protocol.groups.GroupCipher
import org.signal.libsignal.protocol.groups.GroupSessionBuilder
import org.signal.libsignal.protocol.groups.state.SenderKeyRecord
import org.signal.libsignal.protocol.kem.KEMKeyPair
import org.signal.libsignal.protocol.kem.KEMKeyType
import org.signal.libsignal.protocol.kem.KEMPublicKey
import org.signal.libsignal.protocol.message.SenderKeyDistributionMessage
import org.signal.libsignal.protocol.state.IdentityKeyStore.Direction
import org.signal.libsignal.protocol.state.IdentityKeyStore.IdentityChange
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyBundle
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SessionRecord
import org.signal.libsignal.protocol.state.SignalProtocolStore
import org.signal.libsignal.protocol.state.SignedPreKeyRecord

private const val ONE_TIME_KEYS = 50
private const val ROTATION = 2 * 86_400_000L
private const val RETENTION = 30 * 86_400_000L

fun ByteArray.base64(): String = Base64.getEncoder().encodeToString(this)

fun String.unbase64(): ByteArray = Base64.getDecoder().decode(this)

fun ByteArray.urlBase64(): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(this)

fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

fun String.unhex() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

fun sha256(bytes: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(bytes)

fun randomBytes(size: Int) = ByteArray(size).also(SecureRandom()::nextBytes)

fun isMailbox(text: String) =
    text.length == 32 && text.all { it in '0'..'9' || it in 'a'..'f' }

fun uuidOf(mailbox: String): UUID {
    val bytes = ByteBuffer.wrap(mailbox.unhex())
    return UUID(bytes.long, bytes.long)
}

fun mailboxOf(uuid: String) = uuid.replace("-", "").lowercase()

fun address(mailbox: String, device: Int = 1) =
    SignalProtocolAddress(uuidOf(mailbox).toString(), device)

class Account private constructor(
    private val directory: File,
    private val pair: IdentityKeyPair,
    private val registration: Int,
    private val state: JSONObject
) : SignalProtocolStore {
    private val secret = state.optString("secret").ifEmpty { null }?.unbase64()
    private val password = state.optString("password").ifEmpty { null }?.unbase64()
    val mailbox: String =
        secret?.let { sha256(it).copyOf(16).hex() } ?: state.getString("mailbox")
    val device = state.optInt("device", 1)
    val primary = password == null
    val identityKey: IdentityKey = pair.publicKey
    private val local = address(mailbox, device)
    val authorization get() = password?.let { "$mailbox:$device:${it.hex()}" }
        ?: secret?.hex().orEmpty()
    var linked: Boolean
        get() = state.optBoolean("linked")
        set(value) {
            state.put("linked", value)
            saveState()
        }
    private var certificate: SenderCertificate? = null

    private fun file(kind: String, name: String) = File(directory, "$kind/$name")

    private fun read(kind: String, name: String) = Vault.read(file(kind, name))

    private fun write(kind: String, name: String, bytes: ByteArray) =
        Vault.write(file(kind, name), bytes)

    private fun names(kind: String) = File(directory, kind).list().orEmpty().toList()

    private fun ids(kind: String) = names(kind).mapNotNull { it.toIntOrNull() }

    private fun SignalProtocolAddress.key() = "$name.$deviceId"

    private fun SignalProtocolAddress.account() = "$name.1"

    @Synchronized
    private fun saveState() =
        Vault.write(File(directory, "account"), state.toString().toByteArray())

    private fun nextId() = state.getInt("nextId").also { state.put("nextId", it + 1) }

    override fun getIdentityKeyPair() = pair

    override fun getLocalRegistrationId() = registration

    override fun saveIdentity(
        address: SignalProtocolAddress,
        key: IdentityKey
    ): IdentityChange {
        if (address.name == local.name && key != identityKey) {
            throw UntrustedIdentityException(address.name, key)
        }
        val previous = getIdentity(address)
        write("identities", address.account(), key.serialize())
        val replaced = previous != null && previous != key
        if (replaced) return IdentityChange.REPLACED_EXISTING
        return IdentityChange.NEW_OR_UNCHANGED
    }

    override fun isTrustedIdentity(
        address: SignalProtocolAddress,
        key: IdentityKey,
        direction: Direction
    ): Boolean {
        if (address.name == local.name) return key == identityKey
        return direction == Direction.RECEIVING || approved(address) == key
    }

    private fun approved(address: SignalProtocolAddress) =
        read("approved", address.account())?.let(::IdentityKey)

    override fun getIdentity(address: SignalProtocolAddress) =
        read("identities", address.account())?.let(::IdentityKey)

    override fun loadPreKey(id: Int) = read("prekeys", "$id")?.let(::PreKeyRecord)
        ?: throw InvalidKeyIdException("prekey $id")

    override fun storePreKey(id: Int, record: PreKeyRecord) =
        write("prekeys", "$id", record.serialize())

    override fun containsPreKey(id: Int) = file("prekeys", "$id").exists()

    override fun removePreKey(id: Int) {
        file("prekeys", "$id").delete()
    }

    override fun loadSignedPreKey(id: Int) =
        read("signed", "$id")?.let(::SignedPreKeyRecord)
            ?: throw InvalidKeyIdException("signed prekey $id")

    override fun loadSignedPreKeys() = ids("signed").map(::loadSignedPreKey)

    override fun storeSignedPreKey(id: Int, record: SignedPreKeyRecord) =
        write("signed", "$id", record.serialize())

    override fun containsSignedPreKey(id: Int) = file("signed", "$id").exists()

    override fun removeSignedPreKey(id: Int) {
        file("signed", "$id").delete()
    }

    override fun loadKyberPreKey(id: Int) =
        (read("kyber", "$id") ?: read("kyber-last", "$id"))?.let(::KyberPreKeyRecord)
            ?: throw InvalidKeyIdException("kyber prekey $id")

    override fun loadKyberPreKeys() =
        (ids("kyber") + ids("kyber-last")).map(::loadKyberPreKey)

    override fun storeKyberPreKey(id: Int, record: KyberPreKeyRecord) =
        write("kyber", "$id", record.serialize())

    override fun containsKyberPreKey(id: Int) =
        file("kyber", "$id").exists() || file("kyber-last", "$id").exists()

    @Synchronized
    override fun markKyberPreKeyUsed(id: Int, signedId: Int, baseKey: ECPublicKey) {
        if (file("kyber", "$id").delete()) return
        val digest = sha256(baseKey.serialize()).hex()
        val used = file("kyber-used", "$id.$signedId.$digest")
        if (used.exists()) throw ReusedBaseKeyException("Kyber prekey $id reused")
        used.parentFile?.mkdirs()
        used.writeText("")
    }

    override fun loadSession(address: SignalProtocolAddress) =
        read("sessions", address.key())?.let(::SessionRecord)

    override fun loadExistingSessions(addresses: List<SignalProtocolAddress>) =
        addresses.map {
            loadSession(it) ?: throw NoSessionException("no session for $it")
        }

    override fun getSubDeviceSessions(name: String) = names("sessions")
        .filter { it.startsWith("$name.") }
        .mapNotNull { it.substringAfterLast(".").toIntOrNull() }
        .filter { it != 1 }

    override fun storeSession(address: SignalProtocolAddress, record: SessionRecord) =
        write("sessions", address.key(), record.serialize())

    override fun containsSession(address: SignalProtocolAddress) =
        loadSession(address)?.hasSenderChain() == true

    override fun deleteSession(address: SignalProtocolAddress) {
        file("sessions", address.key()).delete()
    }

    override fun deleteAllSessions(name: String) {
        names("sessions")
            .filter { it.startsWith("$name.") }
            .forEach { file("sessions", it).delete() }
    }

    override fun storeSenderKey(
        sender: SignalProtocolAddress,
        distributionId: UUID,
        record: SenderKeyRecord
    ) = write("senderkeys", "${sender.key()}.$distributionId", record.serialize())

    override fun loadSenderKey(sender: SignalProtocolAddress, distributionId: UUID) =
        read("senderkeys", "${sender.key()}.$distributionId")?.let(::SenderKeyRecord)

    fun identity(mailbox: String) = approved(address(mailbox))

    fun seenIdentity(mailbox: String) = getIdentity(address(mailbox))

    fun introduced(mailbox: String) = file("introduced", address(mailbox).key()).exists()

    @Synchronized
    fun pin(mailbox: String, identity: IdentityKey, introduced: Boolean = false) {
        val current = identity(mailbox)
        if (current != null && !(introduced(mailbox) && !introduced)) return
        if (current != null && current != identity) {
            return replaceIdentity(mailbox, identity)
        }
        approve(mailbox, identity, introduced)
    }

    private fun approve(mailbox: String, identity: IdentityKey, introduced: Boolean) {
        val target = address(mailbox)
        saveIdentity(target, identity)
        write("approved", target.key(), identity.serialize())
        val marker = file("introduced", target.key())
        if (!introduced) return run { marker.delete() }
        marker.parentFile?.mkdirs()
        marker.writeText("")
    }

    @Synchronized
    fun replaceIdentity(mailbox: String, identity: IdentityKey) {
        deleteAllSessions(address(mailbox).name)
        approve(mailbox, identity, false)
    }

    @Synchronized
    fun forget(mailbox: String) {
        val target = address(mailbox)
        deleteAllSessions(target.name)
        listOf("identities", "approved", "introduced").forEach {
            file(it, target.key()).delete()
        }
    }

    @Synchronized
    fun resetSession(mailbox: String) = deleteAllSessions(address(mailbox).name)

    fun devices(mailbox: String): List<Int> {
        val name = uuidOf(mailbox).toString()
        return names("sessions")
            .filter { it.substringBeforeLast(".") == name }
            .mapNotNull { it.substringAfterLast(".").toIntOrNull() }
            .filter { containsSession(address(mailbox, it)) }
            .filter { mailbox != this.mailbox || it != device }
            .sorted()
    }

    fun registration(mailbox: String, device: Int) =
        loadSession(address(mailbox, device))?.remoteRegistrationId ?: 0

    @Synchronized
    fun dropDevice(mailbox: String, device: Int) = deleteSession(address(mailbox, device))

    fun deviceName(device: Int): String? =
        state.optJSONObject("names")?.optString("$device")?.ifEmpty { null }

    @Synchronized
    fun nameDevice(device: Int, name: String) {
        state.put(
            "names",
            (state.optJSONObject("names") ?: JSONObject()).put("$device", name)
        )
        saveState()
    }

    fun linkPayload(device: Int, password: ByteArray): JSONObject = JSONObject()
        .put("identity", pair.serialize().base64())
        .put("mailbox", mailbox)
        .put("device", device)
        .put("password", password.base64())

    fun needsKeys(remaining: Int?): Boolean {
        val age = System.currentTimeMillis() - state.optLong("rotated")
        return age > ROTATION || (remaining != null && remaining < 10)
    }

    @Synchronized
    fun freshKeys(): JSONObject {
        val now = System.currentTimeMillis()
        val signer = pair.privateKey
        val signed = ECKeyPair.generate()
        val signedId = nextId()
        val signedSignature = signer.calculateSignature(signed.publicKey.serialize())
        storeSignedPreKey(
            signedId,
            SignedPreKeyRecord(signedId, now, signed, signedSignature)
        )
        val lastResort = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
        val lastResortId = nextId()
        val lastResortSignature = signer.calculateSignature(
            lastResort.publicKey.serialize()
        )
        val lastResortRecord =
            KyberPreKeyRecord(lastResortId, now, lastResort, lastResortSignature)
        write("kyber-last", "$lastResortId", lastResortRecord.serialize())

        val preKeys = JSONArray()
        val kyberPreKeys = JSONArray()
        repeat(ONE_TIME_KEYS) {
            val id = nextId()
            val key = ECKeyPair.generate()
            storePreKey(id, PreKeyRecord(id, key))
            preKeys.put(
                JSONObject().put("id", id).put("key", key.publicKey.serialize().base64())
            )

            val kyberId = nextId()
            val kyber = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
            val signature = signer.calculateSignature(kyber.publicKey.serialize())
            storeKyberPreKey(kyberId, KyberPreKeyRecord(kyberId, now, kyber, signature))
            kyberPreKeys.put(
                JSONObject()
                    .put("id", kyberId)
                    .put("key", kyber.publicKey.serialize().base64())
                    .put("signature", signature.base64())
            )
        }
        state.put("rotated", now)
        saveState()
        removeExpiredKeys(signedId, lastResortId)

        val bundle = JSONObject()
            .put("registrationId", registration)
            .put("identityKey", identityKey.serialize().base64())
            .put("signedPreKeyId", signedId)
            .put("signedPreKey", signed.publicKey.serialize().base64())
            .put("signedPreKeySignature", signedSignature.base64())
            .put("kyberPreKeyId", lastResortId)
            .put("kyberPreKey", lastResort.publicKey.serialize().base64())
            .put("kyberPreKeySignature", lastResortSignature.base64())
        return JSONObject()
            .put("bundle", bundle)
            .put("preKeys", preKeys)
            .put("kyberPreKeys", kyberPreKeys)
    }

    private fun removeExpiredKeys(signedId: Int, lastResortId: Int) {
        val cutoff = System.currentTimeMillis() - RETENTION
        val rotations = ids("signed").sorted().map {
            file("signed", "$it").lastModified()
        }
        fun replacedLongAgo(created: Long) =
            rotations.firstOrNull { it > created }?.let { it < cutoff } == true
        listOf("prekeys", "kyber", "signed", "kyber-last").forEach { kind ->
            names(kind)
                .filter { it != "$signedId" && it != "$lastResortId" }
                .map { file(kind, it) }
                .filter { replacedLongAgo(it.lastModified()) }
                .forEach(File::delete)
        }
        val lastResorts = names("kyber-last").toSet()
        names("kyber-used")
            .filter { it.substringBefore(".") !in lastResorts }
            .forEach { file("kyber-used", it).delete() }
    }

    @Synchronized
    fun startSession(mailbox: String, fetched: JSONObject) {
        val bundle = fetched.getJSONObject("bundle")
        val preKey = fetched.optJSONObject("preKey")
        val kyber = fetched.optJSONObject("kyberPreKey")
        val kyberId = kyber?.getInt("id") ?: bundle.getInt("kyberPreKeyId")
        val kyberKey = kyber?.getString("key") ?: bundle.getString("kyberPreKey")
        val kyberSignature =
            kyber?.getString("signature") ?: bundle.getString("kyberPreKeySignature")
        val device = fetched.optInt("deviceId", 1)
        val preKeyBundle = PreKeyBundle(
            bundle.getInt("registrationId"),
            device,
            preKey?.getInt("id") ?: PreKeyBundle.NULL_PRE_KEY_ID,
            preKey?.let { ECPublicKey(it.getString("key").unbase64()) },
            bundle.getInt("signedPreKeyId"),
            ECPublicKey(bundle.getString("signedPreKey").unbase64()),
            bundle.getString("signedPreKeySignature").unbase64(),
            IdentityKey(bundle.getString("identityKey").unbase64()),
            kyberId,
            KEMPublicKey(kyberKey.unbase64()),
            kyberSignature.unbase64()
        )
        SessionBuilder(this, address(mailbox, device), local).process(preKeyBundle)
    }

    fun certificateExpiring(): Boolean {
        val expiration = runCatching { sender().expiration }.getOrDefault(0)
        return expiration < System.currentTimeMillis() + 86_400_000
    }

    private fun validator(root: String) =
        CertificateValidator(ECPublicKey(root.unbase64()))

    fun clearCertificate() {
        file("certificate", "sender").delete()
        certificate = null
    }

    fun setCertificate(bytes: ByteArray, root: String) {
        val candidate = SenderCertificate(bytes)
        validator(root).validate(candidate, System.currentTimeMillis())
        require(
            candidate.key == identityKey.publicKey &&
                candidate.senderUuid == local.name &&
                candidate.senderDeviceId == device
        )
        write("certificate", "sender", bytes)
        certificate = candidate
    }

    private fun sender(): SenderCertificate {
        certificate?.let { return it }
        val stored = read("certificate", "sender") ?: error("No sender certificate yet")
        return SenderCertificate(stored).also { certificate = it }
    }

    private fun cipher(store: SignalProtocolStore = this) =
        SealedSessionCipher(store, uuidOf(mailbox), null, device)

    @Synchronized
    fun seal(mailbox: String, device: Int, plain: ByteArray): ByteArray =
        cipher().encrypt(address(mailbox, device), sender(), plain)

    @Synchronized
    fun senderKeyFor(distributionId: UUID): ByteArray =
        GroupSessionBuilder(this).create(local, distributionId).serialize()

    @Synchronized
    fun acceptSenderKey(mailbox: String, device: Int, distribution: ByteArray) {
        val message = SenderKeyDistributionMessage(distribution)
        GroupSessionBuilder(this).process(address(mailbox, device), message)
    }

    @Synchronized
    fun sealGroup(
        distributionId: UUID,
        groupId: ByteArray,
        recipients: List<SignalProtocolAddress>,
        plain: ByteArray
    ): ByteArray {
        val message = GroupCipher(this, local).encrypt(distributionId, plain)
        val content =
            UnidentifiedSenderMessageContent(message, sender(), 0, Optional.of(groupId))
        return cipher().multiRecipientEncrypt(recipients, content)
    }

    @Synchronized
    fun open(sealed: ByteArray, roots: (String) -> List<String>): Opened {
        val checker = RootChecker(roots)
        val result = cipher().decrypt(checker, sealed, System.currentTimeMillis())
        return Opened(result, checker.accepted ?: error("No root"))
    }

    private fun migrate() {
        if (!File(directory, "approved").exists()) {
            names("identities").forEach { name ->
                read("identities", name)?.let { write("approved", name, it) }
            }
            File(directory, "approved").mkdirs()
        }
        if (identity(mailbox) == null) approve(mailbox, identityKey, false)
    }

    fun safetyNumber(mailbox: String, identity: IdentityKey): String =
        NumericFingerprintGenerator(5200)
            .createFor(2, this.mailbox.unhex(), identityKey, mailbox.unhex(), identity)
            .displayableFingerprint.displayText
            .chunked(5)
            .joinToString(" ")

    companion object {
        fun load(directory: File): Account {
            val saved = Vault.read(File(directory, "account"))?.let {
                JSONObject(String(it))
            }
            val state = saved ?: JSONObject()
                .put("identity", IdentityKeyPair.generate().serialize().base64())
                .put("registration", SecureRandom().nextInt(16_380) + 1)
                .put("secret", randomBytes(32).base64())
                .put("nextId", 1)
            return Account(
                directory,
                IdentityKeyPair(state.getString("identity").unbase64()),
                state.getInt("registration"),
                state
            ).also { if (saved == null) it.saveState() }.also(Account::migrate)
        }

        fun link(directory: File, payload: JSONObject): Account {
            directory.deleteRecursively()
            val state = JSONObject()
                .put("identity", payload.getString("identity"))
                .put("registration", SecureRandom().nextInt(16_380) + 1)
                .put(
                    "mailbox",
                    payload.getString("mailbox").also {
                        require(isMailbox(it))
                    }
                )
                .put("device", payload.getInt("device").also { require(it in 2..127) })
                .put("password", payload.getString("password"))
                .put("nextId", 1)
                .put("linked", true)
            Vault.write(File(directory, "account"), state.toString().toByteArray())
            return load(directory)
        }
    }
}

class Opened(val result: DecryptionResult, val root: String)

private class RootChecker(private val roots: (String) -> List<String>) :
    CertificateValidator(emptyList()) {
    var accepted: String? = null

    override fun validate(certificate: SenderCertificate, validationTime: Long) {
        roots(certificate.senderUuid).forEach { root ->
            val valid = runCatching {
                CertificateValidator(ECPublicKey(root.unbase64()))
                    .validate(certificate, validationTime)
            }.isSuccess
            if (valid) return run { accepted = root }
        }
        throw InvalidCertificateException("Untrusted server for this sender")
    }
}
