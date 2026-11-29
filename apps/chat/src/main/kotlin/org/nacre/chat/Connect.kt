package org.nacre.chat

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executors

private class QrAnalyzer(private val found: (String) -> Unit) : ImageAnalysis.Analyzer {
    private val reader = MultiFormatReader().apply {
        setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
    }

    override fun analyze(image: ImageProxy): Unit = image.use {
        val plane = it.planes[0]
        val bytes = ByteArray(plane.buffer.remaining()).also(plane.buffer::get)
        val source = PlanarYUVLuminanceSource(
            bytes,
            plane.rowStride,
            it.height,
            0,
            0,
            it.width,
            it.height,
            false
        )
        runCatching { reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text }
            .also { reader.reset() }
            .getOrNull()
            ?.takeIf { text -> text.startsWith("nacre-chat:") }
            ?.let(found)
        Unit
    }
}

@Composable
fun QrScanner(found: (String) -> Unit) {
    val owner = LocalLifecycleOwner.current
    var done by remember { mutableStateOf(false) }
    AndroidView(
        factory = { context ->
            PreviewView(context).also { view ->
                val future = ProcessCameraProvider.getInstance(context)
                future.addListener({
                    val provider = future.get()
                    val preview = Preview.Builder().build()
                    preview.surfaceProvider = view.surfaceProvider
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    analysis.setAnalyzer(
                        Executors.newSingleThreadExecutor(),
                        QrAnalyzer { text ->
                            view.post {
                                if (done) return@post
                                done = true
                                provider.unbindAll()
                                found(text)
                            }
                        }
                    )
                    provider.unbindAll()
                    provider.bindToLifecycle(
                        owner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        analysis
                    )
                }, context.mainExecutor)
            }
        },
        modifier = Modifier.fillMaxSize()
    )
}

@Composable
fun ConnectScreen(back: () -> Unit, open: (String) -> Unit) {
    val context = LocalContext.current
    var link by remember { mutableStateOf(Sync.inviteLink()) }
    var scanning by rememberSaveable { mutableStateOf(false) }
    var manual by rememberSaveable { mutableStateOf(false) }
    var pasted by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf(false) }
    var clipboard by remember { mutableStateOf(false) }
    val clipboardManager = context.getSystemService(ClipboardManager::class.java)
    val image = remember(link) { qr(link).asImageBitmap() }
    val camera = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { scanning = it }

    LaunchedEffect(Unit) {
        clipboard = clipboardManager.primaryClipDescription?.hasMimeType("text/*") == true
    }

    var confirming by remember { mutableStateOf<Invite?>(null) }

    fun add(text: String) {
        confirming = Sync.parseInvite(text)
        error = confirming == null
    }

    confirming?.let { invite ->
        InviteDialog(invite, { confirming = null }) {
            confirming = null
            open(it)
        }
    }

    if (scanning) {
        BackHandler { scanning = false }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            QrScanner { text ->
                scanning = false
                add(text)
            }
            Box(
                Modifier.align(Alignment.Center)
                    .size(260.dp)
                    .border(3.dp, Color.White, RoundedCornerShape(28.dp))
            )
            Text(
                "Point at a Chat code",
                Modifier.align(Alignment.TopCenter).padding(top = 96.dp),
                color = Color.White,
                style = MaterialTheme.typography.titleMedium
            )
            TextButton(
                { scanning = false },
                Modifier.align(Alignment.BottomCenter).padding(48.dp)
            ) { Text("Cancel", color = Color.White) }
        }
        return
    }

    Column(Modifier.fillMaxSize()) {
        TopBar("Add contact", back)
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Illustration(
                R.drawable.ill_connect,
                "Meet in person",
                "Scan each other's code to start an encrypted chat.",
                120.dp
            )
            if (clipboard) {
                Card(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Got an invite link?", Modifier.weight(1f))
                        Button({
                            val text = clipboardManager.primaryClip?.getItemAt(0)?.text
                            add(text?.toString().orEmpty())
                        }) {
                            Icon(painterResource(R.drawable.ic_paste), null)
                            Text("  Paste")
                        }
                    }
                }
            }

            Button(
                { camera.launch(Manifest.permission.CAMERA) },
                Modifier.fillMaxWidth().height(56.dp)
            ) {
                Icon(painterResource(R.drawable.ic_scan), null)
                Text("   Scan their code")
            }

            Card(
                Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(28.dp)
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        "Or let them scan yours",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Image(
                        image,
                        "Your code",
                        Modifier.size(240.dp)
                            .background(Color.White, RoundedCornerShape(16.dp))
                            .padding(12.dp)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton({
                            val send = Intent(Intent.ACTION_SEND)
                                .setType("text/plain")
                                .putExtra(Intent.EXTRA_TEXT, link)
                            context.startActivity(Intent.createChooser(send, null))
                        }) {
                            Icon(painterResource(R.drawable.ic_share), null)
                            Text("  Share link")
                        }
                        FilledTonalButton({ copy(context, link) }) {
                            Icon(painterResource(R.drawable.ic_copy), null)
                            Text("  Copy")
                        }
                    }
                    TextButton({
                        Store.resetInvites()
                        link = Sync.inviteLink()
                    }) { Text("Reset codes") }
                }
            }

            Text(
                "One scan is enough: you both appear in each other's chats. " +
                    "A code works once, expires after 7 days and carries your " +
                    "public key. Only share it with the person you mean.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
                textAlign = TextAlign.Center
            )

            if (!manual) {
                TextButton({ manual = true }) { Text("Enter a link instead") }
            } else {
                OutlinedTextField(
                    pasted,
                    {
                        pasted = it
                        error = false
                    },
                    Modifier.fillMaxWidth(),
                    label = { Text("Invite link") },
                    isError = error,
                    singleLine = true,
                    trailingIcon = {
                        TextButton({ add(pasted) }, enabled = pasted.isNotBlank()) {
                            Text("Add")
                        }
                    }
                )
            }
            if (error) {
                Text(
                    "That code didn't work. Ask for a new one.",
                    color = MaterialTheme.colorScheme.error
                )
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
fun InviteDialog(invite: Invite, dismiss: () -> Unit, opened: (String) -> Unit) {
    val conflict = remember(invite) { Sync.conflicts(invite) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Add ${invite.name.ifBlank { "this contact" }}?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (conflict) {
                    Text(
                        "This code doesn't match the safety number you already have " +
                            "for this contact. It may be a fake. Ask them in person.",
                        color = MaterialTheme.colorScheme.error
                    )
                    return@Column
                }
                Text("Only add people you know. Safety number:")
                Text(Sync.safetyNumber(invite), fontFamily = FontFamily.Monospace)
            }
        },
        confirmButton = {
            if (!conflict) {
                TextButton({
                    Sync.accept(invite)?.let { opened(it.mailbox) } ?: dismiss()
                }) {
                    Text("Add")
                }
            }
        },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } }
    )
}

