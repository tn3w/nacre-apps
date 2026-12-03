package org.nacre.authenticator

import android.app.Application
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.security.Key
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.MutableStateFlow

class AuthenticatorApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Store.init(this)
    }
}

class MissingVaultKeyException : Exception("The vault key file is missing")

fun readOrNull(read: () -> ByteArray) = try {
    read()
} catch (_: FileNotFoundException) {
    null
}

object Store {
    private const val LEGACY_ALIAS = "vault"
    private const val TIMED_ALIAS = "vault-biometric"
    private const val ALIAS = "vault-per-use"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val NONCE = 12
    private const val KEY_VERSION: Byte = 2
    private const val WRAPPED_SIZE = 1 + NONCE + 32 + 16
    private val vaultData = "entries-v2".toByteArray()
    private val keyData = "entries-key-v2".toByteArray()

    private lateinit var directory: File
    private val keyStore by lazy {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    }
    private val vaultFile by lazy { AtomicFile(File(directory, "entries")) }
    private val keyFile by lazy { AtomicFile(File(directory, "entries.key")) }
    private val legacyFile by lazy { AtomicFile(File(directory, "vault")) }
    private var dataKey: ByteArray? = null

    val vault = MutableStateFlow<Vault?>(null)
    val error = MutableStateFlow<String?>(null)
    val created = MutableStateFlow(false)

    fun init(context: Context) {
        directory = context.filesDir
    }

    fun unlockCipher(): Cipher {
        val wrapped = readOrNull(keyFile::readFully)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        if (wrapped == null || !isPerUse(wrapped)) {
            cipher.init(Cipher.ENCRYPT_MODE, deviceKey())
            return cipher
        }
        val spec = GCMParameterSpec(128, wrapped, 1, NONCE)
        cipher.init(Cipher.DECRYPT_MODE, deviceKey(), spec)
        return cipher
    }

    fun unlock(cipher: Cipher) {
        val wrapped = readOrNull(keyFile::readFully)
        val key = when {
            wrapped == null -> create(cipher)
            isPerUse(wrapped) -> unwrap(cipher, wrapped)
            else -> rewrap(cipher, wrapped)
        }
        dataKey = key
        vault.value = readVault(key, legacy = false)
        deleteLegacy()
    }

    fun lock() {
        dataKey?.fill(0)
        dataKey = null
        vault.value = null
    }

    fun add(added: List<Entry>) = update { it.merge(added) }

    fun put(entry: Entry) = update { vault ->
        val exists = vault.entries.any { it.id == entry.id }
        val entries = vault.entries.map { if (it.id == entry.id) entry else it }
        vault.copy(entries = if (exists) entries else entries + entry)
    }

    fun remove(entry: Entry) = update { vault ->
        vault.copy(entries = vault.entries.filter { it.id != entry.id })
    }

    fun next(entry: Entry) {
        val token = entry.otp ?: return
        put(entry.copy(otp = token.copy(counter = token.counter + 1)))
    }

    fun saveLogin(
        target: Target,
        username: String,
        password: String,
        replace: Boolean = true
    ) = update { it.withLogin(target, username, password, replace) }

    fun setKeePassPassword(password: String?) =
        update { it.copy(keePassPassword = password) }

    private fun update(change: (Vault) -> Vault) {
        val key = dataKey ?: return
        val updated = change(vault.value ?: return)
        runCatching { write(vaultFile, sealVault(key, updated)) }
            .onSuccess { vault.value = updated }
            .onFailure { error.value = "Could not save the vault. Please try again." }
    }

    private fun create(cipher: Cipher): ByteArray {
        val migrating = legacyFile.baseFile.exists()
        if (vaultFile.baseFile.exists() && !migrating) throw MissingVaultKeyException()

        val key = ByteArray(32).also(SecureRandom()::nextBytes)
        val wrapped = wrap(cipher, key)
        write(vaultFile, sealVault(key, migrate()))
        write(keyFile, wrapped)
        created.value = true
        return key
    }

    private fun rewrap(cipher: Cipher, wrapped: ByteArray): ByteArray {
        val timedKey = keyStore.getKey(TIMED_ALIAS, null)
            ?: throw MissingVaultKeyException()
        val key = open(timedKey, wrapped)
        write(vaultFile, sealVault(key, readVault(key, legacy = true)))
        write(keyFile, wrap(cipher, key))
        keyStore.deleteEntry(TIMED_ALIAS)
        return key
    }

    private fun wrap(cipher: Cipher, key: ByteArray): ByteArray {
        cipher.updateAAD(keyData)
        return byteArrayOf(KEY_VERSION) + cipher.iv + cipher.doFinal(key)
    }

    private fun unwrap(cipher: Cipher, wrapped: ByteArray): ByteArray {
        cipher.updateAAD(keyData)
        return cipher.doFinal(wrapped, 1 + NONCE, wrapped.size - 1 - NONCE)
    }

    private fun isPerUse(wrapped: ByteArray) =
        wrapped.size == WRAPPED_SIZE && wrapped[0] == KEY_VERSION

    private fun readVault(key: ByteArray, legacy: Boolean): Vault {
        val sealed = readOrNull(vaultFile::readFully) ?: return Vault()
        val spec = SecretKeySpec(key, "AES")
        val plain = try {
            open(spec, sealed, vaultData)
        } catch (error: AEADBadTagException) {
            if (!legacy) throw error
            open(spec, sealed)
        }
        return Vault.fromJson(plain.decodeToString())
    }

    private fun sealVault(key: ByteArray, vault: Vault) =
        seal(SecretKeySpec(key, "AES"), vault.toJson().toByteArray(), vaultData)

    private fun migrate(): Vault {
        val sealed = readOrNull(legacyFile::readFully) ?: return Vault()
        val key = keyStore.getKey(LEGACY_ALIAS, null) ?: throw MissingVaultKeyException()
        val tokens = open(key, sealed).decodeToString().lines().mapNotNull(::parseUri)
        return Vault(tokens.map(Entry::of))
    }

    private fun deleteLegacy() {
        legacyFile.delete()
        if (keyStore.containsAlias(LEGACY_ALIAS)) keyStore.deleteEntry(LEGACY_ALIAS)
    }

    private fun write(file: AtomicFile, bytes: ByteArray) {
        val stream = file.startWrite()
        runCatching { stream.write(bytes) }
            .onSuccess { file.finishWrite(stream) }
            .onFailure { file.failWrite(stream) }
            .getOrThrow()
    }

    private fun deviceKey() = keyStore.getKey(ALIAS, null) as? SecretKey ?: generateKey()

    private fun generateKey(): SecretKey {
        val purposes = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        val authenticators = KeyProperties.AUTH_BIOMETRIC_STRONG or
            KeyProperties.AUTH_DEVICE_CREDENTIAL
        val spec = KeyGenParameterSpec.Builder(ALIAS, purposes)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setUserAuthenticationParameters(0, authenticators)
            .setInvalidatedByBiometricEnrollment(false)
            .setUnlockedDeviceRequired(true)
            .build()
        val algorithm = KeyProperties.KEY_ALGORITHM_AES
        val generator = KeyGenerator.getInstance(algorithm, "AndroidKeyStore")
        generator.init(spec)
        return generator.generateKey()
    }

    private fun seal(key: Key, plain: ByteArray, associated: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(associated)
        return cipher.iv + cipher.doFinal(plain)
    }

    private fun open(key: Key, sealed: ByteArray, aad: ByteArray? = null): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 0, NONCE))
        aad?.let(cipher::updateAAD)
        return cipher.doFinal(sealed, NONCE, sealed.size - NONCE)
    }
}
