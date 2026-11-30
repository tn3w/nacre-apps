package org.nacre.chat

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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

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

    val last = messages.groupBy { it.chat }.mapValues { it.value.maxBy(Message::at) }
    val unread =
        messages
            .filter { it.status == Status.Received }
            .groupingBy { it.chat }
            .eachCount()
    val keys =
        contacts.map { it.mailbox }.filter { it !in settings.blocked } +
            groups.map { it.key }
    val visible =
        keys
            .filter { (it in settings.archived) == archived }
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
                        colors =
                            TextFieldDefaults.colors(
                                focusedIndicatorColor = Color.Transparent,
                                unfocusedIndicatorColor = Color.Transparent
                            )
                    )
                }
            } else {
                val title =
                    when {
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
                            DropdownMenuItem({ Text("Linked devices") }, {
                                menu = false
                                navigate(Screen.Devices)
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
                    val found =
                        messages
                            .filter { it.text.contains(search, ignoreCase = true) }
                            .sortedByDescending { it.at }
                    items(found, key = { it.id }) { message ->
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

                fun entries(chats: List<String>, prefix: String) =
                    items(chats, key = { prefix + it }) { chat ->
                        ChatEntry(
                            chat,
                            last[chat],
                            unread[chat] ?: 0,
                            chat in settings.muted,
                            chatMenu,
                            open,
                            Modifier.animateItem()
                        ) { chatMenu = it }
                    }
                if (pinned.isNotEmpty()) item { Section("Pinned") }
                entries(pinned, "pinned")
                if (pinned.isNotEmpty() && others.isNotEmpty()) item { Section("Chats") }
                entries(others, "")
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
    muted: Boolean,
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
            muted = muted,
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
        modifier
            .fillMaxWidth()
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

    DropdownMenu(expanded, dismiss) {
        val pinned = chat in settings.favorites
        DropdownMenuItem({ Text(if (pinned) "Unpin" else "Pin") }, {
            Store.settings { it.copy(favorites = it.favorites.toggled(chat)) }
            dismiss()
        })
        DropdownMenuItem({ Text(if (chat in settings.muted) "Unmute" else "Mute") }, {
            Store.settings { it.copy(muted = it.muted.toggled(chat)) }
            dismiss()
        })
        val archived = chat in settings.archived
        DropdownMenuItem({ Text(if (archived) "Unarchive" else "Archive") }, {
            Store.settings { it.copy(archived = it.archived.toggled(chat)) }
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

    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
        TopBar(if (grouping) "New group" else "New chat", back) {
            if (grouping) {
                TextButton(
                    {
                        val me = Sync.self()
                        val group =
                            Group(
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
                val checkbox = @Composable { Checkbox(contact.mailbox in chosen, null) }
                ListItem(
                    leadingContent = { Avatar(Store.name(contact.mailbox)) },
                    headlineContent = { Text(Store.name(contact.mailbox)) },
                    supportingContent = { Text(security(contact)) },
                    trailingContent = checkbox.takeIf { grouping },
                    modifier =
                        Modifier.clickable {
                            if (!grouping) return@clickable open(contact.mailbox)
                            chosen = chosen.toggled(contact.mailbox)
                        }
                )
            }
        }
    }
}

@Composable
private fun Circle(icon: Int) {
    Box(
        Modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primary),
        contentAlignment = Alignment.Center
    ) {
        Icon(painterResource(icon), null, tint = MaterialTheme.colorScheme.onPrimary)
    }
}
