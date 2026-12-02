package org.nacre.authenticator

import android.app.Application
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow

class AuthenticatorApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Store.init(this)
    }
}

object Store {
    private const val ALIAS = "vault"
    private const val NONCE = 12

    private lateinit var file: AtomicFile

    val tokens = MutableStateFlow(emptyList<Token>())

    fun init(context: Context) {
        file = AtomicFile(File(context.filesDir, "vault"))
        val sealed = runCatching { file.readFully() }.getOrNull() ?: return
        tokens.value = open(sealed).decodeToString().lines().mapNotNull(::parseUri)
    }

    fun add(added: List<Token>) = save((tokens.value + added).distinct())

    fun remove(token: Token) = save(tokens.value - token)

    fun next(token: Token) = save(
        tokens.value.map { if (it == token) it.copy(counter = it.counter + 1) else it }
    )

    private fun save(updated: List<Token>) {
        tokens.value = updated
        val stream = file.startWrite()
        val plain = updated.joinToString("\n") { it.uri() }.toByteArray()
        runCatching { stream.write(seal(plain)) }
            .onSuccess { file.finishWrite(stream) }
            .onFailure { file.failWrite(stream) }
            .getOrThrow()
    }

    private val key: SecretKey by lazy {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        keyStore.getKey(ALIAS, null) as? SecretKey ?: generateKey()
    }

    private fun generateKey(): SecretKey {
        val purposes = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        val spec = KeyGenParameterSpec.Builder(ALIAS, purposes)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        val algorithm = KeyProperties.KEY_ALGORITHM_AES
        val generator = KeyGenerator.getInstance(algorithm, "AndroidKeyStore")
        generator.init(spec)
        return generator.generateKey()
    }

    private fun seal(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return cipher.iv + cipher.doFinal(plain)
    }

    private fun open(sealed: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 0, NONCE))
        return cipher.doFinal(sealed, NONCE, sealed.size - NONCE)
    }
}
