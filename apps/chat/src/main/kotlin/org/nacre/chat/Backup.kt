package org.nacre.chat

import android.app.Activity
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.time.LocalDate
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.first

class WrongSecretException : Exception("Wrong passphrase or recovery code")

object Backup {
    private val MAGIC = "NACRE-CHAT-BACKUP-1".toByteArray()
    private const val ITERATIONS = 600_000
    private const val SALT = 16
    private const val NONCE = 12
    private const val CODE_LENGTH = 30
    private const val MIN_PASSPHRASE = 12
    private val INCLUDED = listOf("store", "signal", "attachments", "outbox")
    private val RATCHET = listOf(
        "sessions",
        "senderkeys",
        "prekeys",
        "signed",
        "kyber",
        "kyber-last",
        "kyber-used",
        "certificate"
    )

    fun recoveryCode(): String {
        val random = SecureRandom()
        return (1..CODE_LENGTH).joinToString("") { "${random.nextInt(10)}" }
    }

    fun grouped(code: String) = code.chunked(5).joinToString(" ")

    private fun normalize(secret: String): String {
        val compact = secret.filterNot(Char::isWhitespace)
        return if (compact.all(Char::isDigit)) compact else secret.trim()
    }

    fun acceptable(secret: String): Boolean {
        val normalized = normalize(secret)
        if (normalized.all(Char::isDigit)) return normalized.length == CODE_LENGTH
        return normalized.length >= MIN_PASSPHRASE
    }

    private fun key(secret: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(normalize(secret).toCharArray(), salt, iterations, 256)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return SecretKeySpec(factory.generateSecret(spec).encoded, "AES").also {
            spec.clearPassword()
        }
    }

    private fun archive(root: File): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            INCLUDED
                .asSequence()
                .flatMap { File(root, it).walk() }
                .filter {
                    it.isFile && !it.name.endsWith(".bak") &&
                        !it.name.endsWith(".new")
                }.map { it.relativeTo(root).path to it }
                .forEach { (name, file) ->
                    zip.putNextEntry(ZipEntry(name))
                    if (file.length() > 0) zip.write(Vault.read(file))
                    zip.closeEntry()
                }
        }
        return bytes.toByteArray()
    }

    fun export(context: Context, output: OutputStream, secret: String) {
        require(acceptable(secret))
        val salt = randomBytes(SALT)
        val header = MAGIC + salt + ByteBuffer.allocate(4).putInt(ITERATIONS).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(secret, salt, ITERATIONS))
        cipher.updateAAD(header)
        val sealed = cipher.doFinal(archive(context.filesDir))
        output.use { it.write(header + cipher.iv + sealed) }
    }

    private fun decrypt(bytes: ByteArray, secret: String): ByteArray {
        val headerSize = MAGIC.size + SALT + 4
        require(bytes.size > headerSize + NONCE) { "Not a Chat backup" }
        require(bytes.copyOf(MAGIC.size).contentEquals(MAGIC)) { "Not a Chat backup" }
        val salt = bytes.copyOfRange(MAGIC.size, MAGIC.size + SALT)
        val iterations = ByteBuffer.wrap(bytes, MAGIC.size + SALT, 4).int
        require(iterations in ITERATIONS..10 * ITERATIONS) { "Unsupported backup" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val nonce = GCMParameterSpec(128, bytes, headerSize, NONCE)
        cipher.init(Cipher.DECRYPT_MODE, key(secret, salt, iterations), nonce)
        cipher.updateAAD(bytes, 0, headerSize)
        val start = headerSize + NONCE
        return try {
            cipher.doFinal(bytes, start, bytes.size - start)
        } catch (_: AEADBadTagException) {
            throw WrongSecretException()
        }
    }

    private fun entries(archive: ByteArray): Map<String, ByteArray> {
        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(archive.inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.forEach { entry ->
                val parts = entry.name.split("/")
                val unsafe = parts.any { it == ".." || it.isEmpty() }
                require(parts.first() in INCLUDED && !unsafe)
                entries[entry.name] = zip.readBytes()
            }
        }
        require("signal/account" in entries) { "Incomplete backup" }
        return entries
    }

    fun restore(context: Context, input: InputStream, secret: String) {
        check(!Store.settings.value.lockdown) { "Blocked by Lockdown Mode" }
        val entries = entries(decrypt(input.use { it.readBytes() }, secret))
        Sync.stop()
        val root = context.filesDir
        INCLUDED.forEach { File(root, it).deleteRecursively() }
        File(root, "published").delete()
        entries.forEach { (name, bytes) ->
            val file = File(root, name)
            if (bytes.isNotEmpty()) return@forEach Vault.write(file, bytes)
            file.parentFile?.mkdirs()
            file.writeText("")
        }
        RATCHET.forEach { File(root, "signal/$it").deleteRecursively() }
        File(root, "restored").writeText("")
    }
}

