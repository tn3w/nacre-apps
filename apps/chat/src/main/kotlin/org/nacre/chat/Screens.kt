package org.nacre.chat

import android.app.Activity
import android.app.KeyguardManager
import android.app.UiModeManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.CancellationSignal
import android.provider.Settings as SystemSettings
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter

fun copy(context: Context, text: String) {
    context.getSystemService(ClipboardManager::class.java)
        .setPrimaryClip(
            ClipData.newPlainText("Chat", text).apply {
                description.extras = android.os.PersistableBundle().apply {
                    putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
        )
}

fun ago(time: Long): String {
    val now = System.currentTimeMillis()
    return when {
        now - time < DateUtils.MINUTE_IN_MILLIS -> "now"
        now - time < DateUtils.HOUR_IN_MILLIS -> "${(now - time) / 60_000}m"
        DateUtils.isToday(time) -> DateFormat.format("HH:mm", time).toString()
        now - time < DateUtils.WEEK_IN_MILLIS -> DateFormat.format("EEE", time).toString()
        else -> DateFormat.format("d MMM", time).toString()
    }
}

fun qr(text: String): Bitmap {
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0)
    val scale = 8
    val size = matrix.width * scale
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
    for (x in 0 until size) {
        for (y in 0 until size) {
            val dark = matrix[x / scale, y / scale]
            bitmap.setPixel(x, y, if (dark) android.graphics.Color.BLACK else -1)
        }
    }
    return bitmap
}

@Composable
fun Avatar(title: String, size: Dp = 48.dp) {
    Box(
        Modifier.size(
            size
        ).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center
    ) {
        val style = if (size > 60.dp) {
            MaterialTheme.typography.headlineMedium
        } else {
            MaterialTheme.typography.titleMedium
        }
        Text(
            initials(title),
            style = style,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

fun initials(title: String) = title.split(" ")
    .filter { it.firstOrNull()?.isLetterOrDigit() == true }
    .take(2)
    .joinToString("") { it.take(1).uppercase() }
    .ifEmpty { "?" }

@Composable
fun TopBar(
    title: String,
    back: (() -> Unit)? = null,
    actions: @Composable () -> Unit = {}
) {
    Row(
        Modifier.fillMaxWidth().statusBarsPadding().height(
            64.dp
        ).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (back != null) {
            IconButton(back) { Icon(painterResource(R.drawable.ic_back), "Back") }
        } else {
            Spacer(Modifier.size(12.dp))
        }
        Text(
            title,
            Modifier.weight(1f).padding(start = 8.dp),
            style = MaterialTheme.typography.titleLarge,
            maxLines = 1
        )
        actions()
    }
}

@Composable
fun Toggle(title: String, summary: String?, checked: Boolean, change: (Boolean) -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = summary?.let { { Text(it) } },
        trailingContent = { Switch(checked, change) },
        modifier = Modifier.clickable { change(!checked) }
    )
}

@Composable
fun Section(title: String) {
    Text(
        title,
        Modifier.padding(start = 16.dp, top = 20.dp, bottom = 4.dp),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold
    )
}

fun connection(online: Boolean) = if (online) "Connected over Tor" else "Connecting…"

fun security(contact: Contact) = when {
    contact.changedIdentity != null -> "Safety number changed"
    contact.verified -> "Verified"
    else -> "Not verified"
}

fun preview(message: Message?, group: Boolean): String {
    message ?: return ""
    val body = when {
        message.deleted -> "This message was deleted"
        message.attachment?.voice == true -> "Voice message"
        message.attachment?.image == true && message.text.isEmpty() -> "Photo"
        message.text.isEmpty() -> message.attachment?.name.orEmpty()
        else -> message.text
    }
    val author = if (message.mine) {
        "You"
    } else {
        Store.name(
            message.from
        ).substringBefore(" ")
    }
    return if (group || message.mine) "$author: $body" else body
}

fun previewIcon(message: Message?): Int? {
    val attachment = message?.attachment?.takeUnless { message.deleted } ?: return null
    return when {
        attachment.voice -> R.drawable.ic_mic
        attachment.image -> R.drawable.ic_photo
        else -> R.drawable.ic_document
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatsScreen(picking: Boolean, open: (String) -> Unit, navigate: (Screen) -> Unit) {
    val messages by Store.messages.collectAsState()
    val contacts by Store.contacts.collectAsState()
    val groups by Store.groups.collectAsState()
    val settings by Store.settings.collectAsState()
    val online by Store.online.collectAsState()
    var query by rememberSaveable { mutableStateOf<String?>(null) }
    var archived by rememberSaveable { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var chatMenu by remember { mutableStateOf<String?>(null) }

    val last = messages.groupBy {
        it.chat
    }.mapValues { (_, list) -> list.maxBy(Message::at) }
    val unread = messages.filter {
        it.status == Status.Received
    }.groupingBy { it.chat }.eachCount()
    val keys = contacts.map { it.mailbox }.filter { it !in settings.blocked } +
        groups.map { it.key }
    val visible = keys.filter { (it in settings.archived) == archived }
        .sortedByDescending { last[it]?.at ?: 0 }
    val pinned = visible.filter { it in settings.favorites }
    val others = visible - pinned.toSet()

    Scaffold(
        floatingActionButton = {
            Pop(!picking) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    SmallFloatingActionButton({ navigate(Screen.Connect) }) {
                        Icon(painterResource(R.drawable.ic_scan), "Add contact")
                    }
                    FloatingActionButton({ navigate(Screen.NewChat) }) {
                        Icon(painterResource(R.drawable.ic_edit), "New chat")
                    }
                }
            }
        }
    ) { padding ->
        Column(Modifier.padding(bottom = padding.calculateBottomPadding())) {
            val search = query
            if (search != null) {
                Row(
                    Modifier.statusBarsPadding().padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton({ query = null }) {
                        Icon(painterResource(R.drawable.ic_back), "Close search")
                    }
                    TextField(
                        search,
                        { query = it },
                        Modifier.weight(1f),
                        placeholder = { Text("Search") },
                        singleLine = true,
                        shape = CircleShape,
                        colors = TextFieldDefaults.colors(
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent
                        )
                    )
                }
            } else {
                val title = when {
                    picking -> "Send to…"
                    archived -> "Archived"
                    else -> "Chat"
                }
                TopBar(title, if (archived) ({ archived = false }) else null) {
                    IconButton({ query = "" }) {
                        Icon(painterResource(R.drawable.ic_search), "Search")
                    }
                    Box {
                        IconButton({ menu = true }) {
                            Icon(painterResource(R.drawable.ic_more), "More")
                        }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem({ Text("New group") }, {
                                menu = false
                                navigate(Screen.NewChat)
                            })
                            DropdownMenuItem({ Text("Archived chats") }, {
                                menu = false
                                archived = true
                            })
                            DropdownMenuItem({ Text("Settings") }, {
                                menu = false
                                navigate(Screen.Settings)
                            })
                        }
                    }
                }
                AnimatedVisibility(
                    !online,
                    enter = expandVertically(),
                    exit = shrinkVertically()
                ) { TorBanner() }
            }

            LazyColumn(Modifier.fillMaxSize()) {
                if (!search.isNullOrBlank()) {
                    val found = messages.filter {
                        it.text.contains(search, ignoreCase = true)
                    }
                    items(
                        found.sortedByDescending {
                            it.at
                        },
                        key = { it.id }
                    ) { message ->
                        ChatRow(
                            Store.title(message.chat),
                            message.text,
                            ago(message.at),
                            0,
                            Modifier.animateItem()
                        ) { open(message.chat) }
                    }
                    return@LazyColumn
                }

                if (keys.isEmpty()) {
                    item { EmptyChats { navigate(Screen.Connect) } }
                }
                if (pinned.isNotEmpty()) item { Section("Pinned") }
                items(pinned, key = { "pinned$it" }) { chat ->
                    ChatEntry(
                        chat,
                        last[chat],
                        unread[chat] ?: 0,
                        settings,
                        chatMenu,
                        open,
                        Modifier.animateItem()
                    ) {
                        chatMenu = it
                    }
                }
                if (pinned.isNotEmpty() && others.isNotEmpty()) item { Section("Chats") }
                items(others, key = { it }) { chat ->
                    ChatEntry(
                        chat,
                        last[chat],
                        unread[chat] ?: 0,
                        settings,
                        chatMenu,
                        open,
                        Modifier.animateItem()
                    ) {
                        chatMenu = it
                    }
                }
                item {
                    val count = keys.count { it in settings.archived }
                    if (count > 0 && !archived) {
                        ListItem(
                            leadingContent = {
                                Icon(painterResource(R.drawable.ic_archive), null)
                            },
                            headlineContent = { Text("Archived ($count)") },
                            modifier = Modifier.clickable { archived = true }
                        )
                    }
                    Spacer(Modifier.height(160.dp))
                }
            }
        }
    }
}

@Composable
private fun EmptyChats(connect: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(top = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Illustration(
            R.drawable.ill_chats,
            "Private messages over Tor",
            "No phone number needed. Scan a friend's code or share yours to start."
        )
        Button(connect, contentPadding = ButtonDefaults.ButtonWithIconContentPadding) {
            Icon(painterResource(R.drawable.ic_scan), null, Modifier.size(18.dp))
            Spacer(Modifier.size(8.dp))
            Text("Add contact")
        }
        RestoreButton()
    }
}

@Composable
private fun ChatEntry(
    chat: String,
    message: Message?,
    unread: Int,
    settings: Settings,
    menu: String?,
    open: (String) -> Unit,
    modifier: Modifier,
    showMenu: (String?) -> Unit
) {
    Box(modifier) {
        ChatRow(
            Store.title(chat),
            preview(message, Store.group(chat) != null),
            message?.let { ago(it.at) }.orEmpty(),
            unread,
            status = message?.takeIf { it.mine && !it.deleted }?.status,
            icon = previewIcon(message),
            muted = chat in settings.muted,
            onLongClick = { showMenu(chat) }
        ) { open(chat) }
        ChatMenu(chat, menu == chat) { showMenu(null) }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatRow(
    title: String,
    subtitle: String,
    time: String,
    unread: Int,
    modifier: Modifier = Modifier,
    status: Status? = null,
    icon: Int? = null,
    muted: Boolean = false,
    onLongClick: () -> Unit = {},
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier.fillMaxWidth()
            .combinedClickable(onLongClick = onLongClick, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Avatar(title, 52.dp)
        Column(Modifier.weight(1f).padding(start = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = if (unread > 0) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (muted) {
                    Icon(
                        painterResource(R.drawable.ic_mute),
                        "Muted",
                        Modifier.padding(horizontal = 4.dp).size(16.dp),
                        tint = colors.outline
                    )
                }
                Text(
                    time,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (unread > 0) colors.onSurface else colors.outline,
                    fontWeight = if (unread > 0) FontWeight.Bold else FontWeight.Normal
                )
            }
            Row(
                Modifier.padding(top = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                status?.let { StatusIcon(it) }
                icon?.let {
                    val size = Modifier.size(16.dp)
                    Icon(painterResource(it), null, size, tint = colors.outline)
                }
                Text(
                    subtitle,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.outline,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (unread > 0) {
                    Badge(
                        Modifier.padding(start = 8.dp),
                        containerColor = colors.primary,
                        contentColor = colors.onPrimary
                    ) { Text("$unread", Modifier.padding(horizontal = 2.dp)) }
                }
            }
        }
    }
}

@Composable
fun ChatMenu(chat: String, expanded: Boolean, dismiss: () -> Unit) {
    val settings by Store.settings.collectAsState()
    var confirm by remember { mutableStateOf(false) }
    fun flip(set: Set<String>) = if (chat in set) set - chat else set + chat

    DropdownMenu(expanded, dismiss) {
        val pinned = chat in settings.favorites
        DropdownMenuItem({ Text(if (pinned) "Unpin" else "Pin") }, {
            Store.settings { it.copy(favorites = flip(it.favorites)) }
            dismiss()
        })
        DropdownMenuItem({ Text(if (chat in settings.muted) "Unmute" else "Mute") }, {
            Store.settings { it.copy(muted = flip(it.muted)) }
            dismiss()
        })
        DropdownMenuItem({
            Text(
                if (chat in
                    settings.archived
                ) {
                    "Unarchive"
                } else {
                    "Archive"
                }
            )
        }, {
            Store.settings { it.copy(archived = flip(it.archived)) }
            dismiss()
        })
        if (Store.group(chat) == null) {
            DropdownMenuItem({ Text("Block") }, {
                Store.block(chat)
                dismiss()
            })
        }
        DropdownMenuItem({ Text("Delete") }, { confirm = true })
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Delete ${Store.title(chat)}?") },
            text = { Text("Removes the chat and its messages from this device.") },
            confirmButton = {
                TextButton({
                    Store.group(chat)?.let(Sync::leave) ?: Store.deleteChat(chat)
                    confirm = false
                    dismiss()
                }) { Text("Delete") }
            },
            dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } }
        )
    }
}

@Composable
fun NewChatScreen(back: () -> Unit, navigate: (Screen) -> Unit, open: (String) -> Unit) {
    val contacts by Store.contacts.collectAsState()
    var grouping by rememberSaveable { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf("") }
    var chosen by remember { mutableStateOf(emptySet<String>()) }
    val sorted = contacts.sortedBy { it.name.lowercase() }

    Column(Modifier.fillMaxSize()) {
        TopBar(if (grouping) "New group" else "New chat", back) {
            if (grouping) {
                TextButton(
                    {
                        val me = Sync.self()
                        val group = Group(
                            id = randomBytes(16).hex(),
                            name = name.trim(),
                            admins = listOf(me.mailbox),
                            members =
                                listOf(me) + contacts.filter { it.mailbox in chosen }
                        )
                        Sync.shareGroup(group)
                        open(group.key)
                    },
                    enabled = name.isNotBlank() && chosen.isNotEmpty()
                ) { Text("Create") }
            }
        }
        LazyColumn {
            if (grouping) {
                item {
                    OutlinedTextField(
                        name,
                        { name = it.take(64) },
                        Modifier.fillMaxWidth().padding(16.dp),
                        label = { Text("Group name") },
                        singleLine = true
                    )
                }
            } else {
                item {
                    ListItem(
                        leadingContent = { Circle(R.drawable.ic_person_add) },
                        headlineContent = { Text("Add contact") },
                        supportingContent = { Text("Scan or share a code") },
                        modifier = Modifier.clickable { navigate(Screen.Connect) }
                    )
                    ListItem(
                        leadingContent = { Circle(R.drawable.ic_group) },
                        headlineContent = { Text("New group") },
                        modifier = Modifier.clickable { grouping = true }
                    )
                    if (sorted.isEmpty()) {
                        Illustration(
                            R.drawable.ill_contacts,
                            "No contacts yet",
                            "Add someone by scanning their code or sharing yours.",
                            120.dp
                        )
                    } else {
                        Section("Contacts")
                    }
                }
            }
            items(sorted, key = { it.mailbox }) { contact ->
                ListItem(
                    leadingContent = { Avatar(contact.name) },
                    headlineContent = { Text(Store.name(contact.mailbox)) },
                    supportingContent = { Text(security(contact)) },
                    trailingContent = if (grouping) {
                        {
                            Checkbox(contact.mailbox in chosen, { on ->
                                chosen =
                                    if (on) {
                                        chosen + contact.mailbox
                                    } else {
                                        chosen -
                                            contact.mailbox
                                    }
                            })
                        }
                    } else {
                        null
                    },
                    modifier = Modifier.clickable {
                        if (!grouping) return@clickable open(contact.mailbox)
                        chosen = if (contact.mailbox in chosen) {
                            chosen - contact.mailbox
                        } else {
                            chosen + contact.mailbox
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun Circle(icon: Int) {
    Box(
        Modifier.size(
            48.dp
        ).clip(CircleShape).background(MaterialTheme.colorScheme.primary),
        contentAlignment = Alignment.Center
    ) {
        Icon(painterResource(icon), null, tint = MaterialTheme.colorScheme.onPrimary)
    }
}

enum class Page(val title: String, val icon: Int, val summary: String) {
    Account("Account", R.drawable.ic_person, "Name, mailbox ID, delete account"),
    Appearance("Appearance", R.drawable.ic_photo, "Theme, message font size"),
    Chats("Chats", R.drawable.ic_chat, "Enter key, message history"),
    Notifications("Notifications", R.drawable.ic_mute, "Content, sound, in-chat sounds"),
    Privacy("Privacy", R.drawable.ic_lock, "Receipts, disappearing messages, blocked"),
    Security("Security", R.drawable.ic_key, "Screen lock, screen security, panic wipe"),
    Devices("Linked devices", R.drawable.ic_devices, "Link, list and unlink devices"),
    Backup("Backup", R.drawable.ic_archive, "Encrypted backup file, restore"),
    Storage("Data and storage", R.drawable.ic_archive, "Storage usage, media"),
    Connection("Connection", R.drawable.ic_settings, "Bridges, server, cover traffic"),
    Blocked("Blocked", R.drawable.ic_lock, "")
}

private val lockTimeouts = listOf(
    0 to "Immediately",
    60 to "1 minute",
    300 to "5 minutes",
    1800 to "30 minutes",
    3600 to "1 hour"
)

private val keepOptions =
    listOf(0 to "Forever", 365 to "1 year", 180 to "6 months", 30 to "30 days")

private val fontScales =
    listOf(0.85f to "Small", 1f to "Normal", 1.15f to "Large", 1.3f to "Huge")

fun secure(context: Context) =
    context.getSystemService(KeyguardManager::class.java).isDeviceSecure

fun authenticate(activity: Activity, title: String, success: () -> Unit) {
    if (!secure(activity)) return success()
    val callback = object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(
            result: BiometricPrompt.AuthenticationResult
        ) = success()
    }
    BiometricPrompt.Builder(activity)
        .setTitle(title)
        .setAllowedAuthenticators(
            Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL
        )
        .build()
        .authenticate(CancellationSignal(), activity.mainExecutor, callback)
}

fun chime() = runCatching {
    ToneGenerator(AudioManager.STREAM_NOTIFICATION, 40)
        .startTone(ToneGenerator.TONE_PROP_ACK, 120)
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun Preferences(content: @Composable () -> Unit) {
    val settings by Store.settings.collectAsState()
    val density = LocalDensity.current
    val scaled = Density(density.density, density.fontScale * settings.fontScale)
    CompositionLocalProvider(LocalDensity provides scaled) {
        InterceptPlatformTextInput(
            { request, next -> next.startInputMethod(Incognito(request)) },
            content = content
        )
    }
}

private class Incognito(val request: PlatformTextInputMethodRequest) :
    PlatformTextInputMethodRequest {
    override fun createInputConnection(outAttributes: EditorInfo): InputConnection {
        val connection = request.createInputConnection(outAttributes)
        if (Store.settings.value.incognitoKeyboard) {
            outAttributes.imeOptions =
                outAttributes.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        return connection
    }
}

@Composable
fun <T> Choice(
    title: String,
    options: List<Pair<T, String>>,
    selected: T,
    choose: (T) -> Unit
) {
    val label = options.find { it.first == selected }?.second ?: "Custom"
    var open by remember { mutableStateOf(false) }
    Box {
        ListItem(
            headlineContent = { Text(title) },
            supportingContent = { Text(label) },
            modifier = Modifier.clickable { open = true }
        )
        DropdownMenu(open, { open = false }) {
            options.forEach { (value, label) ->
                DropdownMenuItem({ Text(label) }, {
                    open = false
                    choose(value)
                })
            }
        }
    }
}

@Composable
fun Note(text: String) {
    Text(
        text,
        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.outline
    )
}

@Composable
fun Confirm(
    title: String,
    text: String,
    action: String,
    dismiss: () -> Unit,
    confirm: () -> Unit
) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            TextButton({
                dismiss()
                confirm()
            }) { Text(action, color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } }
    )
}

@Composable
fun SettingsScreen(activity: Activity, back: () -> Unit) {
    val settings by Store.settings.collectAsState()
    val online by Store.online.collectAsState()
    var page by rememberSaveable { mutableStateOf<Page?>(null) }

    val current = page
    if (current != null) {
        val parent = if (current == Page.Blocked) Page.Privacy else null
        BackHandler { page = parent }
        return Column(Modifier.fillMaxSize()) {
            TopBar(current.title, { page = parent })
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SettingsPage(current, settings, activity) { page = it }
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        TopBar("Settings", back)
        Column(Modifier.verticalScroll(rememberScrollState())) {
            ListItem(
                leadingContent = { Avatar(settings.name, 64.dp) },
                headlineContent = { Text(settings.name.ifBlank { "No name" }) },
                supportingContent = { Text(connection(online)) },
                modifier = Modifier.clickable { page = Page.Account }
            )
            Page.entries.filter { it != Page.Blocked }.forEach { entry ->
                ListItem(
                    leadingContent = { Icon(painterResource(entry.icon), null) },
                    headlineContent = { Text(entry.title) },
                    supportingContent = { Text(entry.summary) },
                    modifier = Modifier.clickable { page = entry }
                )
            }
        }
    }
}

@Composable
private fun SettingsPage(
    page: Page,
    settings: Settings,
    activity: Activity,
    navigate: (Page) -> Unit
) {
    when (page) {
        Page.Account -> AccountSettings(settings, activity)
        Page.Appearance -> AppearanceSettings(settings, activity)
        Page.Chats -> ChatSettings(settings, activity)
        Page.Notifications -> NotificationSettings(settings, activity)
        Page.Privacy -> PrivacySettings(settings) { navigate(Page.Blocked) }
        Page.Security -> SecuritySettings(settings, activity)
        Page.Devices -> DevicesSettings(activity)
        Page.Backup -> BackupSettings(activity)
        Page.Storage -> StorageSettings(settings)
        Page.Connection -> ConnectionSettings(settings, activity)
        Page.Blocked -> BlockedSettings(settings)
    }
}

@Composable
private fun AccountSettings(settings: Settings, activity: Activity) {
    var name by rememberSaveable { mutableStateOf(settings.name) }
    var deleting by remember { mutableStateOf(false) }

    Column(
        Modifier.fillMaxWidth().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) { Avatar(settings.name, 80.dp) }
    OutlinedTextField(
        name,
        { name = it.take(64) },
        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        label = { Text("Your name (optional)") },
        singleLine = true,
        trailingIcon = {
            if (name != settings.name) {
                TextButton({
                    Store.settings { it.copy(name = name.trim()) }
                    Sync.announceName()
                }) { Text("Save") }
            }
        }
    )
    ListItem(
        headlineContent = { Text("Mailbox ID") },
        supportingContent = {
            Text(
                Store.account.mailbox.chunked(8).joinToString(" "),
                fontFamily = FontFamily.Monospace
            )
        },
        modifier = Modifier.clickable { copy(activity, Store.account.mailbox) }
    )
    Note(
        "Messages use the Signal Protocol (PQXDH with Kyber-1024, Double " +
            "Ratchet, sealed sender, sender keys) and travel only over Tor. The " +
            "server keeps ciphertext for up to 14 days and sees which mailboxes " +
            "receive messages, when, and roughly how large. Experimental: not " +
            "independently audited. Keys stay on this device unless you export an " +
            "encrypted backup. There is no phone number, so no registration lock is " +
            "needed: your mailbox is bound to your keys."
    )
    TextButton({ deleting = true }, Modifier.padding(8.dp)) {
        Text("Delete account", color = MaterialTheme.colorScheme.error)
    }

    if (!deleting) return
    Confirm(
        "Delete account?",
        "Deletes your server mailbox and every chat, key and file here.",
        "Delete",
        { deleting = false }
    ) {
        authenticate(activity, "Delete account") {
            Sync.launch {
                runCatching { Api.close(Store.account) }
                Store.wipe(activity)
            }
        }
    }
}

@Composable
private fun AppearanceSettings(settings: Settings, activity: Activity) {
    Choice("Theme", Theme.entries.map { it to it.label }, settings.theme) { theme ->
        Store.settings { it.copy(theme = theme) }
        activity.getSystemService(UiModeManager::class.java)
            .setApplicationNightMode(theme.mode)
    }
    Choice("Font size", fontScales, settings.fontScale) { scale ->
        Store.settings { it.copy(fontScale = scale) }
    }
}

@Composable
private fun ChatSettings(settings: Settings, activity: Activity) {
    var clearing by remember { mutableStateOf(false) }

    Toggle(
        "Enter key sends",
        "Send with the keyboard's enter key",
        settings.enterSends
    ) { value -> Store.settings { it.copy(enterSends = value) } }
    Section("Message history")
    Choice("Keep messages", keepOptions, settings.keepDays) { days ->
        Store.settings { it.copy(keepDays = days) }
        Store.expire()
    }
    Note("Older messages and their files are deleted from this device.")
    TextButton({ clearing = true }, Modifier.padding(8.dp)) {
        Text("Clear all chats", color = MaterialTheme.colorScheme.error)
    }

    if (!clearing) return
    Confirm(
        "Clear all chats?",
        "Deletes every message and file. Contacts and groups stay.",
        "Clear",
        { clearing = false }
    ) { authenticate(activity, "Clear all chats", Store::clearAll) }
}

@Composable
private fun NotificationSettings(settings: Settings, activity: Activity) {
    Choice("Show", Reveal.entries.map { it to it.label }, settings.reveal) { reveal ->
        Store.settings { it.copy(reveal = reveal) }
    }
    Note("The lock screen shows only “New message” while the device is locked.")
    ListItem(
        headlineContent = { Text("Sound and vibration") },
        supportingContent = { Text("Set in Android's notification settings") },
        modifier = Modifier.clickable {
            activity.startActivity(
                Intent(SystemSettings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(SystemSettings.EXTRA_APP_PACKAGE, activity.packageName)
                    .putExtra(SystemSettings.EXTRA_CHANNEL_ID, MESSAGES_CHANNEL)
            )
        }
    )
    Toggle(
        "In-chat sounds",
        "Play a sound for messages in the open chat",
        settings.chatSounds
    ) { value -> Store.settings { it.copy(chatSounds = value) } }
    Note("Mute single chats from their menu or chat info.")
}

@Composable
private fun PrivacySettings(settings: Settings, blocked: () -> Unit) {
    ListItem(
        headlineContent = { Text("Blocked") },
        supportingContent = { Text("${settings.blocked.size} contacts") },
        modifier = Modifier.clickable(onClick = blocked)
    )
    Section("Messaging")
    Toggle(
        "Read receipts",
        "Others see when you read their messages",
        settings.readReceipts
    ) { value -> Store.settings { it.copy(readReceipts = value) } }
    Toggle("Delivery receipts", null, settings.deliveryReceipts) { value ->
        Store.settings { it.copy(deliveryReceipts = value) }
    }
    Toggle("Typing indicators", null, settings.typing) { value ->
        Store.settings { it.copy(typing = value) }
    }
    Note("Link previews are never generated, so links make no network requests.")
    Section("Disappearing messages")
    Choice("Default timer for new chats", timers, settings.defaultTimer) { seconds ->
        Store.settings { it.copy(defaultTimer = seconds) }
    }
    Section("Keyboard")
    Toggle(
        "Incognito keyboard",
        "Ask the keyboard not to learn from what you type",
        settings.incognitoKeyboard
    ) { value -> Store.settings { it.copy(incognitoKeyboard = value) } }
}

@Composable
private fun SecuritySettings(settings: Settings, activity: Activity) {
    var wiping by remember { mutableStateOf(false) }
    val available = secure(activity)

    Toggle(
        "Screen lock",
        if (available) "Unlock with fingerprint or PIN" else "Set a device PIN first",
        settings.lock
    ) { value ->
        if (value && !available) return@Toggle
        authenticate(activity, "Change screen lock") {
            Store.settings { it.copy(lock = value) }
        }
    }
    if (settings.lock) {
        Choice("Lock after", lockTimeouts, settings.lockTimeout) { seconds ->
            Store.settings { it.copy(lockTimeout = seconds) }
        }
    }
    Toggle(
        "Screen security",
        "Block screenshots and hide in recents. Applies after restart",
        settings.secureScreen
    ) { value -> Store.settings { it.copy(secureScreen = value) } }
    Note("Verify safety numbers in each contact's chat info.")
    Section("Emergency")
    TextButton({ wiping = true }, Modifier.padding(8.dp)) {
        Text("Panic wipe", color = MaterialTheme.colorScheme.error)
    }
    Note("Erases every chat, key and file here at once, without contacting the server.")

    if (!wiping) return
    Confirm(
        "Wipe everything now?",
        "This cannot be undone. Your mailbox stays on the server until it expires.",
        "Wipe",
        { wiping = false }
    ) { Store.wipe(activity) }
}

@Composable
private fun StorageSettings(settings: Settings) {
    val messages by Store.messages.collectAsState()
    val context = LocalContext.current
    val (total, attachments) = remember(messages) { Store.storage() }

    ListItem(
        headlineContent = { Text("Storage used") },
        supportingContent = {
            Text(
                "${Formatter.formatShortFileSize(context, total)} in total, " +
                    "${Formatter.formatShortFileSize(context, attachments)} of files, " +
                    "${messages.size} messages"
            )
        }
    )
    Section("Media")
    Toggle(
        "Show media from non-contacts",
        "Off keeps group members' files but shows them only as attachments",
        settings.strangerMedia
    ) { value -> Store.settings { it.copy(strangerMedia = value) } }
    Note("Media arrives with the message, so opening it makes no network request.")
}

@Composable
private fun BlockedSettings(settings: Settings) {
    if (settings.blocked.isEmpty()) Note("Blocked contacts can't reach you.")
    settings.blocked.forEach { mailbox ->
        ListItem(
            leadingContent = { Avatar(Store.name(mailbox)) },
            headlineContent = { Text(Store.name(mailbox)) },
            trailingContent = {
                TextButton({ Store.unblock(mailbox) }) { Text("Unblock") }
            }
        )
    }
}

@Composable
private fun ConnectionSettings(settings: Settings, activity: Activity) {
    BridgeSettings(settings, activity)
    ServerSettings(settings.server) { restart(activity) }
    Toggle(
        "Stay connected",
        "Get messages while the app is closed",
        settings.background
    ) { value ->
        Store.settings { it.copy(background = value) }
        if (!value) activity.stopService(Intent(activity, SyncService::class.java))
    }
    Note(
        "Cover traffic: padded dummy uploads that make your sending harder to " +
            "time for network observers. The server can still tell them apart."
    )
    Cover.entries.forEach { option ->
        Row(
            Modifier.fillMaxWidth()
                .clickable { Store.settings { it.copy(cover = option) } }
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(settings.cover == option, {
                Store.settings { it.copy(cover = option) }
            })
            Text(option.label)
        }
    }
}

@Composable
private fun BridgeSettings(settings: Settings, activity: Activity) {
    var line by rememberSaveable { mutableStateOf(settings.bridgeLine) }
    val started = remember { settings.bridge to settings.bridgeLine }
    Bridge.entries.forEach { option ->
        ListItem(
            leadingContent = {
                RadioButton(settings.bridge == option, {
                    Store.settings { it.copy(bridge = option) }
                })
            },
            headlineContent = { Text(option.label) },
            supportingContent = { Text(option.summary) },
            modifier = Modifier.clickable { Store.settings { it.copy(bridge = option) } }
        )
    }
    if (settings.bridge == Bridge.Custom) {
        OutlinedTextField(
            line,
            {
                line = it
                Store.settings { settings -> settings.copy(bridgeLine = it) }
            },
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            label = { Text("obfs4 or webtunnel bridge lines") },
            isError = line.isNotBlank() && customBridges(line).isEmpty(),
            minLines = 2
        )
    }
    if (started != settings.bridge to settings.bridgeLine) {
        Button(
            { restart(activity) },
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
        ) { Text("Reconnect now") }
    }
}

fun restart(activity: Activity) {
    activity.stopService(Intent(activity, SyncService::class.java))
    val launch = activity.packageManager.getLaunchIntentForPackage(activity.packageName)
    activity.startActivity(Intent.makeRestartActivityTask(launch?.component))
    Runtime.getRuntime().exit(0)
}
