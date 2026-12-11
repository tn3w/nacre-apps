package org.nacre.chat

import androidx.core.content.edit
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import org.nacre.core.NacreTheme

enum class Screen {
    Chats,
    NewChat,
    Connect,
    Devices,
    Settings
    ;

    companion object {
        fun named(name: String?) = entries.find { it.name == name }
    }
}

private const val TOKEN = "token"

private fun launchToken(context: Context): String {
    val preferences = context.getSharedPreferences("launch", Context.MODE_PRIVATE)
    preferences.getString(TOKEN, null)?.let { return it }
    val token =
        java.util.UUID
            .randomUUID()
            .toString()
    preferences.edit { putString(TOKEN, token) }
    return token
}

fun ownIntent(context: Context): Intent =
    Intent(context, MainActivity::class.java).putExtra(TOKEN, launchToken(context))

sealed interface Shared {
    data class Text(val text: String) : Shared

    data class File(val uri: Uri) : Shared
}

class MainActivity : ComponentActivity() {
    private val screen = mutableStateOf(Screen.Chats)
    private val chat = mutableStateOf<String?>(null)
    private val shared = mutableStateOf<Shared?>(null)
    private val invite = mutableStateOf<Invite?>(null)
    private val locked = mutableStateOf(Store.settings.value.effective.lock)
    private var hiddenAt = Long.MAX_VALUE
    private val debuggable
        get() = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.isNavigationBarContrastEnforced = false
        if (Store.settings.value.effective.secureScreen && !debuggable) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        Screen.named(savedInstanceState?.getString("screen"))?.let { screen.value = it }
        chat.value = savedInstanceState?.getString("chat")
        if (savedInstanceState == null) handle(intent)

        setContent {
            NacreTheme {
                Preferences {
                    Surface {
                        val settings by Store.settings.collectAsState()
                        if (locked.value) {
                            LockScreen(::unlock)
                        } else if (settings.torBridges.isEmpty()) {
                            BridgeScreen()
                        } else {
                            WithVoiceBar { ChatApp() }
                        }
                    }
                }
            }
        }

        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(permission), 0)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onStart() {
        super.onStart()
        val settings = Store.settings.value.effective
        val away = SystemClock.elapsedRealtime() - hiddenAt
        if (settings.lock && away >= settings.lockTimeout * 1000L) locked.value = true
        Sync.foreground = true
        if (Store.settings.value.background) {
            window.decorView.postDelayed({ exemptFromDoze(this) }, 1_000)
            startForegroundService(Intent(this, SyncService::class.java))
        } else {
            Sync.start(this)
        }
    }

    override fun onStop() {
        super.onStop()
        Sync.foreground = false
        Store.cleanCache()
        if (!Store.settings.value.background) Sync.stop()
        if (isChangingConfigurations) return
        hiddenAt = SystemClock.elapsedRealtime()
        val settings = Store.settings.value.effective
        if (settings.lock && settings.lockTimeout == 0) locked.value = true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("screen", screen.value.name)
        outState.putString("chat", chat.value)
    }

    private fun handle(intent: Intent) {
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val own = intent.getStringExtra(TOKEN) == launchToken(this)
        if (own || debuggable) {
            Screen.named(intent.getStringExtra("tab"))?.let {
                screen.value = it
                chat.value = null
            }
            if (intent.getStringExtra("tab") == "Thread") {
                chat.value = Store.messages.value.maxByOrNull { it.at }?.chat
            }
        }
        if (own) intent.getStringExtra("chat")?.let { chat.value = it }
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val parsed = intent.dataString?.let(Links::parseInvite)
                val known = parsed?.let { Store.contact(it.mailbox) }
                if (known != null && known.identity == parsed.identity) {
                    chat.value = known.mailbox
                } else {
                    invite.value = parsed
                    chat.value = null
                }
            }

            Intent.ACTION_SEND -> {
                val stream =
                    intent.getParcelableExtra(
                        Intent.EXTRA_STREAM,
                        Uri::class.java
                    )
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                shared.value = stream?.let(Shared::File) ?: text?.let(Shared::Text)
                chat.value = null
                screen.value = Screen.Chats
            }
        }
    }

    private fun unlock() = prompt(this, "Unlock Chat") { locked.value = false }

    @Composable
    private fun ChatApp() {
        val home = { screen.value = Screen.Chats }
        val navigate = { next: Screen -> screen.value = next }
        val open = { key: String ->
            shared.value?.let { share(it, key) }
            shared.value = null
            screen.value = Screen.Chats
            chat.value = key
        }
        invite.value?.let { pending ->
            InviteDialog(pending, { invite.value = null }) {
                invite.value = null
                open(it)
            }
        }
        if (Store.unlinked.collectAsState().value) Unlinked()
        if (chat.value != null) BackHandler { chat.value = null }
        if (screen.value != Screen.Chats) BackHandler(onBack = home)
        AnimatedContent(
            chat.value to screen.value,
            transitionSpec = { slide(depth(targetState) >= depth(initialState)) }
        ) { (opened, current) ->
            if (opened != null) {
                return@AnimatedContent ThreadScreen(opened, { chat.value = null }, open)
            }
            when (current) {
                Screen.Chats -> ChatsScreen(shared.value != null, open, navigate)
                Screen.NewChat -> NewChatScreen(home, navigate, open)
                Screen.Connect -> ConnectScreen(home, open)
                Screen.Devices -> DevicesScreen(home)
                Screen.Settings -> SettingsScreen(this@MainActivity, home)
            }
        }
    }

    @Composable
    private fun DevicesScreen(back: () -> Unit) = Column(Modifier.fillMaxSize()) {
        TopBar("Linked devices", back)
        Column(
            Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding()
        ) {
            DevicesSettings(this@MainActivity)
        }
    }

    @Composable
    private fun Unlinked() = AlertDialog(
        onDismissRequest = {},
        title = { Text("Device unlinked") },
        text = {
            Text(
                "Your primary device unlinked this one. It can no longer send or receive."
            )
        },
        confirmButton = {
            TextButton({ Store.wipe(this) }) { Text("Erase data") }
        }
    )

    private fun share(item: Shared, chat: String) {
        when (item) {
            is Shared.Text -> {
                Sync.sendText(chat, item.text)
            }

            is Shared.File -> {
                sendAttachment(this, item.uri) {
                    Sync.sendText(chat, "", attachment = it)
                }
            }
        }
    }
}

private fun depth(state: Pair<String?, Screen>) = when {
    state.first != null -> 2
    state.second != Screen.Chats -> 1
    else -> 0
}

private fun slide(forward: Boolean): ContentTransform {
    val direction = if (forward) 1 else -1
    val enter = slideInHorizontally { it / 4 * direction } + fadeIn(tween(220))
    val exit = slideOutHorizontally { -it / 4 * direction } + fadeOut(tween(160))
    return enter togetherWith exit
}

@Composable
private fun WithVoiceBar(content: @Composable () -> Unit) {
    val playback by VoicePlayer.state.collectAsState()
    Column(Modifier.fillMaxSize()) {
        VoiceBar(Modifier.statusBarsPadding())
        val insets = if (playback != null) WindowInsets.statusBars else WindowInsets(0)
        Box(Modifier.weight(1f).consumeWindowInsets(insets)) { content() }
    }
}

@Composable
fun LockScreen(unlock: () -> Unit) {
    LaunchedEffect(Unit) { unlock() }
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(painterResource(R.drawable.ic_key), null, Modifier.size(48.dp))
        Text("Chat is locked", style = MaterialTheme.typography.titleLarge)
        Button(onClick = unlock) { Text("Unlock") }
    }
}
