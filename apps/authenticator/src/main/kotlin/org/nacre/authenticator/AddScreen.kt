package org.nacre.authenticator

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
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
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun AddScreen(onDone: () -> Unit, onScan: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var link by rememberSaveable { mutableStateOf("") }
    var issuer by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf("") }
    var secret by rememberSaveable { mutableStateOf("") }
    var counterBased by rememberSaveable { mutableStateOf(false) }
    var algorithm by rememberSaveable { mutableStateOf("SHA1") }
    var digits by rememberSaveable { mutableStateOf(6) }
    var period by rememberSaveable { mutableStateOf(30) }
    var vault by remember { mutableStateOf<String?>(null) }

    fun finish(tokens: List<Token>) {
        Store.add(tokens)
        Toast.makeText(context, "Added ${tokens.size}", Toast.LENGTH_SHORT).show()
        onDone()
    }

    fun import(json: String, password: String = "") = scope.launch {
        val result = withContext(Dispatchers.Default) {
            runCatching { Aegis.parse(json, password) }
        }
        result.onSuccess(::finish).onFailure {
            val wrongPassword = it is WrongPasswordException
            val message = if (wrongPassword) it.message else "Not an Aegis export"
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }

    val picker = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        val json = uri?.let { read(context, it) }
        val encrypted = runCatching { Aegis.isEncrypted(json!!) }.getOrDefault(false)
        if (encrypted) vault = json else json?.let(::import)
    }

    val manual = base32Decode(secret)?.let {
        Token(issuer.trim(), name.trim(), it, counterBased, algorithm, digits, period)
    }

    Page("Add", onDone) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(24.dp, 8.dp),
            Arrangement.spacedBy(16.dp)
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onScan, Modifier.weight(1f)) { Text("Scan QR code") }
                OutlinedButton(
                    { picker.launch(arrayOf("*/*")) },
                    Modifier.weight(1f)
                ) { Text("Import Aegis") }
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
                { parseUri(link)?.let { finish(listOf(it)) } },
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
                { manual?.let { finish(listOf(it)) } },
                Modifier.fillMaxWidth(),
                enabled = manual != null
            ) { Text("Add key") }
        }
    }

    vault?.let { json ->
        PasswordDialog(onDismiss = { vault = null }) { password ->
            vault = null
            import(json, password)
        }
    }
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
fun PasswordDialog(onDismiss: () -> Unit, onUnlock: (String) -> Unit) {
    val password = rememberTextFieldState()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Encrypted Aegis vault") },
        text = {
            OutlinedSecureTextField(password, label = { Text("Password") })
        },
        confirmButton = {
            TextButton({ onUnlock(password.text.toString()) }) { Text("Unlock") }
        },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } }
    )
}

@Composable
fun ScanScreen(onBack: () -> Unit, onDone: () -> Unit) {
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
            Store.add(listOfNotNull(parseUri(text)))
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
        ?.takeIf { text -> parseUri(text) != null }
}

private const val MAX_IMPORT_BYTES = 4 shl 20

private fun read(context: Context, uri: Uri) = runCatching {
    val bytes = context.contentResolver.openInputStream(uri)?.use {
        it.readNBytes(MAX_IMPORT_BYTES + 1)
    }
    bytes?.takeIf { it.size <= MAX_IMPORT_BYTES }?.decodeToString()
}.getOrNull()

private fun clipboardText(context: Context) = context
    .getSystemService(ClipboardManager::class.java)
    .primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
