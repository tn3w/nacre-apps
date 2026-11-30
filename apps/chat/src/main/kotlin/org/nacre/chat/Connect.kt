package org.nacre.chat

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

@Composable
fun ConnectScreen(back: () -> Unit, open: (String) -> Unit) {
    val context = LocalContext.current
    var link by remember { mutableStateOf(Links.invite()) }
    var scanning by rememberSaveable { mutableStateOf(false) }
    var manual by rememberSaveable { mutableStateOf(false) }
    var pasted by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf(false) }
    var clipboard by remember { mutableStateOf(false) }
    var denied by remember { mutableStateOf(false) }
    val clipboardManager = context.getSystemService(ClipboardManager::class.java)
    val camera =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) {
            scanning = it
            denied = !it
        }

    LaunchedEffect(Unit) {
        clipboard = clipboardManager.primaryClipDescription?.hasMimeType("text/*") == true
    }

    var confirming by remember { mutableStateOf<Invite?>(null) }

    fun add(text: String) {
        confirming = Links.parseInvite(text)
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
                Modifier
                    .align(Alignment.Center)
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

    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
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
                            Text("Paste", Modifier.padding(start = 8.dp))
                        }
                    }
                }
            }

            Button(
                { camera.launch(Manifest.permission.CAMERA) },
                Modifier.fillMaxWidth().height(56.dp)
            ) {
                Icon(painterResource(R.drawable.ic_scan), null)
                Text("Scan their code", Modifier.padding(start = 12.dp))
            }

            if (denied) {
                Text(
                    "Allow camera access in Android settings to scan codes.",
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center
                )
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
                    QrCode(link, "Your code")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton({
                            val send =
                                Intent(Intent.ACTION_SEND)
                                    .setType("text/plain")
                                    .putExtra(Intent.EXTRA_TEXT, link)
                            context.startActivity(Intent.createChooser(send, null))
                        }) {
                            Icon(painterResource(R.drawable.ic_share), null)
                            Text("Share link", Modifier.padding(start = 8.dp))
                        }
                        FilledTonalButton({ copy(context, link) }) {
                            Icon(painterResource(R.drawable.ic_copy), null)
                            Text("Copy", Modifier.padding(start = 8.dp))
                        }
                    }
                    TextButton({
                        Store.resetInvites()
                        link = Links.invite()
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
    val conflict = remember(invite) { Links.conflicts(invite) }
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
                if (invite.server != Server.DEFAULT) {
                    Text("Uses another server: ${invite.server.host}")
                }
                Text("Only add people you know. Safety number:")
                Text(Links.safetyNumber(invite), fontFamily = FontFamily.Monospace)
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