@Composable
fun BackupSettings(activity: Activity) {
    var secret by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    val saver =
        rememberLauncherForActivityResult(CreateDocument("application/octet-stream")) {
            val uri = it ?: return@rememberLauncherForActivityResult
            val chosen = secret ?: return@rememberLauncherForActivityResult
            secret = null
            status = "Encrypting backup…"
            Sync.launch {
                status =
                    runCatching {
                        val output = activity.contentResolver.openOutputStream(uri, "wt")
                        Backup.export(activity, requireNotNull(output), chosen)
                    }.fold(
                        { "Backup saved" },
                        { "Couldn't save the backup. Try another location." }
                    )
            }
        }
    var creating by remember { mutableStateOf(false) }

    Note(
        "A backup is one file with your identity, keys, contacts, groups, messages " +
            "and files, encrypted with AES-256-GCM under a 30-digit recovery code or a " +
            "passphrase. It never touches the server. Without the code nobody can " +
            "open it, and it can't be recovered if you lose the code."
    )
    Button(
        { authenticate(activity, "Create backup") { creating = true } },
        Modifier.padding(horizontal = 16.dp)
    ) {
        Text("Create backup")
    }
    status?.let { Note(it) }
    RestoreButton()

    if (!creating) return
    CreateBackupDialog({ creating = false }) { chosen ->
        creating = false
        secret = chosen
        saver.launch("chat-${LocalDate.now()}.backup")
    }
}

@Composable
private fun CreateBackupDialog(dismiss: () -> Unit, confirm: (String) -> Unit) {
    val code = remember { Backup.recoveryCode() }
    var own by remember { mutableStateOf(false) }
    var passphrase by remember { mutableStateOf("") }
    val secret = if (own) passphrase else code

    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Create backup") },
        text = {
            Column {
                if (own) {
                    OutlinedTextField(
                        passphrase,
                        { passphrase = it },
                        label = { Text("Passphrase, at least 12 characters") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true
                    )
                } else {
                    Text("Write down this recovery code. You need it to restore.")
                    Text(
                        Backup.grouped(code),
                        Modifier.padding(vertical = 12.dp),
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.titleMedium
                    )
                }
                TextButton({ own = !own }) {
                    Text(if (own) "Use a recovery code" else "Use a passphrase instead")
                }
            }
        },
        confirmButton = {
            TextButton({ confirm(secret) }, enabled = Backup.acceptable(secret)) {
                Text("Choose file")
            }
        },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } }
    )
}

@Composable
fun RestoreButton() {
    if (Store.settings.collectAsState().value.lockdown) {
        return Note("Lockdown Mode blocks restoring backups.")
    }
    var file by remember { mutableStateOf<Uri?>(null) }
    val picker = rememberLauncherForActivityResult(OpenDocument()) { file = it }

    TextButton({ picker.launch(arrayOf("*/*")) }, Modifier.padding(8.dp)) {
        Text("Restore from backup")
    }
    file?.let { RestoreDialog(it) { file = null } }
}

@Composable
private fun RestoreDialog(file: Uri, dismiss: () -> Unit) {
    val activity = LocalContext.current as Activity
    var secret by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun restore() {
        busy = true
        error = null
        Sync.launch {
            runCatching {
                val input = activity.contentResolver.openInputStream(file)
                Backup.restore(activity, requireNotNull(input), secret)
            }.onSuccess {
                activity.runOnUiThread { restart(activity) }
            }.onFailure {
                busy = false
                error =
                    if (it is WrongSecretException || it is IllegalArgumentException) {
                        it.message
                    } else {
                        "Couldn't read this backup file"
                    }
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        title = { Text("Restore backup?") },
        text = {
            Column {
                Text(
                    "This replaces every chat, key and file on this device. Only " +
                        "one device can use a restored identity: stop using the old " +
                        "one now, or its sessions and this device's sessions break."
                )
                OutlinedTextField(
                    secret,
                    { secret = it },
                    Modifier.padding(top = 12.dp),
                    label = { Text("Recovery code or passphrase") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    isError = error != null,
                    supportingText = { Text(error ?: if (busy) "Restoring…" else "") }
                )
            }
        },
        confirmButton = {
            TextButton(
                { authenticate(activity, "Restore backup", ::restore) },
                enabled =
                    !busy && Backup.acceptable(secret)
            ) {
                Text("Restore", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(dismiss, enabled = !busy) { Text("Cancel") } }
    )
}
