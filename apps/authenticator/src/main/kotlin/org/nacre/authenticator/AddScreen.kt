package org.nacre.authenticator

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executors
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
fun AddScreen(onDone: () -> Unit, onScan: () -> Unit, onNew: () -> Unit) {
    val context = LocalContext.current
    var link by remember { mutableStateOf("") }
    var issuer by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var counterBased by rememberSaveable { mutableStateOf(false) }
    var algorithm by rememberSaveable { mutableStateOf("SHA1") }
    var digits by rememberSaveable { mutableStateOf(6) }
    var period by rememberSaveable { mutableStateOf(30) }

    fun finish(token: Token) {
        Store.add(listOf(Entry.of(token)))
        Toast.makeText(context, "Added", Toast.LENGTH_SHORT).show()
        onDone()
    }

    val manual = base32Decode(secret)?.let {
        Token(issuer.trim(), name.trim(), it, counterBased, algorithm, digits, period)
    }

    Page("Add", onDone) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(24.dp, 8.dp),
            Arrangement.spacedBy(16.dp)
        ) {
            Button(onNew, Modifier.fillMaxWidth()) { Text("New password entry") }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onScan, Modifier.weight(1f)) { Text("Scan QR code") }
                OutlinedButton(
                    { Picker.launch(Pick.Aegis) },
                    Modifier.weight(1f),
                    enabled = !backgroundBusy
                ) { Text("Import Aegis") }
            }
            OutlinedButton(
                { Picker.launch(Pick.KeePass) },
                Modifier.fillMaxWidth(),
                enabled = !backgroundBusy
            ) {
                Text("Import KeePass")
            }

            OutlinedTextField(
                link,
                { link = it },
                Modifier.fillMaxWidth(),
                label = { Text("otpauth:// link") },
                singleLine = true,
                trailingIcon = {
                    IconButton(onClick = { link = clipboardText(context) }) {
                        Icon(painterResource(R.drawable.ic_paste), "Paste")
                    }
                }
            )
            Button(
                { parseUri(link)?.let(::finish) },
                Modifier.fillMaxWidth(),
                enabled = parseUri(link) != null
            ) { Text("Add link") }

            Text("Or enter a key", style = MaterialTheme.typography.titleMedium)
            Field("Issuer", issuer) { issuer = it }
            Field("Account", name) { name = it }
            Field("Secret key", secret, KeyboardType.Password) { secret = it }
            Choice(listOf("Time", "Counter"), if (counterBased) "Counter" else "Time") {
                counterBased = it == "Counter"
            }
            Choice(ALGORITHMS, algorithm) { algorithm = it }
            Choice(listOf(6, 7, 8), digits) { digits = it }
            if (!counterBased) Choice(listOf(30, 60), period) { period = it }
            Button(
                { manual?.let(::finish) },
                Modifier.fillMaxWidth(),
                enabled = manual != null
            ) { Text("Add key") }
        }
    }

}

