package org.nacre.authenticator

import android.content.ComponentName
import android.credentials.CredentialManager
import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.hardware.biometrics.BiometricPrompt.AuthenticationResult
import android.hardware.biometrics.BiometricPrompt.CryptoObject
import android.net.Uri
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.provider.Settings
import android.view.WindowManager
import android.view.autofill.AutofillManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.nacre.core.NacreTheme

enum class Page { Entries, Details, Edit, Add, Scan }

enum class Tab(val label: String, val icon: Int, val includes: (Entry) -> Boolean) {
    Codes("Codes", R.drawable.ic_codes, { it.otp != null }),
    Passwords("Passwords", R.drawable.ic_key, { entry ->
        entry.passkey != null || listOf(entry.password, entry.url, entry.notes)
            .any(String::isNotBlank)
    })
}

enum class Pick { Aegis, KeePass, KeyFile, Export }

private const val CLIPBOARD_SECONDS = 30L
private const val CLIP_MARKER = "org.nacre.authenticator.clip"
private const val INVALIDATED = "The screen lock was removed or changed, so Android " +
    "destroyed the vault key and the vault cannot be decrypted anymore. " +
    "Clear the app data and import your latest KeePass export."
const val BACKUP_ADVICE = "Your vault is bound to this device's screen lock. " +
    "Removing the screen lock destroys it permanently. Export a KeePass backup regularly."

var backgroundBusy by mutableStateOf(false)
    private set

suspend fun <T> inBackground(block: () -> T): Result<T> {
    backgroundBusy = true
    return withContext(Dispatchers.Default) {
        try {
            runCatching(block)
        } finally {
            backgroundBusy = false
        }
    }
}

object Picker {
    val results = mutableStateMapOf<Pick, Uri>()
    private var waiting: Pick? = null
    private var open: ActivityResultLauncher<Array<String>>? = null
    private var create: ActivityResultLauncher<String>? = null

    fun register(activity: ComponentActivity) {
        open = activity.registerForActivityResult(OpenDocument(), ::deliver)
        val contract = CreateDocument("application/octet-stream")
        create = activity.registerForActivityResult(contract, ::deliver)
    }

    fun launch(pick: Pick) {
        if (backgroundBusy && pick != Pick.KeyFile) return
        waiting = pick
        if (pick == Pick.Export) {
            create?.launch("authenticator.kdbx")
        } else {
            open?.launch(arrayOf("*/*"))
        }
    }

    private fun deliver(uri: Uri?) {
        val pick = waiting ?: return
        waiting = null
        uri?.let { results[pick] = it }
    }
}

class MainActivity : ComponentActivity() {
    private var authenticating = false
    private var lockMessage by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.isNavigationBarContrastEnforced = false
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        Picker.register(this)
        receive(intent)
        setContent {
            NacreTheme {
                val vault by Store.vault.collectAsState()
                if (vault == null) {
                    LockScreen(lockMessage, ::authenticate)
                } else {
                    AuthenticatorApp()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    private fun receive(intent: Intent) {
        val link = intent.dataString ?: return
        if (isHybridLink(link)) Hybrid.pending.value = link
    }

    override fun onStart() {
        super.onStart()
        if (Store.vault.value == null) authenticate()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) Store.lock()
    }

    private fun authenticate() {
        if (authenticating) return
        lockMessage = ""
        authenticating = true
        unlockVault { error ->
            authenticating = false
            lockMessage = error.orEmpty()
        }
    }
}

fun Activity.unlockVault(onResult: (error: String?) -> Unit) {
    val cipher = try {
        Store.unlockCipher()
    } catch (error: Exception) {
        return onResult(unlockError(error))
    }

    val callback = object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: AuthenticationResult) {
            val authorized = result.cryptoObject?.cipher
                ?: return onResult("The vault could not be opened.")
            val error = runCatching { Store.unlock(authorized) }.exceptionOrNull()
            onResult(error?.let(::unlockError))
        }

        override fun onAuthenticationError(code: Int, message: CharSequence) =
            onResult(message.toString())
    }
    BiometricPrompt.Builder(this)
        .setTitle("Unlock Authenticator")
        .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
        .build()
        .authenticate(CryptoObject(cipher), CancellationSignal(), mainExecutor, callback)
}

