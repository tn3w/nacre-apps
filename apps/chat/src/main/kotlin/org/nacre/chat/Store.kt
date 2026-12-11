package org.nacre.chat

import android.app.ActivityManager
import android.app.UiModeManager
import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import org.signal.libsignal.protocol.IdentityKey

data class Contact(
    val mailbox: String,
    val identity: String,
    val name: String,
    val verified: Boolean = false,
    val changedIdentity: String? = null,
    val server: Server = Server.DEFAULT
) {
    val identityKey get() = IdentityKey(identity.unbase64())

    fun wire(name: String = ""): JSONObject = JSONObject()
        .put("mailbox", mailbox)
        .put("identity", identity)
        .put("name", name)
        .put("server", server.link)

    fun toJson(): JSONObject = JSONObject()
        .put("mailbox", mailbox)
        .put("identity", identity)
        .put("name", name)
        .put("verified", verified)
        .putOpt("changedIdentity", changedIdentity)
        .put("server", server.link)

    companion object {
        fun fromJson(json: JSONObject) = Contact(
            mailbox = json.getString("mailbox").also { require(isMailbox(it)) },
            identity = json.getString("identity").also { IdentityKey(it.unbase64()) },
            name = clean(json.optString("name")),
            verified = json.optBoolean("verified"),
            changedIdentity = json.optString("changedIdentity").ifEmpty { null },
            server = Server.of(json.optString("server"))
        )
    }
}

data class Group(
    val id: String,
    val name: String,
    val admins: List<String>,
    val members: List<Contact>,
    val adminsOnly: Boolean = true,
    val distribution: String = UUID.randomUUID().toString(),
    val keyed: Set<String> = emptySet()
) {
    val key get() = "g:$id"

    fun wire(): JSONObject {
        val me = Store.account.mailbox
        val wired = members.map { it.wire(if (it.mailbox == me) it.name else "") }
        return JSONObject()
            .put("id", id)
            .put("name", name)
            .put("admins", JSONArray(admins))
            .put("adminsOnly", adminsOnly)
            .put("members", JSONArray(wired))
    }

    fun has(mailbox: String) = members.any { it.mailbox == mailbox }

    fun rotated() = copy(distribution = UUID.randomUUID().toString(), keyed = emptySet())

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("admins", JSONArray(admins))
        .put("members", JSONArray(members.map(Contact::toJson)))
        .put("adminsOnly", adminsOnly)
        .put("distribution", distribution)
        .put("keyed", JSONArray(keyed))

    companion object {
        fun fromJson(json: JSONObject) = Group(
            id = json.getString("id").also { require(isMailbox(it)) },
            name = clean(json.getString("name")),
            admins = json.getJSONArray("admins").strings(),
            members = json.getJSONArray("members").objects().map(Contact::fromJson),
            adminsOnly = json.optBoolean("adminsOnly", true),
            distribution = json.optString("distribution").ifEmpty {
                UUID.randomUUID().toString()
            },
            keyed = json.optJSONArray("keyed")?.strings().orEmpty().toSet()
        )
    }
}

data class Attachment(
    val id: String,
    val name: String,
    val mime: String,
    val size: Int,
    val voice: Boolean = false
) {
    val image get() = mime.startsWith("image/")

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("mime", mime)
        .put("size", size)
        .put("voice", voice)

    companion object {
        fun fromJson(json: JSONObject) = Attachment(
            id = json.getString("id").also { require(isUuid(it)) },
            name = json.getString("name"),
            mime = json.getString("mime"),
            size = json.getInt("size"),
            voice = json.optBoolean("voice")
        )
    }
}

enum class Status { Queued, Sent, Delivered, Read, Received, Failed }