@Composable
fun Transfers(entries: List<Entry>) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val results = Picker.results
    var aegis by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var rememberPassword by remember { mutableStateOf(true) }
    var pending by remember { mutableStateOf<List<Entry>?>(null) }
    var plaintext by remember { mutableStateOf(false) }
    var warnPlaintext by remember { mutableStateOf(false) }
    var checked by remember { mutableStateOf<Uri?>(null) }
    val savedPassword = Store.vault.collectAsState().value?.keePassPassword.orEmpty()

    fun show(message: String?) =
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()

    fun added(imported: List<Entry>) {
        pending = imported
    }

    fun importAegis(json: String, password: String = "") = scope.launch {
        val result = inBackground { Aegis.parse(json, password) }
        result.onSuccess { added(it.map(Entry::of)) }.onFailure {
            show(if (it is WrongPasswordException) it.message else "Not an Aegis export")
        }
    }

    fun importKeePass(uri: Uri, keyUri: Uri?, password: String) = scope.launch {
        val result = inBackground {
            val bytes = requireNotNull(read(context, uri, MAX_KDBX_BYTES))
            val keyFile = keyUri?.let { read(context, it, MAX_IMPORT_BYTES) }
            require(keyUri == null || keyFile != null)
            KeePass.parse(bytes, password, keyFile)
        }
        job = null
        result.onSuccess {
            val save = rememberPassword && password.isNotEmpty()
            if (save) Store.setKeePassPassword(password)
            added(it)
        }.onFailure { show(importError(it)) }
    }

    fun importXml(uri: Uri) = scope.launch {
        val result = inBackground {
            KeePassXml.parse(requireNotNull(read(context, uri, MAX_XML_BYTES)))
        }
        job = null
        result.onSuccess {
            plaintext = true
            added(it)
        }.onFailure { show(importError(it)) }
    }

    fun closeImport() {
        pending = null
        warnPlaintext = plaintext
        plaintext = false
    }

    LaunchedEffect(results[Pick.KeePass]) {
        val uri = results[Pick.KeePass] ?: return@LaunchedEffect
        val head = runCatching {
            context.contentResolver.openInputStream(uri)?.use { it.readNBytes(64) }
        }.getOrNull() ?: ByteArray(0)
        if (!KeePassXml.isXml(head)) return@LaunchedEffect run { checked = uri }
        results.remove(Pick.KeePass)
        job = importXml(uri)
    }

    LaunchedEffect(results[Pick.Aegis]) {
        val uri = results.remove(Pick.Aegis) ?: return@LaunchedEffect
        val json = read(context, uri, MAX_IMPORT_BYTES)?.decodeToString()
            ?: return@LaunchedEffect show("Not an Aegis export")
        val encrypted = runCatching { Aegis.isEncrypted(json) }.getOrDefault(false)
        if (encrypted) aegis = json else importAegis(json)
    }

    job?.let { running ->
        return BusyDialog("Deriving key…") {
            running.cancel()
            job = null
        }
    }

    pending?.let { imported ->
        val replaced = Store.vault.collectAsState().value?.replacedBy(imported) ?: 0
        AlertDialog(
            onDismissRequest = ::closeImport,
            title = { Text("Import ${imported.size} entries?") },
            text = { Text("$replaced existing entries will be replaced.") },
            confirmButton = {
                TextButton({
                    closeImport()
                    Store.add(imported)
                    show("Imported ${imported.size}")
                }) { Text("Import") }
            },
            dismissButton = { TextButton(::closeImport) { Text("Cancel") } }
        )
    }

    if (warnPlaintext) {
        AlertDialog(
            onDismissRequest = { warnPlaintext = false },
            title = { Text("Delete the XML file") },
            text = {
                Text("The KeePass XML export holds all your passwords unencrypted. " +
                    "Delete it from your device and any cloud storage now.")
            },
            confirmButton = { TextButton({ warnPlaintext = false }) { Text("OK") } }
        )
    }

    aegis?.let { json ->
        PasswordDialog("Encrypted Aegis vault", { aegis = null }) { password ->
            aegis = null
            importAegis(json, password)
        }
    }

    results[Pick.KeePass]?.takeIf { it == checked }?.let { uri ->
        PasswordDialog(
            "KeePass database",
            onDismiss = { results.clear() },
            initial = savedPassword,
            extra = {
                TextButton({ Picker.launch(Pick.KeyFile) }) {
                    val selected = Pick.KeyFile in results
                    Text(if (selected) "Key file selected" else "Add key file")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(rememberPassword, { rememberPassword = it })
                    Text("Remember for export")
                }
            }
        ) { password ->
            results.remove(Pick.KeePass)
            job = importKeePass(uri, results.remove(Pick.KeyFile), password)
        }
    }

    results[Pick.Export]?.let { uri ->
        ExportDialog(uri, entries) { results.remove(Pick.Export) }
    }
}

private fun importError(error: Throwable) = when (error) {
    is WrongPasswordException -> "Wrong password or key file"
    is KdfTooExpensiveException, is DatabaseTooLargeException,
    is UnsafeXmlException -> error.message
    is OutOfMemoryError -> "Not enough memory for this database"
    else -> "Not a KeePass database"
}