private fun unlockError(error: Throwable) = when (error) {
    is KeyPermanentlyInvalidatedException -> INVALIDATED
    is MissingVaultKeyException -> "The vault key is missing, so the vault cannot be " +
        "opened. Your data was left untouched."
    is IOException -> "The vault could not be read. Please try again."
    else -> "The vault could not be opened."
}

@Composable
fun LockScreen(message: String, onUnlock: () -> Unit) {
    Page("Authenticator") {
        Column(
            Modifier.fillMaxSize().padding(24.dp),
            Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            Alignment.CenterHorizontally
        ) {
            Text(message, color = MaterialTheme.colorScheme.outline)
            Button(onUnlock) { Text("Unlock") }
        }
    }
}

@Composable
fun AuthenticatorApp() {
    val vault by Store.vault.collectAsState()
    val entries = vault?.entries.orEmpty()
    var page by rememberSaveable { mutableStateOf(Page.Entries) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var tab by rememberSaveable { mutableStateOf(Tab.Codes) }
    val entry = entries.firstOrNull { it.id == selected }
    val done = { page = Page.Entries }
    val back = {
        page = if (page == Page.Scan && tab == Tab.Codes) Page.Add else Page.Entries
    }
    BackHandler(page != Page.Entries, back)
    val passkeyLink by Hybrid.pending.collectAsState()
    passkeyLink?.let { link ->
        return key(link) { HybridScreen(link) { Hybrid.pending.value = null } }
    }

    fun open(target: Page, id: String? = null) {
        selected = id
        page = target
    }

    when {
        page == Page.Add -> AddScreen(
            done,
            onScan = { page = Page.Scan },
            onNew = { open(Page.Edit) }
        )
        page == Page.Scan -> ScanScreen(back, done) {
            page = Page.Entries
            Hybrid.pending.value = it
        }
        page == Page.Edit -> EditScreen(entry ?: remember { Entry() }, done)
        page == Page.Details && entry != null -> DetailsScreen(entry, done) {
            open(Page.Edit, entry.id)
        }
        else -> EntriesScreen(
            tab,
            entries.filter(tab.includes),
            onTab = { tab = it },
            onAdd = { if (tab == Tab.Codes) page = Page.Add else open(Page.Edit) },
            onScan = { page = Page.Scan },
            onOpen = { open(Page.Details, it.id) }
        )
    }

    Transfers(entries)
    Notices()
}

@Composable
fun Notices() {
    val context = LocalContext.current
    val error by Store.error.collectAsState()
    val created by Store.created.collectAsState()

    LaunchedEffect(error) {
        val message = error ?: return@LaunchedEffect
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        Store.error.value = null
    }

    if (!created) return
    AlertDialog(
        onDismissRequest = { Store.created.value = false },
        title = { Text("Keep a backup") },
        text = { Text(BACKUP_ADVICE) },
        confirmButton = { TextButton({ Store.created.value = false }) { Text("OK") } }
    )
}

@Composable
fun EntriesScreen(
    tab: Tab,
    entries: List<Entry>,
    onTab: (Tab) -> Unit,
    onAdd: () -> Unit,
    onScan: () -> Unit,
    onOpen: (Entry) -> Unit
) = Scaffold(
    bottomBar = {
        NavigationBar {
            Tab.entries.forEach {
                NavigationBarItem(
                    selected = tab == it,
                    onClick = { onTab(it) },
                    icon = { Icon(painterResource(it.icon), null) },
                    label = { Text(it.label) }
                )
            }
        }
    }
) { padding ->
    Box(Modifier.padding(padding).consumeWindowInsets(padding)) {
        EntryList(tab, entries, onAdd, onScan, onOpen)
    }
}

@Composable
private fun EntryList(
    tab: Tab,
    entries: List<Entry>,
    onAdd: () -> Unit,
    onScan: () -> Unit,
    onOpen: (Entry) -> Unit
) {
    val seconds = rememberSeconds()
    var query by rememberSaveable(tab) { mutableStateOf("") }
    val shown = entries.filter { it.matches(query) }

    Page(tab.label, actions = {
        val idle = entries.isNotEmpty() && !backgroundBusy
        TextButton({ Picker.launch(Pick.Export) }, enabled = idle) {
            Text("Export")
        }
        val context = LocalContext.current
        TextButton({ clearCopied(context).also { Store.lock() } }) { Text("Lock") }
        if (tab == Tab.Passwords) TextButton(onScan) { Text("Scan") }
        IconButton(onClick = onAdd) { Icon(painterResource(R.drawable.ic_add), "Add") }
    }) {
        OutlinedTextField(
            query,
            { query = it },
            Modifier.fillMaxWidth().padding(16.dp, 0.dp),
            label = { Text("Search") },
            singleLine = true
        )
        if (tab == Tab.Passwords) ProviderSettings()
        if (shown.isEmpty()) {
            Box(Modifier.fillMaxSize(), Alignment.Center) {
                Text("No entries", color = MaterialTheme.colorScheme.outline)
            }
            return@Page
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(shown, key = { it.id }) { entry ->
                if (tab == Tab.Codes) {
                    EntryRow(entry, seconds) { onOpen(entry) }
                } else {
                    PasswordRow(entry) { onOpen(entry) }
                }
                HorizontalDivider(Modifier.padding(horizontal = 24.dp))
            }
        }
    }
}

@Composable
fun ProviderSettings() {
    val context = LocalContext.current
    val autofill = context.getSystemService(AutofillManager::class.java)
    val credentials = context.getSystemService(CredentialManager::class.java)
    val provider = ComponentName(context, PasskeyProviderService::class.java)
    val uri = Uri.fromParts("package", context.packageName, null)
    Row(Modifier.padding(horizontal = 16.dp)) {
        if (!autofill.hasEnabledAutofillServices()) {
            val action = Settings.ACTION_REQUEST_SET_AUTOFILL_SERVICE
            TextButton({ context.startActivity(Intent(action, uri)) }) {
                Text("Enable autofill")
            }
        }
        if (!credentials.isEnabledCredentialProviderService(provider)) {
            TextButton({
                context.startActivity(Intent(Settings.ACTION_CREDENTIAL_PROVIDER, uri))
            }) { Text("Enable passkeys") }
        }
    }
}

@Composable
fun PasswordRow(entry: Entry, onClick: () -> Unit) {
    val context = LocalContext.current
    Row(
        Modifier.fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(24.dp, 8.dp, 8.dp, 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            val badge = if (entry.passkey != null) " · Passkey" else ""
            Text(entry.label + badge, style = MaterialTheme.typography.titleMedium)
            val place = hostOf(entry.url) ?: entry.group
            val subtitle = listOf(entry.username, place).filter { it.isNotBlank() }
            if (subtitle.isNotEmpty()) {
                val color = MaterialTheme.colorScheme.outline
                Text(subtitle.joinToString(" · "), color = color)
            }
        }
        if (entry.username.isNotEmpty()) {
            IconButton({ copy(context, "Username", entry.username) }) {
                Icon(painterResource(R.drawable.ic_person), "Copy username")
            }
        }
        if (entry.password.isNotEmpty()) {
            IconButton({ copy(context, "Password", entry.password) }) {
                Icon(painterResource(R.drawable.ic_key), "Copy password")
            }
        }
    }
}

@Composable
fun EntryRow(entry: Entry, seconds: Long?, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(24.dp, 12.dp)) {
        Text(entry.label, style = MaterialTheme.typography.titleMedium)
        val subtitle = listOf(entry.username, entry.group).filter { it.isNotBlank() }
        if (subtitle.isNotEmpty()) {
            Text(subtitle.joinToString(" · "), color = MaterialTheme.colorScheme.outline)
        }
        val token = entry.otp ?: return@Column
        seconds?.let { CodeRow(entry, token, it) }
    }
}

