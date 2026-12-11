package org.nacre.chat

import android.graphics.BitmapFactory
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val UNREACHABLE = "Couldn't reach the Tor Project. Try again."

@Composable
fun BridgeScreen() {
    val context = LocalContext.current
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
        Illustration(
            R.drawable.ic_lock,
            "Connect privately",
            "Chat reaches Tor through private WebTunnel bridges from the Tor " +
                "Project, so your provider can't easily see you use Tor.",
            96.dp
        )
        BridgeStep { lines ->
            Store.settings { it.copy(bridges = lines) }
            Tor.start(context)
        }
    }
}

@Composable
fun BridgeDialog(dismiss: () -> Unit) {
    val activity = LocalActivity.current ?: return
    Dialog(dismiss) {
        Surface(shape = RoundedCornerShape(28.dp)) {
            Column(Modifier.padding(top = 24.dp)) {
                Text(
                    "Get new bridges",
                    Modifier.padding(horizontal = 24.dp),
                    style = MaterialTheme.typography.headlineSmall
                )
                BridgeStep { lines ->
                    Store.settings { it.copy(bridges = lines) }
                    restart(activity)
                }
            }
        }
    }
}

@Composable
private fun BridgeStep(done: (List<String>) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var attempt by remember { mutableIntStateOf(0) }
    var challenge by remember { mutableStateOf<Challenge?>(null) }
    var solution by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val image = remember(challenge) {
        challenge?.image?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            ?.asImageBitmap()
    }

    LaunchedEffect(attempt) {
        challenge = null
        val fetched = withContext(Dispatchers.IO) { runCatching { Moat.fetch(context) } }
        challenge = fetched.getOrNull()
        if (fetched.isFailure) message = UNREACHABLE
    }

    fun submit() {
        val current = challenge ?: return
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { Moat.check(context, current, solution.trim()) }
            }
            busy = false
            val lines = result.getOrNull().orEmpty()
            if (lines.isNotEmpty()) return@launch done(lines)
            val wrong = "That wasn't right. Try this one."
            message = if (result.isSuccess) wrong else UNREACHABLE
            solution = ""
            attempt++
        }
    }

    Column(
        Modifier.fillMaxWidth().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text("Type the characters in the picture to get your bridges.")
        Box(
            Modifier.fillMaxWidth().height(120.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            if (image == null) return@Box CircularProgressIndicator()
            Image(
                image,
                "CAPTCHA",
                Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit
            )
        }
        OutlinedTextField(
            solution,
            {
                solution = it
                message = null
            },
            Modifier.fillMaxWidth(),
            label = { Text("Characters") },
            singleLine = true,
            isError = message != null,
            supportingText = message?.let { { Text(it) } },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions { submit() }
        )
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
        ) {
            TextButton({ attempt++ }, enabled = !busy) { Text("New picture") }
            Button(
                ::submit,
                enabled = challenge != null && solution.isNotBlank() && !busy
            ) { Text("Get bridges") }
        }
    }
}
