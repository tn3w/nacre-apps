package org.nacre.chat

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.delay

private val reactions = listOf("👍", "❤️", "😂", "😮", "😢", "🙏")

@Composable
fun ThreadScreen(chat: String, onBack: () -> Unit, onOpen: (String) -> Unit) {
    var info by rememberSaveable { mutableStateOf(false) }
    if (info) return InfoScreen(chat) { info = false }

    val context = LocalContext.current
    val messages by Store.messages.collectAsState()
    val typing by Store.typing.collectAsState()
    val contacts by Store.contacts.collectAsState()
    val groups by Store.groups.collectAsState()
    val settings = Store.settings.collectAsState().value.effective
    val online by Store.online.collectAsState()
    var draft by rememberSaveable(chat) { mutableStateOf("") }
    var replyTo by remember { mutableStateOf<Message?>(null) }
    var editing by remember { mutableStateOf<Message?>(null) }
    var selected by remember { mutableStateOf<Message?>(null) }
    var forwarding by remember { mutableStateOf<Message?>(null) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val thread =
        remember(messages, chat) {
            messages.filter { it.chat == chat }.sortedByDescending { it.at }
        }
    val list = rememberLazyListState()
    LaunchedEffect(thread.firstOrNull()?.id) {
        val newest = thread.firstOrNull() ?: return@LaunchedEffect
        if (newest.mine || list.firstVisibleItemIndex <= 2) list.animateScrollToItem(0)
    }
    val contact = contacts.find { it.mailbox == chat }
    val group = groups.find { it.key == chat }
    val member =
        group?.members?.any { it.mailbox == Store.account.mailbox } ?: (contact != null)

    DisposableEffect(chat) {
        Store.visible.value = chat
        onDispose { Store.visible.value = null }
    }
    LaunchedEffect(thread.size) { Sync.markRead(chat) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            now = System.currentTimeMillis()
            Store.expire()
        }
    }

    fun attach(uri: Uri?) {
        uri ?: return
        val reply = replyTo?.id
        sendAttachment(context, uri) { Sync.sendText(chat, "", reply, attachment = it) }
        replyTo = null
    }
    val media =
        rememberLauncherForActivityResult(
            ActivityResultContracts.PickVisualMedia(),
            ::attach
        )
    val document =
        rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument(),
            ::attach
        )
    val progress by videoProgress.collectAsState()

    Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().padding(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onBack) { Icon(painterResource(R.drawable.ic_back), "Back") }
            Row(
                Modifier
                    .weight(1f)
                    .clip(CircleShape)
                    .clickable { info = true }
                    .padding(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Avatar(Store.title(chat), 40.dp)
                Column(Modifier.padding(start = 12.dp)) {
                    Text(
                        Store.title(chat),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val subtitle =
                        when {
                            (typing[chat] ?: 0) > now -> Subtitle.Typing
                            !online -> Subtitle.Connecting
                            settings.timer(chat) > 0 -> Subtitle.Timer
                            group != null -> Subtitle.Members
                            contact?.verified == true -> Subtitle.Verified
                            else -> null
                        }
                    val members = group?.members?.size ?: 0
                    HeaderSubtitle(subtitle, settings.timer(chat), members)
                }
            }
            if (contact != null && !settings.lockdown) {
                CallButtons(contact.mailbox)
            }
            IconButton({ info = true }) {
                Icon(painterResource(R.drawable.ic_more), "Details")
            }
        }

        contact?.changedIdentity?.let {
            Surface(color = MaterialTheme.colorScheme.errorContainer) {
                Row(
                    Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Safety number changed. This can mean a new phone " +
                            "or an attack. Verify in person.",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall
                    )
                    TextButton({ Sync.trustNewKey(contact) }) { Text("Accept") }
                }
            }
        }

        LazyColumn(Modifier.weight(1f).fillMaxWidth(), list, reverseLayout = true) {
            itemsIndexed(thread, key = { _, message -> message.id }) { index, message ->
                val older = thread.getOrNull(index + 1)
                val newer = thread.getOrNull(index - 1)
                val newDay = older == null || day(older.at) != day(message.at)
                Column(Modifier.animateItem()) {
                    if (newDay) DayChip(message.at)
                    Bubble(
                        message,
                        group != null && (newDay || older?.from != message.from),
                        newer?.from != message.from,
                        now
                    ) { selected = message }
                }
            }
            item { ChatIntro(chat, contact) { info = true } }
        }

        if (!member) {
            Text(
                "You are not a member of this group",
                Modifier.fillMaxWidth().padding(16.dp),
                textAlign = TextAlign.Center
            )
            return@Column
        }
        progress?.let { LinearProgressIndicator({ it }, Modifier.fillMaxWidth()) }
        Composer(
            draft = draft,
            onDraft = {
                draft = it
                if (it.isNotEmpty()) Sync.typing(chat)
            },
            label =
                editing?.let { "Edit message" }
                    ?: replyTo?.let {
                        "${Store.name(
                            it.from
                        )}: ${preview(it, false).substringAfter(": ")}"
                    },
            onCancel = {
                if (editing != null) draft = ""
                editing = null
                replyTo = null
            },
            onMedia = {
                val type = ActivityResultContracts.PickVisualMedia.ImageAndVideo
                media.launch(PickVisualMediaRequest(type))
            },
            onDocument = { document.launch(arrayOf("*/*")) },
            onVoice = { Sync.sendText(chat, "", replyTo?.id, attachment = it) },
            onSend = {
                val text = draft.trim()
                editing?.let { Sync.edit(it, text) }
                    ?: Sync.sendText(chat, text, replyTo?.id)
                draft = ""
                editing = null
                replyTo = null
            }
        )
    }

    selected?.let { message ->
        MessageActions(
            message,
            dismiss = { selected = null },
            reply = { replyTo = message },
            edit = {
                editing = message
                draft = message.text
            },
            forward = { forwarding = message }
        )
    }
    forwarding?.let { message ->
        ForwardDialog({ forwarding = null }) { target ->
            Sync.forward(message, target)
            forwarding = null
            onOpen(target)
        }
    }
}