@Composable
fun ServerSettings(server: Server, restart: () -> Unit) {
    var scanning by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf(false) }
    var candidate by remember { mutableStateOf<Server?>(null) }
    val camera = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { scanning = it }
    val custom = server != Server.DEFAULT

    ListItem(
        headlineContent = { Text(if (custom) "Own server" else "Default server") },
        supportingContent = {
            Text(server.host.take(16) + "….onion", fontFamily = FontFamily.Monospace)
        },
        trailingContent = {
            TextButton({ camera.launch(Manifest.permission.CAMERA) }) { Text("Scan") }
        },
        modifier = Modifier.clickable { editing = true }
    )
    if (custom) {
        TextButton(
            { candidate = Server.DEFAULT },
            Modifier.padding(horizontal = 8.dp)
        ) { Text("Use default server") }
    }

    if (scanning) {
        Dialog({ scanning = false }) {
            Box(Modifier.fillMaxWidth().height(360.dp)) {
                QrScanner { text ->
                    scanning = false
                    candidate = Server.parse(text)
                }
            }
        }
    }
    if (editing) {
        var link by rememberSaveable { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text("Server link") },
            text = {
                OutlinedTextField(
                    link,
                    { link = it },
                    placeholder = { Text("nacre-server:…") },
                    isError = link.isNotBlank() && Server.parse(link) == null
                )
            },
            confirmButton = {
                TextButton(
                    {
                        editing = false
                        candidate = Server.parse(link)
                    },
                    enabled = Server.parse(link) != null
                ) { Text("Next") }
            },
            dismissButton = { TextButton({ editing = false }) { Text("Cancel") } }
        )
    }
    candidate?.let { next ->
        AlertDialog(
            onDismissRequest = { candidate = null },
            title = { Text("Switch server?") },
            text = {
                Text(
                    "Messages waiting on the current server are lost. Your contacts " +
                        "are told your new server. Only use a server you trust to " +
                        "stay online.\n\n${next.host}",
                    fontFamily = FontFamily.Default
                )
            },
            confirmButton = {
                TextButton({
                    candidate = null
                    Sync.switchServer(next)
                    restart()
                }) { Text("Switch") }
            },
            dismissButton = { TextButton({ candidate = null }) { Text("Cancel") } }
        )
    }
}
