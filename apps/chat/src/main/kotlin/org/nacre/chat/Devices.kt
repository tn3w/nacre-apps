package org.nacre.chat

import android.Manifest
import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.signal.libsignal.protocol.ecc.ECKeyPair

private fun deviceName(device: Int) = when (device) {
    Store.account.device -> "This device"
    1 -> "Primary device"
    else -> Store.account.deviceName(device) ?: "Device $device"
}

private const val LOAD_ATTEMPTS = 3

@Composable
fun DevicesSettings(activity: Activity) {
    val account = Store.account
    var devices by remember { mutableStateOf<List<Int>?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var scanning by rememberSaveable { mutableStateOf(false) }
    var request by remember { mutableStateOf<LinkRequest?>(null) }
    var unlinking by remember { mutableStateOf<Int?>(null) }
    var typing by remember { mutableStateOf(false) }
    val camera = rememberLauncherForActivityResult(RequestPermission()) { scanning = it }

    fun reload() = Sync.launch {
        repeat(LOAD_ATTEMPTS) {
            Store.online.first { it }
            runCatching { Api.devices(account) }.onSuccess {
                devices = it
                status = null
                return@launch
            }
            delay(2_000)
        }
        status = "Couldn't load devices. Check the connection."
    }

    fun run(task: () -> Unit, done: String) = Sync.launch {
        status = runCatching(task).fold({ done }, { "Failed: ${it.message}" })
        reload()
    }

    LaunchedEffect(Unit) { reload() }

    Note(
        "Linked devices share your identity, contacts, groups and chats, but each " +
            "has its own keys. A new device gets your message history. Contacts " +
            "encrypt every message to all of your devices, and what you send is " +
            "copied to your other devices."
    )
    devices?.forEach { device ->
        ListItem(
            leadingContent = { Icon(painterResource(R.drawable.ic_devices), null) },
            headlineContent = { Text(deviceName(device)) },
            supportingContent = { Text("Device $device") },
            trailingContent = {
                if (account.primary && device != account.device) {
                    TextButton({ unlinking = device }) { Text("Unlink") }
                }
            }
        )
    }
    if (devices == null && status == null) Note("Loading…")
    if (account.primary) {
        Button(
            { camera.launch(Manifest.permission.CAMERA) },
            Modifier.padding(horizontal = 16.dp)
        ) { Text("Link a new device") }
        TextButton({ typing = true }, Modifier.padding(horizontal = 8.dp)) {
            Text("Enter code instead")
        }
    }
    status?.let { Note(it) }
    if (account.primary && Store.contacts.value.isEmpty() &&
        Store.groups.value.isEmpty()
    ) {
        LinkThisDevice(activity)
    }

    if (scanning) {
        Dialog({ scanning = false }) {
            Box(Modifier.fillMaxWidth().height(360.dp)) {
                QrScanner { text ->
                    scanning = false
                    request = Sync.parseLink(text)
                    if (request == null) status = "That isn't a device link code."
                }
            }
        }
    }
    if (typing) {
        EnterCode({ typing = false }) {
            typing = false
            request = it
        }
    }
    request?.let { pending ->
        ApproveLink(pending, { request = null }) {
            request = null
            authenticate(activity, "Link ${pending.name}") {
                status = "Linking…"
                run({ Sync.link(pending) }, "${pending.name} is linked")
            }
        }
    }
    unlinking?.let { device ->
        Confirm(
            "Unlink ${deviceName(device)}?",
            "It can no longer send or receive messages. Your contacts stop " +
                "encrypting to it on their next message.",
            "Unlink",
            { unlinking = null }
        ) { run({ Sync.unlink(device) }, "${deviceName(device)} is unlinked") }
    }
}

@Composable
private fun EnterCode(dismiss: () -> Unit, found: (LinkRequest) -> Unit) {
    var code by rememberSaveable { mutableStateOf("") }
    val request = Sync.parseLink(code)
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Device link code") },
        text = {
            OutlinedTextField(
                code,
                { code = it.trim() },
                placeholder = { Text("nacre-link:…") },
                isError = code.isNotEmpty() && request == null
            )
        },
        confirmButton = {
            TextButton({
                request?.let(found)
            }, enabled = request != null) { Text("Next") }
        },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } }
    )
}

@Composable
private fun ApproveLink(request: LinkRequest, dismiss: () -> Unit, approve: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Link ${request.name}?") },
        text = {
            Text(
                "This device gets your identity key, contacts, groups and message " +
                    "history and can read and send all your messages. Only link a " +
                    "device you own and are holding right now. If someone else showed " +
                    "you this code, cancel."
            )
        },
        confirmButton = { TextButton(approve) { Text("Link device") } },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } }
    )
}

@Composable
private fun LinkThisDevice(activity: Activity) {
    val key = remember { ECKeyPair.generate() }
    val token = remember { randomBytes(16).hex() }
    var code by remember { mutableStateOf<String?>(null) }

    TextButton({ code = Sync.linkCode(token, key) }, Modifier.padding(8.dp)) {
        Text("Use this phone as a linked device")
    }
    val shown = code ?: return

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(shown) {
        while (true) {
            val linked = withContext(Dispatchers.IO) {
                runCatching { Sync.awaitLink(token, key) }.getOrDefault(false)
            }
            if (linked) return@LaunchedEffect lifecycle.withResumed { restart(activity) }
            delay(1_000)
        }
    }
    AlertDialog(
        onDismissRequest = { code = null },
        title = { Text("Link to your main device") },
        text = {
            Column {
                Text(
                    "On your main device open Settings, Linked devices, Link a new " +
                        "device and scan this code. This phone's empty account is " +
                        "replaced."
                )
                Image(
                    remember(shown) { qr(shown).asImageBitmap() },
                    "Link code",
                    Modifier.padding(top = 16.dp).size(240.dp)
                        .background(Color.White, RoundedCornerShape(16.dp))
                        .padding(12.dp)
                )
            }
        },
        confirmButton = { TextButton({ code = null }) { Text("Cancel") } }
    )
}