data class Message(
    val id: String,
    val chat: String,
    val from: String,
    val text: String,
    val at: Long,
    val status: Status,
    val reply: String? = null,
    val forwarded: Boolean = false,
    val edited: Boolean = false,
    val deleted: Boolean = false,
    val reactions: Map<String, String> = emptyMap(),
    val attachment: Attachment? = null,
    val timer: Int = 0,
    val expireAt: Long = 0,
    val call: Boolean = false
) {
    val mine get() = from.isEmpty()

    fun reacted(sender: String, emoji: String): Message {
        val others = reactions - sender
        val updated = if (emoji.isEmpty()) others else others + (sender to emoji)
        return copy(reactions = updated)
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("chat", chat)
        .put("from", from)
        .put("text", text)
        .put("at", at)
        .put("status", status.name)
        .putOpt("reply", reply)
        .put("forwarded", forwarded)
        .put("edited", edited)
        .put("deleted", deleted)
        .put("reactions", JSONObject(reactions))
        .putOpt("attachment", attachment?.toJson())
        .put("timer", timer)
        .put("expireAt", expireAt)
        .put("call", call)

    companion object {
        fun fromJson(json: JSONObject) = Message(
            id = json.getString("id"),
            chat = json.getString("chat"),
            from = json.getString("from"),
            text = json.getString("text"),
            at = json.getLong("at"),
            status = Status.valueOf(json.getString("status")),
            reply = json.optString("reply").ifEmpty { null },
            forwarded = json.optBoolean("forwarded"),
            edited = json.optBoolean("edited"),
            deleted = json.optBoolean("deleted"),
            reactions = json.optJSONObject("reactions").toMap(JSONObject::getString),
            attachment = json.optJSONObject("attachment")?.let(Attachment::fromJson),
            timer = json.optInt("timer"),
            expireAt = json.optLong("expireAt"),
            call = json.optBoolean("call")
        )
    }
}

enum class Cover(val label: String) {
    Off("Off"),
    Open("While the app is open"),
    Always("Always")
}

enum class Reveal(val label: String) {
    Everything("Name and message"),
    Name("Name only"),
    Nothing("No name or message")
}

enum class Theme(val label: String, val mode: Int) {
    System("System default", UiModeManager.MODE_NIGHT_AUTO),
    Light("Light", UiModeManager.MODE_NIGHT_NO),
    Dark("Dark", UiModeManager.MODE_NIGHT_YES)
}

const val LOCKDOWN_TIMER = 604_800

data class Settings(
    val name: String = "",
    val deliveryReceipts: Boolean = true,
    val readReceipts: Boolean = false,
    val typing: Boolean = false,
    val cover: Cover = Cover.Open,
    val bridges: List<String> = emptyList(),
    val bridgeLine: String = "",
    val server: Server = Server.DEFAULT,
    val background: Boolean = true,
    val lock: Boolean = false,
    val lockTimeout: Int = 0,
    val reveal: Reveal = Reveal.Nothing,
    val secureScreen: Boolean = true,
    val incognitoKeyboard: Boolean = true,
    val defaultTimer: Int = 0,
    val theme: Theme = Theme.System,
    val fontScale: Float = 1f,
    val enterSends: Boolean = false,
    val keepDays: Int = 0,
    val chatSounds: Boolean = true,
    val strangerMedia: Boolean = false,
    val lockdown: Boolean = false,
    val blocked: Set<String> = emptySet(),
    val favorites: Set<String> = emptySet(),
    val muted: Set<String> = emptySet(),
    val archived: Set<String> = emptySet(),
    val timers: Map<String, Int> = emptyMap()
) {
    fun timer(chat: String) = timers[chat] ?: defaultTimer

    val torBridges get() = bridgeLines(bridgeLine.lines()).ifEmpty { bridges }

    val effective: Settings
        get() = if (!lockdown) {
            this
        } else {
            copy(
                readReceipts = false,
                typing = false,
                reveal = Reveal.Nothing,
                secureScreen = true,
                incognitoKeyboard = true,
                lock = true,
                lockTimeout = 0,
                cover = Cover.Always,
                defaultTimer = maxOf(defaultTimer, LOCKDOWN_TIMER),
                strangerMedia = false
            )
        }

    fun toJson(): JSONObject = JSONObject()
        .put("name", name)
        .put("deliveryReceipts", deliveryReceipts)
        .put("readReceipts", readReceipts)
        .put("typing", typing)
        .put("cover", cover.name)
        .put("bridges", JSONArray(bridges))
        .put("bridgeLine", bridgeLine)
        .put("server", server.link)
        .put("background", background)
        .put("lock", lock)
        .put("lockTimeout", lockTimeout)
        .put("reveal", reveal.name)
        .put("secureScreen", secureScreen)
        .put("incognitoKeyboard", incognitoKeyboard)
        .put("defaultTimer", defaultTimer)
        .put("theme", theme.name)
        .put("fontScale", fontScale.toDouble())
        .put("enterSends", enterSends)
        .put("keepDays", keepDays)
        .put("chatSounds", chatSounds)
        .put("strangerMedia", strangerMedia)
        .put("lockdown", lockdown)
        .put("blocked", JSONArray(blocked))
        .put("favorites", JSONArray(favorites))
        .put("muted", JSONArray(muted))
        .put("archived", JSONArray(archived))
        .put("timers", JSONObject(timers))

    companion object {
        fun fromJson(json: JSONObject) = Settings(
            name = json.optString("name"),
            deliveryReceipts = json.optBoolean("deliveryReceipts", true),
            readReceipts = json.optBoolean("readReceipts"),
            typing = json.optBoolean("typing"),
            cover = json.enum("cover", Cover.Open),
            bridges = bridgeLines(json.optJSONArray("bridges")?.strings().orEmpty()),
            bridgeLine = json.optString("bridgeLine"),
            server = Server.of(json.optString("server")),
            background = json.optBoolean("background", true),
            lock = json.optBoolean("lock"),
            lockTimeout = json.optInt("lockTimeout"),
            reveal = json.enum(
                "reveal",
                when (json.optBoolean("senderInNotifications")) {
                    true -> Reveal.Name
                    false -> Reveal.Nothing
                }
            ),
            secureScreen = json.optBoolean("secureScreen", true),
            incognitoKeyboard = json.optBoolean("incognitoKeyboard", true),
            defaultTimer = json.optInt("defaultTimer"),
            theme = json.enum("theme", Theme.System),
            fontScale = json.optDouble("fontScale", 1.0).toFloat().coerceIn(0.8f, 1.5f),
            enterSends = json.optBoolean("enterSends"),
            keepDays = json.optInt("keepDays"),
            chatSounds = json.optBoolean("chatSounds", true),
            strangerMedia = json.optBoolean("strangerMedia"),
            lockdown = json.optBoolean("lockdown"),
            blocked = json.stringSet("blocked"),
            favorites = json.stringSet("favorites"),
            muted = json.stringSet("muted"),
            archived = json.stringSet("archived"),
            timers = json.optJSONObject("timers").toMap(JSONObject::getInt)
        )
    }
}

inline fun <reified T : Enum<T>> JSONObject.enum(key: String, default: T) =
    enumValues<T>().find { it.name == optString(key) } ?: default

fun <T> JSONObject?.toMap(read: JSONObject.(String) -> T): Map<String, T> =
    this?.keys()?.asSequence()?.associateWith { read(it) }.orEmpty()

fun Set<String>.toggled(item: String) = if (item in this) this - item else this + item

fun JSONObject.stringSet(key: String) = optJSONArray(key)?.strings().orEmpty().toSet()

fun clean(text: String) = text
    .filterNot { it.isISOControl() || it in "\u200E\u200F\u202A\u202B\u202C\u202D\u202E" }
    .filterNot { it in "\u2066\u2067\u2068\u2069" }
    .trim()
    .take(64)

fun JSONArray.strings() = List(length()) { getString(it) }

fun JSONArray.objects() = List(length()) { getJSONObject(it) }

fun JSONArray.ints() = List(length()) { getInt(it) }

private const val INVITE_LIFETIME = 7 * 86_400_000L

object Store {
    private lateinit var directory: File
    private lateinit var cache: File
    lateinit var account: Account
        private set

    val contacts = MutableStateFlow(emptyList<Contact>())
    val groups = MutableStateFlow(emptyList<Group>())
    val messages = MutableStateFlow(emptyList<Message>())
    val settings = MutableStateFlow(Settings())
    val invites = MutableStateFlow(emptyMap<String, Long>())
    val typing = MutableStateFlow(emptyMap<String, Long>())
    val online = MutableStateFlow(false)
    val visible = MutableStateFlow<String?>(null)
    val unlinked = MutableStateFlow(false)

    @Synchronized
    fun init(context: Context) {
        if (::account.isInitialized) return
        directory = context.filesDir
        cache = File(context.cacheDir, "open").apply { deleteRecursively() }
        account = Account.load(File(directory, "signal"))
        val json =
            Vault.read(File(directory, "store"))?.let { JSONObject(String(it)) } ?: return
        contacts.value = json.getJSONArray("contacts").objects().map(Contact::fromJson)
        groups.value = json.getJSONArray("groups").objects().map(Group::fromJson)
        messages.value = json.getJSONArray("messages").objects().map(Message::fromJson)
        settings.value = Settings.fromJson(json.getJSONObject("settings"))
        invites.value = json.getJSONObject("invites").toMap(JSONObject::getLong)
    }

    @Synchronized
    fun save() {
        val json = JSONObject()
            .put("contacts", JSONArray(contacts.value.map(Contact::toJson)))
            .put("groups", JSONArray(groups.value.map(Group::toJson)))
            .put("messages", JSONArray(messages.value.map(Message::toJson)))
            .put("settings", settings.value.toJson())
            .put("invites", JSONObject(invites.value))
        Vault.write(File(directory, "store"), json.toString().toByteArray())
    }

    @Synchronized
    fun link(payload: JSONObject) {
        listOf("store", "outbox", "attachments", "published").forEach {
            File(directory, it).deleteRecursively()
        }
        val linked = Account.link(File(directory, "signal"), payload)
        val me = linked.mailbox
        contacts.value = payload.getJSONArray("contacts").objects().map(Contact::fromJson)
        groups.value = payload.getJSONArray("groups").objects()
            .map { Group.fromJson(it).copy(keyed = emptySet()) }
        contacts.value.forEach { linked.pin(it.mailbox, it.identityKey) }
        groups.value.flatMap { it.members }.filter { it.mailbox != me }
            .forEach { linked.pin(it.mailbox, it.identityKey, introduced = true) }
        messages.value = emptyList()
        invites.value = emptyMap()
        settings.value = Settings(
            name = clean(payload.optString("name")),
            server = Server.of(payload.optString("server"))
        )
        account = linked
        save()
    }

    fun settings(change: (Settings) -> Settings) {
        settings.update(change)
        save()
    }

    fun contact(mailbox: String) = contacts.value.find { it.mailbox == mailbox }

    fun group(key: String) = groups.value.find { it.key == key }

    fun peer(mailbox: String) = contact(mailbox)
        ?: groups.value.flatMap { it.members }.find { it.mailbox == mailbox }

    fun name(mailbox: String) = when (mailbox) {
        "" -> "You"
        else -> peer(mailbox)?.name?.ifBlank { null } ?: "Contact ${mailbox.take(4)}"
    }

    fun title(chat: String) = group(chat)?.name ?: name(chat)

    fun saveContact(contact: Contact) {
        contacts.update { list ->
            list.filter { it.mailbox != contact.mailbox } + contact
        }
        save()
    }

    fun deleteChat(chat: String) {
        remove { it.chat == chat }
        contacts.update { list -> list.filter { it.mailbox != chat } }
        groups.update { list -> list.filter { it.key != chat } }
        save()
    }

    fun saveGroup(group: Group) {
        groups.update { list -> list.filter { it.id != group.id } + group }
        save()
    }

    fun message(chat: String, id: String) =
        messages.value.find { it.chat == chat && it.id == id }

    fun chats() = contacts.value.map { it.mailbox } + groups.value.map { it.key }

    fun known(mailbox: String) =
        contact(mailbox) != null || groups.value.any { it.has(mailbox) }

    fun setTimer(chat: String, seconds: Int) =
        settings { it.copy(timers = it.timers + (chat to seconds)) }

    private fun remove(matches: (Message) -> Boolean) {
        val removed = messages.value.filter(matches)
        removed.forEach(::deleteAttachment)
        messages.update { list -> list.filterNot(matches) }
        save()
    }

    fun deleteMessage(message: Message) =
        remove { it.chat == message.chat && it.id == message.id }

    fun deleteAttachment(message: Message) {
        val attachment = message.attachment ?: return
        runCatching { attachmentFile(attachment.id).delete() }
        cache.listFiles()
            ?.filter { it.name.startsWith(attachment.id.take(8)) }
            ?.forEach(File::delete)
    }

    fun addMessage(message: Message) {
        messages.update { list ->
            list.filterNot { it.chat == message.chat && it.id == message.id } + message
        }
        save()
    }

    fun restoreMessages(restored: List<Message>) {
        messages.update { list ->
            val known = list.map { it.chat to it.id }.toSet()
            list + restored.filter { it.chat to it.id !in known }
        }
        save()
    }

    fun changeMessage(chat: String, id: String, change: (Message) -> Message) {
        messages.update { list ->
            list.map { if (it.chat == chat && it.id == id) change(it) else it }
        }
        save()
    }

    fun clear(chat: String) = remove { it.chat == chat }

    fun expire() {
        val now = System.currentTimeMillis()
        val keep = settings.value.keepDays * 86_400_000L
        val old = { message: Message ->
            message.expireAt in 1..now || (keep > 0 && now - message.at > keep)
        }
        if (messages.value.none(old)) return
        remove(old)
    }

    fun clearAll() = remove { true }

    fun block(mailbox: String) {
        settings { it.copy(blocked = it.blocked + mailbox) }
        remove { it.chat == mailbox || it.from == mailbox }
    }

    fun unblock(mailbox: String) = settings { it.copy(blocked = it.blocked - mailbox) }

    fun storage(): Pair<Long, Long> {
        val files = directory.walk().filter(File::isFile)
        val attachments = files.filter { it.parentFile?.name == "attachments" }
        return files.sumOf(File::length) to attachments.sumOf(File::length)
    }

    fun newInvite(): String {
        val token = randomBytes(16).hex()
        val now = System.currentTimeMillis()
        invites.update { list ->
            list.filterValues { now - it < INVITE_LIFETIME } + (token to now)
        }
        save()
        return token
    }

    fun resetInvites() {
        invites.value = emptyMap()
        save()
    }

    fun redeem(token: String): Boolean {
        val issued = invites.value[token] ?: return false
        if (System.currentTimeMillis() - issued > INVITE_LIFETIME) return false
        invites.update { it - token }
        save()
        return true
    }

    private fun attachmentFile(id: String): File {
        require(isUuid(id))
        return File(directory, "attachments/$id")
    }

    fun saveAttachment(id: String, bytes: ByteArray) =
        Vault.write(attachmentFile(id), bytes)

    fun attachment(id: String) = runCatching {
        Vault.read(attachmentFile(id))
    }.getOrNull()

    fun cleanCache() {
        cache.listFiles()?.forEach(File::delete)
    }

    fun openable(context: Context, attachment: Attachment): Uri? {
        val bytes = attachment(attachment.id) ?: return null
        val safeName = attachment.name.replace(Regex("[^A-Za-z0-9._-]"), "_").takeLast(64)
        val file = File(cache, "${attachment.id.take(8)}-$safeName")
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
        return FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    }

    fun wipe(context: Context) {
        directory.listFiles()?.forEach { it.deleteRecursively() }
        cache.deleteRecursively()
        context.getSystemService(ActivityManager::class.java).clearApplicationUserData()
    }
}

fun isUuid(text: String) =
    text.length == 36 && runCatching { java.util.UUID.fromString(text) }.isSuccess
