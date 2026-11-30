package org.nacre.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first

@Composable
fun InfoScreen(chat: String, back: () -> Unit) {
    BackHandler(onBack = back)
    val contacts by Store.contacts.collectAsState()
    val groups by Store.groups.collectAsState()
    val settings = Store.settings.collectAsState().value.effective
    val contact = contacts.find { it.mailbox == chat }
    val group = groups.find { it.key == chat }
    var name by rememberSaveable {
        mutableStateOf(contact?.name ?: group?.name.orEmpty())
    }
    var adding by remember { mutableStateOf(false) }
    var timerMenu by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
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
                Text(
                    Store.title(chat),
                    Modifier.padding(horizontal = 24.dp),
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center
                )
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
            Toggle("Pin chat", null, chat in settings.favorites) {
                Store.settings { it.copy(favorites = it.favorites.toggled(chat)) }
            }
            Toggle("Mute notifications", null, chat in settings.muted) {
                Store.settings { it.copy(muted = it.muted.toggled(chat)) }
            }
            Toggle("Archive", null, chat in settings.archived) {
                Store.settings { it.copy(archived = it.archived.toggled(chat)) }
            }

            contact?.let { SecurityPanel(it) }
            group?.let { GroupPanel(it, admin, { adding = true }, back) }
            TextButton({ clearing = true }, Modifier.padding(8.dp)) {
                Text("Clear messages", color = MaterialTheme.colorScheme.error)
            }
        }
    }

    if (clearing) {
        Confirm(
            "Clear messages?",
            "Deletes every message and file in this chat from this device.",
            "Clear",
            { clearing = false }
        ) { Store.clear(chat) }
    }
    if (adding && group != null) {
        val candidates =
            contacts.filter { candidate ->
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
                            leadingContent = {
                                Avatar(
                                    Store.name(candidate.mailbox),
                                    40.dp
                                )
                            },
                            headlineContent = { Text(Store.name(candidate.mailbox)) },
                            modifier =
                                Modifier.clickable {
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
        "Compare these numbers with ${contact.name.ifBlank { "your contact" }} in " +
            "person. If they match, your chat with them is not intercepted.",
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
        val title = if (member.mailbox == me) "You" else Store.name(member.mailbox)
        ListItem(
            leadingContent = { Avatar(title, 40.dp) },
            headlineContent = { Text(title) },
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
                                val remaining =
                                    group.members.filter { it.mailbox != member.mailbox }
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
