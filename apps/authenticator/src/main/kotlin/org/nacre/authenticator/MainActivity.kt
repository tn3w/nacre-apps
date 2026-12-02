package org.nacre.authenticator

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.os.PersistableBundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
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
import kotlinx.coroutines.delay
import org.nacre.core.NacreTheme

enum class Page { Codes, Add, Scan }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.isNavigationBarContrastEnforced = false
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent { NacreTheme { AuthenticatorApp() } }
    }
}

@Composable
fun AuthenticatorApp() {
    var page by rememberSaveable { mutableStateOf(Page.Codes) }
    val done = { page = Page.Codes }
    BackHandler(page == Page.Add, done)
    BackHandler(page == Page.Scan) { page = Page.Add }

    when (page) {
        Page.Codes -> CodesScreen { page = Page.Add }
        Page.Add -> AddScreen(done, onScan = { page = Page.Scan })
        Page.Scan -> ScanScreen(onBack = { page = Page.Add }, onDone = done)
    }
}

@Composable
fun CodesScreen(onAdd: () -> Unit) {
    val tokens by Store.tokens.collectAsState()
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            delay(1000 - value % 1000)
        }
    }
    var deleting by remember { mutableStateOf<Token?>(null) }

    Page("Authenticator", actions = {
        IconButton(onClick = onAdd) { Icon(painterResource(R.drawable.ic_add), "Add") }
    }) {
        if (tokens.isEmpty()) {
            Box(Modifier.fillMaxSize(), Alignment.Center) {
                Text("No codes yet", color = MaterialTheme.colorScheme.outline)
            }
            return@Page
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(tokens, key = { it.uri() }) { token ->
                CodeRow(token, now / 1000) { deleting = token }
                HorizontalDivider(Modifier.padding(horizontal = 24.dp))
            }
        }
    }

    deleting?.let { token ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete ${token.label}?") },
            text = { Text("You may lose access to this account.") },
            confirmButton = {
                TextButton(onClick = { Store.remove(token).also { deleting = null } }) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) { Text("Cancel") }
            }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun CodeRow(token: Token, seconds: Long, onDelete: () -> Unit) {
    val context = LocalContext.current
    val code = token.code(seconds)

    Row(
        Modifier.fillMaxWidth()
            .combinedClickable(onLongClick = onDelete) { copy(context, code) }
            .padding(24.dp, 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                token.label.ifEmpty { "Unnamed" },
                color = MaterialTheme.colorScheme.outline,
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                code.chunked((code.length + 1) / 2).joinToString(" "),
                fontSize = 36.sp,
                fontWeight = FontWeight.Light,
                fontFamily = FontFamily.Monospace
            )
        }

        if (token.counterBased) {
            IconButton(onClick = { Store.next(token) }) {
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

fun copy(context: Context, code: String) {
    val clip = ClipData.newPlainText("Code", code)
    clip.description.extras = PersistableBundle().apply {
        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
    }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    Toast.makeText(context, "Code copied", Toast.LENGTH_SHORT).show()
}
