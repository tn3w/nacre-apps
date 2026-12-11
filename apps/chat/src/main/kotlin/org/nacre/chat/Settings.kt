package org.nacre.chat

import android.Manifest
import android.app.Activity
import android.app.UiModeManager
import android.content.Intent
import android.provider.Settings as SystemSettings
import android.text.format.Formatter
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first

enum class Page(val title: String, val icon: Int, val summary: String) {
    Account("Account", R.drawable.ic_person, "Name, mailbox ID, delete account"),
    Appearance("Appearance", R.drawable.ic_photo, "Theme, message font size"),
    Chats("Chats", R.drawable.ic_chat, "Enter key, message history"),
    Notifications(
        "Notifications",
        R.drawable.ic_message,
        "Content, sound, in-chat sounds"
    ),
    Privacy("Privacy", R.drawable.ic_lock, "Receipts, disappearing messages, blocked"),
    Security("Security", R.drawable.ic_key, "Lockdown Mode, screen lock, panic wipe"),
    Backup("Backup", R.drawable.ic_archive, "Encrypted backup file, restore"),
    Storage("Data and storage", R.drawable.ic_document, "Storage usage, media"),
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
            Column(
                Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding()
            ) {
                SettingsPage(current, settings, activity) { page = it }
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        TopBar("Settings", back)
        Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding()) {
            ListItem(
                leadingContent = { Avatar(settings.name, 64.dp) },
                headlineContent = { Text(settings.name.ifBlank { "Add your name" }) },
                supportingContent = {
                    val lockdown = if (settings.lockdown) " · Lockdown Mode" else ""
                    Text(connection(online) + lockdown)
                },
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
            if (name.trim() != settings.name) {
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
        trailingContent = {
            IconButton({ copy(activity, Store.account.mailbox) }) {
                Icon(painterResource(R.drawable.ic_copy), "Copy mailbox ID")
            }
        }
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
    val reveals = Reveal.entries.map { it to it.label }
    Choice("Show", reveals, settings.effective.reveal, settings.lockdown) { reveal ->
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
    val forced = settings.effective
    val locked = settings.lockdown
    ListItem(
        headlineContent = { Text("Blocked") },
        supportingContent = {
            val count = settings.blocked.size
            Text(if (count == 1) "1 contact" else "$count contacts")
        },
        modifier = Modifier.clickable(onClick = blocked)
    )
    Section("Messaging")
    Toggle(
        "Read receipts",
        "Others see when you read their messages",
        forced.readReceipts,
        locked
    ) { value -> Store.settings { it.copy(readReceipts = value) } }
    Toggle("Delivery receipts", null, settings.deliveryReceipts) { value ->
        Store.settings { it.copy(deliveryReceipts = value) }
    }
    Toggle("Typing indicators", null, forced.typing, locked) { value ->
        Store.settings { it.copy(typing = value) }
    }
    Note("Link previews are never generated, so links make no network requests.")
    Section("Disappearing messages")
    Choice(
        "Default timer for new chats",
        timers,
        forced.defaultTimer,
        locked
    ) { seconds ->
        Store.settings { it.copy(defaultTimer = seconds) }
    }
    Section("Keyboard")
    Toggle(
        "Incognito keyboard",
        "Ask the keyboard not to learn from what you type",
        forced.incognitoKeyboard,
        locked
    ) { value -> Store.settings { it.copy(incognitoKeyboard = value) } }
}

@Composable
private fun SecuritySettings(settings: Settings, activity: Activity) {
    var wiping by remember { mutableStateOf(false) }
    val available = secure(activity)
    val forced = settings.effective
    val locked = settings.lockdown

    LockdownToggle(settings, activity)
    Toggle(
        "Screen lock",
        if (available) "Unlock with fingerprint or PIN" else "Set a device PIN first",
        forced.lock,
        locked
    ) { value ->
        if (value && !available) return@Toggle
        authenticate(activity, "Change screen lock") {
            Store.settings { it.copy(lock = value) }
        }
    }
    if (forced.lock) {
        Choice("Lock after", lockTimeouts, forced.lockTimeout, locked) { seconds ->
            Store.settings { it.copy(lockTimeout = seconds) }
        }
    }
    Toggle(
        "Screen security",
        "Block screenshots and hide in recents. Applies after restart",
        forced.secureScreen,
        locked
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
        "Off shows their photos and videos only as files",
        settings.effective.strangerMedia,
        settings.lockdown
    ) { value -> Store.settings { it.copy(strangerMedia = value) } }
    Note("Media arrives with the message, so opening it makes no network request.")
}

@Composable
private fun BlockedSettings(settings: Settings) {
    if (settings.blocked.isEmpty()) {
        Note(
            "No one is blocked. Blocked contacts can't reach you."
        )
    }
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
    Section("Tor bridge")
    BridgeSettings(settings, activity)
    Section("Server")
    ServerSettings(settings.server) { restart(activity) }
    Section("Background")
    Toggle(
        "Stay connected",
        "Get messages while the app is closed",
        settings.background
    ) { value ->
        Store.settings { it.copy(background = value) }
        if (value) exemptFromDoze(activity, force = true)
        if (!value) activity.stopService(Intent(activity, SyncService::class.java))
    }
    Section("Cover traffic")
    Note(
        "Padded dummy uploads make your sending harder to time for network " +
            "observers. The server can still tell them apart."
    )
    Options(Cover.entries, settings.effective.cover, settings.lockdown, {
        it.label
    }) { option ->
        Store.settings { it.copy(cover = option) }
    }
}

@Composable
private fun BridgeSettings(settings: Settings, activity: Activity) {
    var line by rememberSaveable { mutableStateOf(settings.bridgeLine) }
    var renewing by rememberSaveable { mutableStateOf(false) }
    val started = remember { settings.bridgeLine }
    val own = bridgeLines(settings.bridgeLine.lines()).isNotEmpty()
    ListItem(
        headlineContent = { Text(if (own) "Your own bridge" else "WebTunnel") },
        supportingContent = {
            Text("${settings.bridges.size} private bridges from the Tor Project")
        },
        trailingContent = {
            TextButton({ renewing = true }) { Text("Get new bridges") }
        }
    )
    if (renewing) BridgeDialog { renewing = false }
    Section("Use my own bridge")
    OutlinedTextField(
        line,
        {
            line = it
            Store.settings { settings -> settings.copy(bridgeLine = it) }
        },
        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        label = { Text("obfs4 or webtunnel bridge lines") },
        isError = line.isNotBlank() && bridgeLines(line.lines()).isEmpty(),
        minLines = 2
    )
    if (started != settings.bridgeLine) {
        Button(
            { restart(activity) },
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
        ) { Text("Reconnect now") }
    }
}

@Composable
fun ServerSettings(server: Server, restart: () -> Unit) {
    val activity = LocalActivity.current ?: return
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
        ScanDialog({ scanning = false }) { candidate = Server.parse(it) }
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
                    authenticate(activity, "Switch server") {
                        Sync.switchServer(next)
                        restart()
                    }
                }) { Text("Switch") }
            },
            dismissButton = { TextButton({ candidate = null }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun <T> Options(
    options: List<T>,
    selected: T,
    locked: Boolean,
    label: (T) -> String,
    choose: (T) -> Unit
) {
    options.forEach { option ->
        ListItem(
            leadingContent = { RadioButton(option == selected, null, enabled = !locked) },
            headlineContent = { Text(label(option)) },
            modifier = Modifier.clickable(enabled = !locked) { choose(option) }
        )
    }
    if (locked) Note(LOCKED)
}

@Composable
private fun LockdownToggle(settings: Settings, activity: Activity) {
    var confirming by remember { mutableStateOf(false) }

    fun ask() {
        if (!settings.lockdown) return run { confirming = true }
        prompt(activity, "Turn off Lockdown Mode") { confirming = true }
    }
    var refused by remember { mutableStateOf(false) }

    Surface(
        Modifier.fillMaxWidth().padding(16.dp),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        ListItem(
            leadingContent = { Icon(painterResource(R.drawable.ic_lock), null) },
            headlineContent = { Text("Lockdown Mode") },
            supportingContent = {
                Text(
                    if (settings.lockdown) {
                        "On. Turn off to use media, links and linking again"
                    } else {
                        "Extreme protection for targeted attacks"
                    }
                )
            },
            trailingContent = { Switch(settings.lockdown, { ask() }) },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.clickable { ask() }
        )
    }

    if (refused) {
        AlertDialog(
            onDismissRequest = { refused = false },
            title = { Text("Set a device PIN first") },
            text = { Text("Lockdown Mode locks Chat with your device PIN or password.") },
            confirmButton = { TextButton({ refused = false }) { Text("OK") } }
        )
    }
    if (!confirming) return
    if (settings.lockdown) {
        return Confirm(
            "Turn off Lockdown Mode?",
            "Media, links, device linking and your own privacy choices come back. " +
                "Chat restarts.",
            "Turn off",
            { confirming = false }
        ) {
            Store.settings { it.copy(lockdown = false) }
            restart(activity)
        }
    }
    if (!secure(activity)) {
        confirming = false
        refused = true
        return
    }
    Confirm(
        "Turn on Lockdown Mode?",
        "For people who may be personally targeted. Chat then:\n\n" +
            "• Shows photos, videos and voice messages only as files\n" +
            "• Doesn't open locations or links\n" +
            "• Sends no read receipts or typing indicators\n" +
            "• Hides names and messages in notifications\n" +
            "• Locks immediately, blocks screenshots, uses an incognito keyboard\n" +
            "• Always sends cover traffic\n" +
            "• Makes new chats disappear after 1 week or longer\n" +
            "• Blocks linking devices and restoring backups\n" +
            "• Turns off voice and video calls\n\n" +
            "Chat restarts.",
        "Turn on",
        { confirming = false }
    ) {
        Store.settings { it.copy(lockdown = true) }
        restart(activity)
    }
}