@Composable
fun CodeRow(entry: Entry, token: Token, seconds: Long) {
    val context = LocalContext.current
    val code = token.code(seconds)

    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            code.chunked((code.length + 1) / 2).joinToString(" "),
            Modifier.weight(1f).clickable { copy(context, "Code", code) },
            fontSize = 36.sp,
            fontWeight = FontWeight.Light,
            fontFamily = FontFamily.Monospace
        )

        if (token.counterBased) {
            IconButton(onClick = { Store.next(entry) }) {
                Icon(painterResource(R.drawable.ic_rotate), "Next code")
            }
            return@Row
        }
        CircularProgressIndicator(
            progress = { 1 - (seconds % token.period).toFloat() / token.period },
            modifier = Modifier.size(28.dp),
            trackColor = MaterialTheme.colorScheme.surfaceVariant
        )
    }
}

@Composable
fun ExportDialog(uri: Uri, entries: List<Entry>, onDone: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val saved = Store.vault.collectAsState().value?.keePassPassword.orEmpty()
    val password = remember { TextFieldState(saved) }
    var job by remember { mutableStateOf<Job?>(null) }

    fun export(secret: String) = scope.launch {
        val encrypted = inBackground {
            val output = ByteArrayOutputStream()
            KeePass.export(entries, secret, output)
            output.toByteArray()
        }
        val result = encrypted.mapCatching { bytes ->
            context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(bytes) }
        }
        if (result.isSuccess) Store.setKeePassPassword(secret)
        val message = if (result.isSuccess) "Exported ${entries.size}" else "Failed"
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        onDone()
    }

    job?.let { running ->
        return BusyDialog("Encrypting…") { running.cancel().also { onDone() } }
    }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Export KeePass database") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedSecureTextField(password, label = { Text("KeePass password") })
                Text(BACKUP_ADVICE, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(
                { job = export(password.text.toString()) },
                enabled = password.text.isNotEmpty()
            ) { Text("Export") }
        },
        dismissButton = { TextButton(onDone) { Text("Cancel") } }
    )
}