@Composable
private fun ChatIntro(chat: String, contact: Contact?, verify: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Avatar(Store.title(chat), 80.dp)
        Text(Store.title(chat), style = MaterialTheme.typography.titleLarge)
        Column(
            Modifier
                .padding(top = 8.dp)
                .widthIn(max = 280.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val color = MaterialTheme.colorScheme.onSurfaceVariant
                Icon(
                    painterResource(R.drawable.ic_lock),
                    null,
                    Modifier.size(14.dp),
                    color
                )
                Text(
                    "End-to-end encrypted over Tor",
                    style = MaterialTheme.typography.labelMedium,
                    color = color
                )
            }
            if (contact != null && !contact.verified) {
                Text(
                    "Verify safety number",
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = verify)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

private enum class Subtitle { Typing, Connecting, Timer, Members, Verified }

@Composable
private fun HeaderSubtitle(subtitle: Subtitle?, timer: Int, members: Int) {
    val color = MaterialTheme.colorScheme.outline
    val fade = { fadeIn() togetherWith fadeOut() }
    AnimatedContent(subtitle, transitionSpec = { fade() }) { current ->
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val icon =
                when (current) {
                    Subtitle.Timer -> R.drawable.ic_timer
                    Subtitle.Verified -> R.drawable.ic_verified
                    else -> null
                }
            val size = Modifier.size(14.dp)
            icon?.let { Icon(painterResource(it), null, size, tint = color) }
            val text =
                when (current) {
                    Subtitle.Typing -> "typing"
                    Subtitle.Connecting -> "Connecting…"
                    Subtitle.Timer -> duration(timer.toLong())
                    Subtitle.Members -> "$members members"
                    Subtitle.Verified -> "Verified"
                    null -> return@Row
                }
            Text(text, style = MaterialTheme.typography.bodySmall, color = color)
            if (current == Subtitle.Typing) TypingDots(color)
        }
    }
}

@Composable
private fun Composer(
    draft: String,
    onDraft: (String) -> Unit,
    label: String?,
    onCancel: () -> Unit,
    onMedia: () -> Unit,
    onDocument: () -> Unit,
    onVoice: (Pair<Attachment, ByteArray>) -> Unit,
    onSend: () -> Unit
) {
    val app = LocalContext.current
    val enterSends =
        Store.settings
            .collectAsState()
            .value.enterSends
    var recorder by remember { mutableStateOf<VoiceRecorder?>(null) }
    var started by remember { mutableLongStateOf(0L) }
    var locked by remember { mutableStateOf(false) }
    var drag by remember { mutableStateOf(Offset.Zero) }
    var attachMenu by remember { mutableStateOf(false) }
    val microphone =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (!granted) {
                val text = "Allow microphone access to record voice messages"
                Toast.makeText(app, text, Toast.LENGTH_LONG).show()
            }
        }
    val voice by rememberUpdatedState(onVoice)

    fun stop(send: Boolean) {
        val active = recorder ?: return
        recorder = null
        locked = false
        drag = Offset.Zero
        if (!send) return active.cancel()
        active.finish()?.let(voice)
    }

    fun start(): Boolean {
        val permission = Manifest.permission.RECORD_AUDIO
        if (app.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            microphone.launch(permission)
            return false
        }
        val created = runCatching { VoiceRecorder(app) { stop(true) } }.getOrNull()
        recorder = created ?: return false
        started = SystemClock.elapsedRealtime()
        return true
    }

    val recordGesture =
        Modifier.pointerInput(Unit) {
            val cancelDistance = 120.dp.toPx()
            val lockDistance = 100.dp.toPx()
            awaitEachGesture {
                val down = awaitFirstDown()
                if (locked) {
                    waitForUpOrCancellation()?.let { stop(true) }
                    return@awaitEachGesture
                }
                if (!start()) return@awaitEachGesture
                while (true) {
                    val change =
                        awaitPointerEvent().changes.firstOrNull {
                            it.id ==
                                down.id
                        }
                    if (change == null ||
                        !change.pressed
                    ) {
                        return@awaitEachGesture stop(true)
                    }
                    drag = change.position - down.position
                    if (drag.x < -cancelDistance) return@awaitEachGesture stop(false)
                    if (drag.y < -lockDistance) {
                        locked = true
                        drag = Offset.Zero
                        return@awaitEachGesture
                    }
                }
            }
        }

    Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
        label?.let {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(start = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    it,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2
                )
                IconButton(onCancel) {
                    Icon(painterResource(R.drawable.ic_close), "Cancel")
                }
            }
        }
        Row(verticalAlignment = Alignment.Bottom) {
            if (recorder != null) {
                RecordingBar(started, locked, { stop(false) }, Modifier.weight(1f))
            } else {
                Row(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(28.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainer),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box {
                        IconButton({ attachMenu = true }) {
                            Icon(painterResource(R.drawable.ic_attach), "Attach")
                        }
                        DropdownMenu(attachMenu, { attachMenu = false }) {
                            DropdownMenuItem(
                                { Text("Photos & videos") },
                                {
                                    attachMenu = false
                                    onMedia()
                                },
                                leadingIcon = {
                                    Icon(painterResource(R.drawable.ic_photo), null)
                                }
                            )
                            DropdownMenuItem(
                                { Text("Document") },
                                {
                                    attachMenu = false
                                    onDocument()
                                },
                                leadingIcon = {
                                    Icon(painterResource(R.drawable.ic_attach), null)
                                }
                            )
                        }
                    }
                    TextField(
                        draft,
                        onDraft,
                        Modifier.weight(1f).heightIn(max = 160.dp),
                        placeholder = { Text("Message") },
                        keyboardOptions =
                            KeyboardOptions(
                                imeAction =
                                    if (enterSends) ImeAction.Send else ImeAction.Default
                            ),
                        keyboardActions =
                            KeyboardActions(
                                onSend = { if (draft.isNotBlank()) onSend() }
                            ),
                        colors =
                            TextFieldDefaults.colors(
                                focusedContainerColor = Color.Transparent,
                                unfocusedContainerColor = Color.Transparent,
                                focusedIndicatorColor = Color.Transparent,
                                unfocusedIndicatorColor = Color.Transparent
                            )
                    )
                }
            }
            val sending = draft.isNotBlank()
            val icon = if (sending || locked) R.drawable.ic_send else R.drawable.ic_mic
            val tap = Modifier.clickable(onClick = onSend)
            val action = if (sending) tap else recordGesture
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (recorder != null && !locked) {
                    Text(
                        "Slide up\nto lock",
                        Modifier.padding(bottom = 8.dp),
                        color = MaterialTheme.colorScheme.outline,
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.labelSmall
                    )
                }
                Box(
                    Modifier
                        .padding(start = 8.dp)
                        .offset { IntOffset(drag.x.toInt().coerceAtMost(0), 0) }
                        .size(if (recorder != null && !locked) 64.dp else 52.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary)
                        .then(action),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painterResource(icon),
                        if (sending || locked) "Send" else "Hold to record",
                        tint = MaterialTheme.colorScheme.onPrimary
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MessageActions(
    message: Message,
    dismiss: () -> Unit,
    reply: () -> Unit,
    edit: () -> Unit,
    forward: () -> Unit
) {
    val context = LocalContext.current

    fun act(action: () -> Unit): () -> Unit = {
        action()
        dismiss()
    }
    ModalBottomSheet(onDismissRequest = dismiss) {
        Column(Modifier.padding(bottom = 24.dp)) {
            if (!message.deleted) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    reactions.forEach { emoji ->
                        val mine = message.reactions[Store.account.mailbox] == emoji
                        Box(
                            Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(
                                    if (mine) {
                                        MaterialTheme.colorScheme.surfaceVariant
                                    } else {
                                        Color.Transparent
                                    }
                                ).clickable(
                                    onClick =
                                        act {
                                            Sync.react(message, if (mine) "" else emoji)
                                        }
                                ),
                            contentAlignment = Alignment.Center
                        ) { Text(emoji, style = MaterialTheme.typography.headlineSmall) }
                    }
                }
                Spacer(Modifier.size(8.dp))
                Action(R.drawable.ic_reply, "Reply", act(reply))
                Action(R.drawable.ic_forward, "Forward", act(forward))
                if (message.text.isNotEmpty()) {
                    Action(
                        R.drawable.ic_copy,
                        "Copy",
                        act { copy(context, message.text) }
                    )
                }
                if (message.mine && message.attachment == null) {
                    Action(R.drawable.ic_edit, "Edit", act(edit))
                }
            }
            Action(
                R.drawable.ic_delete,
                "Delete for me",
                act { Sync.delete(message, false) }
            )
            if (message.mine && !message.deleted) {
                Action(
                    R.drawable.ic_delete,
                    "Delete for everyone",
                    act { Sync.delete(message, true) }
                )
            }
        }
    }
}

@Composable
private fun Action(icon: Int, label: String, onClick: () -> Unit) {
    ListItem(
        leadingContent = { Icon(painterResource(icon), null) },
        headlineContent = { Text(label) },
        modifier = Modifier.clickable(onClick = onClick)
    )
}

@Composable
private fun ForwardDialog(dismiss: () -> Unit, pick: (String) -> Unit) {
    val settings by Store.settings.collectAsState()
    val contacts by Store.contacts.collectAsState()
    val groups by Store.groups.collectAsState()
    val chats =
        contacts.map { it.mailbox }.filter { it !in settings.blocked } + groups.map { it.key }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Forward to") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                chats.forEach { chat ->
                    ListItem(
                        leadingContent = { Avatar(Store.title(chat), 40.dp) },
                        headlineContent = { Text(Store.title(chat)) },
                        modifier = Modifier.clickable { pick(chat) }
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(dismiss) { Text("Cancel") } }
    )
}