@Composable
fun Field(
    label: String,
    value: String,
    type: KeyboardType = KeyboardType.Text,
    onChange: (String) -> Unit
) = OutlinedTextField(
    value,
    onChange,
    Modifier.fillMaxWidth(),
    label = { Text(label) },
    singleLine = true,
    keyboardOptions = KeyboardOptions(keyboardType = type)
)

@Composable
fun <T> Choice(options: List<T>, selected: T, onSelect: (T) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach {
            FilterChip(it == selected, { onSelect(it) }, label = { Text("$it") })
        }
    }
}

@Composable
fun PasswordDialog(
    title: String,
    onDismiss: () -> Unit,
    initial: String = "",
    extra: @Composable () -> Unit = {},
    onUnlock: (String) -> Unit
) {
    val password = remember { TextFieldState(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                OutlinedSecureTextField(password, label = { Text("Password") })
                extra()
            }
        },
        confirmButton = {
            TextButton({ onUnlock(password.text.toString()) }) { Text("Unlock") }
        },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } }
    )
}

@Composable
fun ScanScreen(onBack: () -> Unit, onDone: () -> Unit, onPasskey: (String) -> Unit) {
    val context = LocalContext.current
    val permission = Manifest.permission.CAMERA
    var granted by remember {
        val status = context.checkSelfPermission(permission)
        mutableStateOf(status == PackageManager.PERMISSION_GRANTED)
    }
    val request = rememberLauncherForActivityResult(RequestPermission()) {
        if (it) granted = true else onBack()
    }
    LaunchedEffect(Unit) { if (!granted) request.launch(permission) }

    Page("Scan QR code", onBack) {
        if (!granted) return@Page
        QrScanner { text ->
            if (isHybridLink(text)) return@QrScanner onPasskey(text)
            Store.add(listOfNotNull(parseUri(text)).map(Entry::of))
            onDone()
        }
    }
}

@Composable
fun QrScanner(found: (String) -> Unit) {
    val owner = LocalLifecycleOwner.current
    AndroidView(
        factory = { PreviewView(it).apply { bindCamera(this, owner, found) } },
        modifier = Modifier.fillMaxSize()
    )
}

private fun bindCamera(
    view: PreviewView,
    owner: LifecycleOwner,
    found: (String) -> Unit
) {
    val future = ProcessCameraProvider.getInstance(view.context)
    future.addListener({
        val provider = future.get()
        val preview = Preview.Builder().build()
        preview.surfaceProvider = view.surfaceProvider
        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()

        var done = false
        analysis.setAnalyzer(Executors.newSingleThreadExecutor()) { image ->
            val text = decode(image) ?: return@setAnalyzer
            view.post {
                if (done) return@post
                done = true
                provider.unbindAll()
                found(text)
            }
        }

        provider.unbindAll()
        val camera = CameraSelector.DEFAULT_BACK_CAMERA
        provider.bindToLifecycle(owner, camera, preview, analysis)
    }, view.context.mainExecutor)
}

private val reader = MultiFormatReader().apply {
    setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
}

private fun decode(image: ImageProxy): String? = image.use {
    val plane = it.planes[0]
    val bytes = ByteArray(plane.buffer.remaining()).also(plane.buffer::get)
    val source = PlanarYUVLuminanceSource(
        bytes, plane.rowStride, it.height, 0, 0, it.width, it.height, false
    )
    runCatching { reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text }
        .also { reader.reset() }
        .getOrNull()
        ?.takeIf { text -> parseUri(text) != null || parseHybridQr(text) != null }
}

private const val MAX_IMPORT_BYTES = 4 shl 20

private fun read(context: Context, uri: Uri, limit: Int) = runCatching {
    val stream = context.contentResolver.openInputStream(uri)
    val bytes = stream?.use { it.readNBytes(limit + 1) }
    bytes?.takeIf { it.size <= limit }
}.getOrNull()

private fun clipboardText(context: Context) = context
    .getSystemService(ClipboardManager::class.java)
    .primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
