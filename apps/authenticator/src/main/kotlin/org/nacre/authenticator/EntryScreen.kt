package org.nacre.authenticator

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable
fun DetailsScreen(entry: Entry, onBack: () -> Unit, onEdit: () -> Unit) {
    var revealed by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }

    Page(entry.label, onBack, actions = {
        TextButton(onEdit) { Text("Edit") }
        TextButton({ deleting = true }) { Text("Delete") }
    }) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(24.dp, 8.dp),
            Arrangement.spacedBy(16.dp)
        ) {
            Detail("Username", entry.username)
            val shown = if (revealed) entry.password else "••••••••"
            Detail("Password", entry.password, shown) {
                RevealButton(revealed) { revealed = !revealed }
            }
            Detail("URL", entry.url)
            Detail("Group", entry.group)
            Detail("Passkey for", entry.passkey?.rpId.orEmpty())
            Detail("Notes", entry.notes)
            entry.otp?.let { CodeRow(entry, it, rememberSeconds()) }
        }
    }

    if (deleting) {
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text("Delete ${entry.label}?") },
            text = { Text("You may lose access to this account.") },
            confirmButton = {
                TextButton({ Store.remove(entry).also { onBack() } }) { Text("Delete") }
            },
            dismissButton = { TextButton({ deleting = false }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun Detail(
    label: String,
    value: String,
    shown: String = value,
    actions: @Composable () -> Unit = {}
) {
    if (value.isEmpty()) return
    val context = LocalContext.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, color = MaterialTheme.colorScheme.outline)
            val font = if (label == "Password") FontFamily.Monospace else null
            Text(shown, fontFamily = font)
        }
        actions()
        TextButton({ copy(context, label, value) }) { Text("Copy") }
    }
}

@Composable
private fun RevealButton(revealed: Boolean, onToggle: () -> Unit) =
    TextButton(onToggle) { Text(if (revealed) "Hide" else "Show") }

@Composable
fun EditScreen(entry: Entry, onDone: () -> Unit) {
    var title by remember { mutableStateOf(entry.title) }
    var username by remember { mutableStateOf(entry.username) }
    var password by remember { mutableStateOf(entry.password) }
    var url by remember { mutableStateOf(entry.url) }
    var notes by remember { mutableStateOf(entry.notes) }
    var group by remember { mutableStateOf(entry.group) }
    var otp by remember { mutableStateOf(entry.otp?.uri().orEmpty()) }
    var revealed by remember { mutableStateOf(false) }
    var generating by remember { mutableStateOf(false) }
    val token = parseUri(otp)
    val valid = otp.isBlank() || token != null

    fun save() {
        Store.put(entry.copy(
            title = title, username = username, password = password,
            url = url, notes = notes, group = group, otp = token
        ))
        onDone()
    }

    Page(if (entry.title.isEmpty()) "New entry" else "Edit", onDone, actions = {
        TextButton(::save, enabled = valid) { Text("Save") }
    }) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(24.dp, 8.dp),
            Arrangement.spacedBy(16.dp)
        ) {
            Field("Title", title) { title = it }
            Field("Username", username) { username = it }
            OutlinedTextField(
                password,
                { password = it },
                Modifier.fillMaxWidth(),
                label = { Text("Password") },
                singleLine = true,
                visualTransformation = if (revealed) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                trailingIcon = { RevealButton(revealed) { revealed = !revealed } }
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton({
                    password = generatePassword(20, CHARACTER_CLASSES.keys)
                    revealed = true
                }, Modifier.weight(1f)) { Text("Generate password") }
                TextButton({ generating = true }) { Text("Options") }
            }
            Field("URL", url, KeyboardType.Uri) { url = it }
            Field("Group", group) { group = it }
            OutlinedTextField(notes, { notes = it }, Modifier.fillMaxWidth(), label = {
                Text("Notes")
            })
            OutlinedTextField(
                otp,
                { otp = it },
                Modifier.fillMaxWidth(),
                label = { Text("otpauth:// link (optional)") },
                isError = !valid,
                singleLine = true
            )
        }
    }

    if (generating) {
        GeneratorDialog(onDismiss = { generating = false }) {
            password = it
            revealed = true
            generating = false
        }
    }
}

@Composable
fun GeneratorDialog(onDismiss: () -> Unit, onUse: (String) -> Unit) {
    var length by remember { mutableStateOf(20) }
    var classes by remember { mutableStateOf(CHARACTER_CLASSES.keys) }
    val password = remember(length, classes) {
        if (classes.isEmpty()) "" else generatePassword(length, classes)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Generate password") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(password, fontFamily = FontFamily.Monospace)
                Text("Length $length")
                Slider(
                    length.toFloat(),
                    { length = it.roundToInt() },
                    valueRange = 8f..64f
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    CHARACTER_CLASSES.keys.forEach { name ->
                        val selected = name in classes
                        FilterChip(selected, {
                            classes = if (selected) classes - name else classes + name
                        }, label = { Text(name) })
                    }
                }
            }
        },
        confirmButton = {
            Button({ onUse(password) }, enabled = password.isNotEmpty()) { Text("Use") }
        },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } }
    )
}