@Composable
fun BusyDialog(message: String, onCancel: () -> Unit) = AlertDialog(
    onDismissRequest = {},
    confirmButton = {},
    dismissButton = { TextButton(onCancel) { Text("Cancel") } },
    text = { Busy(message) }
)

@Composable
fun Busy(message: String) = Row(
    horizontalArrangement = Arrangement.spacedBy(16.dp),
    verticalAlignment = Alignment.CenterVertically
) {
    CircularProgressIndicator(Modifier.size(28.dp))
    Text(message)
}

@Composable
fun rememberSeconds(): Long {
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            delay(1000 - value % 1000)
        }
    }
    return now / 1000
}

@Composable
fun Page(
    title: String,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable () -> Unit
) {
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding()) {
            Row(
                Modifier.padding(8.dp).fillMaxWidth(),
                Arrangement.spacedBy(8.dp),
                Alignment.CenterVertically
            ) {
                onBack?.let {
                    IconButton(onClick = it) {
                        Icon(painterResource(R.drawable.ic_back), "Back")
                    }
                }
                val inset = if (onBack == null) 16.dp else 0.dp
                Text(
                    title,
                    Modifier.weight(1f).padding(start = inset),
                    style = MaterialTheme.typography.titleLarge
                )
                actions()
            }
            content()
        }
    }
}

private val clipboardTimer = Handler(Looper.getMainLooper())

fun copy(context: Context, label: String, text: String) {
    val clip = ClipData.newPlainText(label, text)
    clip.description.extras = PersistableBundle().apply {
        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        putBoolean(CLIP_MARKER, true)
    }
    clipboard(context).setPrimaryClip(clip)
    clipboardTimer.removeCallbacksAndMessages(null)
    val appContext = context.applicationContext
    clipboardTimer.postDelayed({ clearCopied(appContext) }, CLIPBOARD_SECONDS * 1000)
    Toast.makeText(context, "$label copied", Toast.LENGTH_SHORT).show()
}

fun clearCopied(context: Context) {
    val clipboard = clipboard(context)
    val description = clipboard.primaryClipDescription
    val ours = description?.extras?.getBoolean(CLIP_MARKER) ?: false
    if (ours) clipboard.clearPrimaryClip()
    clipboardTimer.removeCallbacksAndMessages(null)
}

private fun clipboard(context: Context) =
    context.applicationContext.getSystemService(ClipboardManager::class.java)