@Composable
private fun CallButtons(peer: String) {
    val context = LocalContext.current
    val noted = File(context.filesDir, "call-note")
    var pending by remember { mutableStateOf<Boolean?>(null) }
    var note by remember { mutableStateOf<Boolean?>(null) }
    val permissions = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        val video = pending ?: return@rememberLauncherForActivityResult
        pending = null
        if (granted[Manifest.permission.RECORD_AUDIO] == true) {
            Calls.start(context, peer, video)
        }
    }
    fun call(video: Boolean) {
        if (!noted.exists()) return run { note = video }
        pending = video
        val wanted = listOfNotNull(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA.takeIf { video }
        )
        permissions.launch(wanted.toTypedArray())
    }
    IconButton({
        call(false)
    }) { Icon(painterResource(R.drawable.ic_call), "Voice call") }
    IconButton({
        call(true)
    }) { Icon(painterResource(R.drawable.ic_video), "Video call") }
    note?.let { video ->
        AlertDialog(
            onDismissRequest = { note = null },
            title = { Text("Calls over Tor") },
            text = {
                Text(
                    "Calls are end-to-end encrypted and go through Tor, so voice " +
                        "and video arrive about half a second late. Pause briefly " +
                        "before you answer."
                )
            },
            confirmButton = {
                TextButton({
                    noted.writeText("")
                    note = null
                    call(video)
                }) { Text("Call") }
            },
            dismissButton = { TextButton({ note = null }) { Text("Cancel") } }
        )
    }
}
