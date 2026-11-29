package org.nacre.chat

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.nacre.core.Palette

private val reactions = listOf("👍", "❤️", "😂", "😮", "😢", "🙏")
val timers = listOf(
    0 to "Off",
    300 to "5 minutes",
    3600 to "1 hour",
    86_400 to "1 day",
    604_800 to "1 week"
)

private fun duration(seconds: Long) = when {
    seconds >= 86_400 -> "${seconds / 86_400}d"
    seconds >= 3600 -> "${seconds / 3600}h"
    seconds >= 60 -> "${seconds / 60}m"
    else -> "${seconds}s"
}

@Composable
fun ThreadScreen(chat: String, onBack: () -> Unit, onOpen: (String) -> Unit) {
    var info by rememberSaveable { mutableStateOf(false) }
    if (info) return InfoScreen(chat) { info = false }

    val context = LocalContext.current
    val messages by Store.messages.collectAsState()
    val typing by Store.typing.collectAsState()
    val contacts by Store.contacts.collectAsState()
    val groups by Store.groups.collectAsState()
    val settings by Store.settings.collectAsState()
    val online by Store.online.collectAsState()
    var draft by rememberSaveable(chat) { mutableStateOf("") }
    var replyTo by remember { mutableStateOf<Message?>(null) }
    var editing by remember { mutableStateOf<Message?>(null) }
    var selected by remember { mutableStateOf<Message?>(null) }
    var forwarding by remember { mutableStateOf<Message?>(null) }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    val thread = messages.filter { it.chat == chat }.sortedByDescending { it.at }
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
    val media = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
        ::attach
    )
    val document = rememberLauncherForActivityResult(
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
                Modifier.weight(1f).clip(CircleShape).clickable {
                    info = true
                }.padding(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Avatar(Store.title(chat), 40.dp)
                Column(Modifier.padding(start = 12.dp)) {
                    Text(
                        Store.title(chat),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1
                    )
                    val subtitle = when {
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
            IconButton({
                info = true
            }) { Icon(painterResource(R.drawable.ic_more), "Details") }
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

        LazyColumn(Modifier.weight(1f).fillMaxWidth(), reverseLayout = true) {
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
            label = editing?.let { "Edit message" }
                ?: replyTo?.let {
                    "${Store.name(it.from)}: ${preview(it, false).substringAfter(": ")}"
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
            Modifier.padding(top = 8.dp)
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
                    Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = verify)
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
            val icon = when (current) {
                Subtitle.Timer -> R.drawable.ic_timer
                Subtitle.Verified -> R.drawable.ic_verified
                else -> null
            }
            val size = Modifier.size(14.dp)
            icon?.let { Icon(painterResource(it), null, size, tint = color) }
            val text = when (current) {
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
    val enterSends = Store.settings.collectAsState().value.enterSends
    var recorder by remember { mutableStateOf<VoiceRecorder?>(null) }
    var started by remember { mutableLongStateOf(0L) }
    var locked by remember { mutableStateOf(false) }
    var drag by remember { mutableStateOf(Offset.Zero) }
    var attachMenu by remember { mutableStateOf(false) }
    val microphone = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {}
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

    val recordGesture = Modifier.pointerInput(Unit) {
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
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                if (change == null || !change.pressed) return@awaitEachGesture stop(true)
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
                Modifier.fillMaxWidth()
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
                    Modifier.weight(1f)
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
                        keyboardOptions = KeyboardOptions(
                            imeAction =
                                if (enterSends) ImeAction.Send else ImeAction.Default
                        ),
                        keyboardActions = KeyboardActions(
                            onSend = { if (draft.isNotBlank()) onSend() }
                        ),
                        colors = TextFieldDefaults.colors(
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
            val action = if (sending) {
                Modifier.clickable(
                    onClick = onSend
                )
            } else {
                recordGesture
            }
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
                    Modifier.padding(start = 8.dp)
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Bubble(
    message: Message,
    showAuthor: Boolean,
    tail: Boolean,
    now: Long,
    select: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val mine = message.mine
    val corner = if (tail) 4.dp else 18.dp
    val shape = if (mine) {
        RoundedCornerShape(18.dp, 18.dp, corner, 18.dp)
    } else {
        RoundedCornerShape(18.dp, 18.dp, 18.dp, corner)
    }
    Column(
        Modifier.fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = if (tail) 6.dp else 1.dp)
            .padding(start = if (mine) 48.dp else 0.dp, end = if (mine) 0.dp else 48.dp),
        horizontalAlignment = if (mine) Alignment.End else Alignment.Start
    ) {
        Surface(
            color = if (mine) ownBubble() else colors.surfaceContainer,
            contentColor = colors.onSurface,
            shape = shape,
            modifier = Modifier.widthIn(max = 300.dp)
                .combinedClickable(onLongClick = select, onClick = {})
        ) {
            Column(
                Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (showAuthor && !mine) {
                    Text(
                        Store.name(message.from),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
                if (message.forwarded) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val size = Modifier.size(14.dp)
                        Icon(painterResource(R.drawable.ic_forward), null, size)
                        Text(
                            "Forwarded",
                            style = MaterialTheme.typography.labelSmall,
                            fontStyle = FontStyle.Italic
                        )
                    }
                }
                message.reply?.let { Store.message(message.chat, it) }?.let { quoted ->
                    Column(
                        Modifier.clip(RoundedCornerShape(10.dp))
                            .background(LocalContentColor.current.copy(alpha = 0.12f))
                            .padding(8.dp)
                    ) {
                        Text(
                            Store.name(quoted.from),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            preview(quoted, false).substringAfter(": "),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2
                        )
                    }
                }
                if (message.deleted) {
                    Text("This message was deleted", fontStyle = FontStyle.Italic)
                }
                message.attachment?.let { AttachmentView(it, message.from) }
                if (message.text.isNotEmpty()) MessageText(message.text)
                Row(
                    Modifier.align(Alignment.End),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (message.expireAt > 0) {
                        Icon(
                            painterResource(R.drawable.ic_timer),
                            "Disappears in",
                            Modifier.size(12.dp),
                            tint = LocalContentColorAlpha()
                        )
                    }
                    Text(
                        footer(message, now),
                        style = MaterialTheme.typography.labelSmall,
                        color = LocalContentColorAlpha()
                    )
                    if (mine && !message.deleted) StatusIcon(message.status)
                }
            }
        }
        val summary = message.reactions.values.groupingBy { it }.eachCount().entries
            .joinToString(" ") { (emoji, count) ->
                if (count >
                    1
                ) {
                    "$emoji $count"
                } else {
                    emoji
                }
            }
        Pop(summary.isNotEmpty()) {
            Surface(
                shape = CircleShape,
                color = colors.surfaceVariant,
                border = BorderStroke(2.dp, colors.surface),
                modifier = Modifier.offset(y = (-6).dp).padding(horizontal = 8.dp)
            ) {
                AnimatedContent(summary, Modifier.animateContentSize()) {
                    Text(it, Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
                }
            }
        }
    }
}

@Composable
private fun LocalContentColorAlpha() =
    androidx.compose.material3.LocalContentColor.current.copy(alpha = 0.7f)

private fun footer(message: Message, now: Long) = buildList {
    val left = (message.expireAt - now) / 1000
    if (message.expireAt > 0) add(duration(left.coerceAtLeast(0)))
    if (message.edited) add("edited")
    add(DateFormat.format("HH:mm", message.at).toString())
}.joinToString(" · ")

@Composable
private fun MessageText(text: String) {
    val context = LocalContext.current
    var confirming by remember { mutableStateOf(false) }
    val geo = Regex("geo:-?[0-9.]+,-?[0-9.]+").find(text)?.value
    val modifier = if (geo == null) Modifier else Modifier.clickable { confirming = true }
    Text(text, modifier, style = MaterialTheme.typography.bodyLarge)
    if (!confirming || geo == null) return
    AlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text("Open in another app?") },
        text = { Text("This location opens in an external maps app, which can see it.") },
        confirmButton = {
            TextButton({
                confirming = false
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(geo)))
                }
            }) { Text("Open") }
        },
        dismissButton = { TextButton({ confirming = false }) { Text("Cancel") } }
    )
}

@Composable
private fun AttachmentView(attachment: Attachment, from: String) {
    val context = LocalContext.current
    val trusted = from.isEmpty() || Store.contact(from) != null ||
        Store.settings.value.strangerMedia
    if (attachment.image && trusted) {
        val bitmap = remember(attachment.id) {
            Store.attachment(attachment.id)?.let { bytes ->
                decodeImage(bytes)?.asImageBitmap()
            }
        }
        if (bitmap != null) {
            return Image(
                bitmap,
                attachment.name,
                Modifier.widthIn(max = 260.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { view(context, attachment) }
            )
        }
    }
    if (attachment.voice) return VoiceBubble(attachment, Store.name(from))
    var revealed by remember { mutableStateOf(false) }
    if (attachment.mime.startsWith("video/") && (trusted || revealed)) {
        return VideoBubble(attachment) {
            FileRow(attachment) { view(context, attachment) }
        }
    }
    FileRow(attachment) {
        if (attachment.mime.startsWith(
                "video/"
            )
        ) {
            revealed = true
        } else {
            view(context, attachment)
        }
    }
}

@Composable
private fun FileRow(attachment: Attachment, open: () -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(12.dp))
            .background(LocalContentColor.current.copy(alpha = 0.12f))
            .clickable(onClick = open)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(painterResource(R.drawable.ic_document), null)
        Column(Modifier.padding(start = 8.dp)) {
            Text(attachment.name, maxLines = 1)
            Text(
                "${attachment.size / 1024} KB",
                style = MaterialTheme.typography.labelSmall
            )
        }
    }
}

private fun view(context: Context, attachment: Attachment) {
    val uri = Store.openable(context, attachment) ?: return
    val intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, attachment.mime)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    runCatching { context.startActivity(Intent.createChooser(intent, attachment.name)) }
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
                            Modifier.size(48.dp)
                                .clip(CircleShape)
                                .background(
                                    if (mine) {
                                        MaterialTheme.colorScheme.surfaceVariant
                                    } else {
                                        Color.Transparent
                                    }
                                )
                                .clickable(
                                    onClick = act {
                                        Sync.react(message, if (mine) "" else emoji)
                                    }
                                ),
                            contentAlignment = Alignment.Center
                        ) { Text(emoji, style = MaterialTheme.typography.headlineSmall) }
                    }
                }
                Spacer(Modifier.size(8.dp))
                Action(R.drawable.ic_back, "Reply", act(reply))
                Action(R.drawable.ic_forward, "Forward", act(forward))
                if (message.text.isNotEmpty()) {
                    Action(
                        R.drawable.ic_copy,
                        "Copy",
                        act {
                            copy(context, message.text)
                        }
                    )
                }
                if (message.mine && message.attachment == null) {
                    Action(R.drawable.ic_edit, "Edit", act(edit))
                }
            }
            Action(
                R.drawable.ic_delete,
                "Delete for me",
                act {
                    Sync.delete(message, false)
                }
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
    val chats =
        Store.contacts.value.map { it.mailbox } + Store.groups.value.map { it.key }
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
fun InfoScreen(chat: String, back: () -> Unit) {
    BackHandler(onBack = back)
    val contacts by Store.contacts.collectAsState()
    val groups by Store.groups.collectAsState()
    val settings by Store.settings.collectAsState()
    val contact = contacts.find { it.mailbox == chat }
    val group = groups.find { it.key == chat }
    var name by rememberSaveable {
        mutableStateOf(contact?.name ?: group?.name.orEmpty())
    }
    var adding by remember { mutableStateOf(false) }
    var timerMenu by remember { mutableStateOf(false) }
    val admin = group != null && Store.account.mailbox in group.admins
    val editable = group == null || admin || !group.adminsOnly

    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
        TopBar("", back)
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Column(
                Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Avatar(Store.title(chat), 96.dp)
                Text(Store.title(chat), style = MaterialTheme.typography.headlineSmall)
                contact?.let {
                    Text(security(it), style = MaterialTheme.typography.bodyMedium)
                }
                group?.let { Text("Group · ${it.members.size} members") }
            }
            OutlinedTextField(
                name,
                { name = it.take(64) },
                Modifier.fillMaxWidth().padding(16.dp),
                label = { Text(if (group != null) "Group name" else "Nickname") },
                singleLine = true,
                enabled = editable,
                trailingIcon = {
                    if (name.trim() != Store.title(chat)) {
                        TextButton({
                            contact?.let {
                                Store.saveContact(it.copy(name = name.trim()))
                            }
                            group?.let { Sync.shareGroup(it.copy(name = name.trim())) }
                        }) { Text("Save") }
                    }
                }
            )

            Box {
                val current = timers.find { it.first == settings.timer(chat) }?.second
                ListItem(
                    leadingContent = { Icon(painterResource(R.drawable.ic_timer), null) },
                    headlineContent = { Text("Disappearing messages") },
                    supportingContent = { Text(current ?: "Custom") },
                    modifier = Modifier.clickable { timerMenu = true }
                )
                DropdownMenu(timerMenu, { timerMenu = false }) {
                    timers.forEach { (seconds, label) ->
                        DropdownMenuItem({ Text(label) }, {
                            Sync.setTimer(chat, seconds)
                            timerMenu = false
                        })
                    }
                }
            }
            Toggle("Pin chat", null, chat in settings.favorites) { on ->
                Store.settings {
                    it.copy(
                        favorites = if (on) {
                            it.favorites + chat
                        } else {
                            it.favorites -
                                chat
                        }
                    )
                }
            }
            Toggle("Mute notifications", null, chat in settings.muted) { on ->
                Store.settings {
                    it.copy(
                        muted = if (on) {
                            it.muted + chat
                        } else {
                            it.muted -
                                chat
                        }
                    )
                }
            }
            Toggle("Archive", null, chat in settings.archived) { on ->
                Store.settings {
                    it.copy(archived = if (on) it.archived + chat else it.archived - chat)
                }
            }

            contact?.let { SecurityPanel(it) }
            group?.let { GroupPanel(it, admin, { adding = true }, back) }
            TextButton({ Store.clear(chat) }, Modifier.padding(8.dp)) {
                Text("Clear messages", color = MaterialTheme.colorScheme.error)
            }
        }
    }

    if (adding && group != null) {
        val candidates = contacts.filter { candidate ->
            group.members.none { it.mailbox == candidate.mailbox }
        }
        AlertDialog(
            onDismissRequest = { adding = false },
            title = { Text("Add member") },
            text = {
                Column {
                    if (candidates.isEmpty()) Text("All your contacts are in this group")
                    candidates.forEach { candidate ->
                        ListItem(
                            leadingContent = { Avatar(candidate.name, 40.dp) },
                            headlineContent = { Text(Store.name(candidate.mailbox)) },
                            modifier = Modifier.clickable {
                                Sync.shareGroup(
                                    group.copy(
                                        members =
                                            group.members + candidate
                                    )
                                )
                                adding = false
                            }
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton({ adding = false }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun SecurityPanel(contact: Contact) {
    Section("Safety number")
    Icon(
        painterResource(R.drawable.ill_security),
        null,
        Modifier.fillMaxWidth().padding(vertical = 8.dp).size(96.dp),
        tint = MaterialTheme.colorScheme.onSurface
    )
    Text(
        "Compare these numbers with ${contact.name.ifBlank {
            "your contact"
        }} in person. " +
            "If they match, your chat with them is not intercepted.",
        Modifier.padding(horizontal = 16.dp),
        style = MaterialTheme.typography.bodySmall
    )
    Text(
        Store.account.safetyNumber(contact.mailbox, contact.identityKey),
        Modifier.fillMaxWidth().padding(16.dp),
        fontFamily = FontFamily.Monospace,
        textAlign = TextAlign.Center
    )
    Toggle("Mark as verified", null, contact.verified) { verified ->
        Store.saveContact(contact.copy(verified = verified))
    }
}

@Composable
private fun GroupPanel(group: Group, admin: Boolean, add: () -> Unit, back: () -> Unit) {
    var leaving by remember { mutableStateOf(false) }
    val me = Store.account.mailbox
    Section("${group.members.size} members")
    if (admin) {
        Toggle("Only admins can edit", "Name and members", group.adminsOnly) { only ->
            Sync.shareGroup(group.copy(adminsOnly = only))
        }
    }
    if (admin || !group.adminsOnly) {
        ListItem(
            leadingContent = { Icon(painterResource(R.drawable.ic_person_add), null) },
            headlineContent = { Text("Add members") },
            modifier = Modifier.clickable(onClick = add)
        )
    }
    group.members.forEach { member ->
        var menu by remember { mutableStateOf(false) }
        ListItem(
            leadingContent = { Avatar(member.name, 40.dp) },
            headlineContent = { Text(if (member.mailbox == me) "You" else member.name) },
            supportingContent = { if (member.mailbox in group.admins) Text("Admin") },
            trailingContent = {
                if (admin && member.mailbox != me) {
                    Box {
                        IconButton({ menu = true }) {
                            Icon(painterResource(R.drawable.ic_more), "Options")
                        }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem({ Text("Make admin") }, {
                                val admins = (group.admins + member.mailbox).distinct()
                                Sync.shareGroup(group.copy(admins = admins))
                                menu = false
                            })
                            DropdownMenuItem({ Text("Remove") }, {
                                val remaining = group.members.filter {
                                    it.mailbox !=
                                        member.mailbox
                                }
                                Sync.shareGroup(
                                    group.copy(
                                        members = remaining,
                                        admins = group.admins - member.mailbox
                                    ),
                                    previous = group.members
                                )
                                menu = false
                            })
                        }
                    }
                }
            }
        )
    }
    TextButton({ leaving = true }, Modifier.padding(8.dp)) {
        Text("Leave group", color = MaterialTheme.colorScheme.error)
    }
    if (leaving) {
        AlertDialog(
            onDismissRequest = { leaving = false },
            title = { Text("Leave ${group.name}?") },
            confirmButton = {
                TextButton({
                    Sync.leave(group)
                    back()
                }) { Text("Leave") }
            },
            dismissButton = { TextButton({ leaving = false }) { Text("Cancel") } }
        )
    }
}

private fun decodeImage(bytes: ByteArray): android.graphics.Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val pixels = bounds.outWidth.toLong() * bounds.outHeight
    if (bounds.outWidth <= 0 || pixels > 100_000_000) return null
    var sample = 1
    while (bounds.outWidth / sample > 1080 ||
        bounds.outHeight / sample > 1080
    ) {
        sample *= 2
    }
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}.getOrNull()

@Composable
private fun ownBubble() = if (MaterialTheme.colorScheme.background ==
    Palette.Ink
) {
    Palette.Slate
} else {
    Palette.Frost
}
