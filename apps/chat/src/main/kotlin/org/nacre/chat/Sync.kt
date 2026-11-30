package org.nacre.chat

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Base64
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID
import kotlin.math.ln
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.signal.libsignal.metadata.ProtocolDuplicateMessageException
import org.signal.libsignal.metadata.ProtocolException
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.UntrustedIdentityException
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPublicKey

const val MESSAGES_CHANNEL = "messages"
private const val CONNECTION_CHANNEL = "connection"
private const val MIN_BUCKET = 4096
private const val RETRY = 400L
private const val GIVE_UP = 86_400_000L
private const val HISTORY_BATCH = 400_000
private const val REPUBLISH = 3_600_000L
private val TIMERS = setOf(0, 300, 3600, 86_400, 604_800)
private val SYNCED = setOf("text", "reaction", "edit", "delete", "timer", "leave")
private const val LINK_INFO = "nacre-chat-link"
const val MAX_ATTACHMENT = 896 shl 10

class ChatApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        Sync.context = this
        Tor.start(this)
        Sync.housekeeping()
        getSystemService(NotificationManager::class.java).createNotificationChannels(
            listOf(
                NotificationChannel(
                    MESSAGES_CHANNEL,
                    "Messages",
                    NotificationManager.IMPORTANCE_HIGH
                ),
                NotificationChannel(
                    CONNECTION_CHANNEL,
                    "Background connection",
                    NotificationManager.IMPORTANCE_MIN
                )
            )
        )
    }
}

class SyncService : Service() {
    override fun onCreate() {
        super.onCreate()
        val notification = Notification.Builder(this, CONNECTION_CHANNEL)
            .setSmallIcon(R.drawable.ic_chat)
            .setContentTitle("Connected over Tor")
            .setContentIntent(Sync.openApp(this, null))
            .build()
        startForeground(2, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        Sync.start(this)
    }

    override fun onDestroy() {
        Sync.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Store.settings.value.background) {
            context.startForegroundService(Intent(context, SyncService::class.java))
        }
    }
}

data class Invite(
    val mailbox: String,
    val identity: String,
    val token: String,
    val name: String,
    val server: Server = Server.DEFAULT
)

class LinkRequest(
    val token: String,
    val key: ECPublicKey,
    val name: String,
    val server: Server
)

object Sync {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var acknowledged: String? = null
    private var serverKeys: Int? = null
    private var sealOverhead = 512
    private val retried = mutableMapOf<String, Long>()
    private var jobs = emptyList<Job>()
    private var lastTyping = 0L
    lateinit var context: Context
    private val outbox get() = File(context.filesDir, "outbox")
    private val published get() = File(context.filesDir, "published")
    private val requested get() = File(context.filesDir, "requested")

    @Volatile
    var foreground = false

    fun launch(block: suspend () -> Unit) = scope.launch { block() }

    fun housekeeping() = scope.launch {
        while (isActive) {
            Store.expire()
            delay(5_000)
        }
    }

    @Synchronized
    fun start(context: Context) {
        if (jobs.any { it.isActive }) return
        Tor.start(context)
        jobs = listOf(
            loop({ RETRY }, reports = true) {
                receiveAll()
                Store.online.value = true
            },
            loop({ withTimeoutOrNull(pause()) { wake.receive() } }) {
                runCatching(::maintain)
                sendQueued()
            },
            loop({ delay(pause()) }, step = ::cover)
        )
    }

    private fun loop(
        rest: suspend () -> Any?,
        reports: Boolean = false,
        step: () -> Unit
    ) = scope.launch {
        while (isActive) {
            val result = runCatching { if (Tor.ready) step() }
            if (reports && result.isFailure) Store.online.value = false
            if (Tor.ready && result.isSuccess) rest() else delay(RETRY)
        }
    }

    @Synchronized
    fun stop() {
        jobs.forEach(Job::cancel)
        jobs = emptyList()
        Store.online.value = false
    }

    private fun pause(): Long {
        val mean = if (foreground) 5_000.0 else 40_000.0
        val wait = -ln(1 - Random.nextDouble()) * mean
        return wait.toLong().coerceIn(1_000, (mean * 4).toLong())
    }

    private fun maintain() {
        val account = Store.account
        val stale = System.currentTimeMillis() - published.lastModified() > REPUBLISH
        if (!published.exists() || (account.needsKeys(serverKeys) && stale)) publishKeys()
        if (!account.certificateExpiring()) return
        account.setCertificate(Api.certificate(account), Store.settings.value.server.root)
    }

    private fun publishKeys() {
        Api.publishKeys(Store.account, Store.account.freshKeys())
        published.writeText("")
        serverKeys = null
        if (Store.account.primary || requested.exists()) return
        syncOwn(JSONObject().put("kind", "request"))
        requested.writeText("")
    }

    private fun pad(payload: ByteArray): ByteArray {
        var bucket = MIN_BUCKET
        while (bucket < payload.size + 1) bucket *= 2
        return payload.copyOf(bucket).also { it[payload.size] = 0x80.toByte() }
    }

    private fun unpad(padded: ByteArray): ByteArray {
        val end = padded.indexOfLast { it != 0.toByte() }
        require(end >= 0 && padded[end] == 0x80.toByte())
        return padded.copyOf(end)
    }

    private fun encode(json: JSONObject, bytes: ByteArray = ByteArray(0)): ByteArray {
        val raw = json.toString().toByteArray()
        return ByteBuffer.allocate(4 + raw.size + bytes.size)
            .putInt(raw.size).put(raw).put(bytes).array()
    }

    private fun decode(payload: ByteArray): Pair<JSONObject, ByteArray> {
        val buffer = ByteBuffer.wrap(payload)
        val size = buffer.int
        require(size in 0..buffer.remaining())
        val json = JSONObject(String(ByteArray(size).also(buffer::get)))
        val bytes = ByteArray(buffer.remaining()).also(buffer::get)
        require(bytes.size <= MAX_ATTACHMENT)
        return json to bytes
    }

    private fun ownDevice(mailbox: String) =
        Store.account.device.takeIf { mailbox == Store.account.mailbox }

    private fun startSessions(mailbox: String, wanted: List<Int>? = null) {
        val keys = Api.fetchKeys(serverOf(mailbox), mailbox) ?: throw ServerError(404)
        val devices = keys.optJSONArray("devices")?.objects() ?: listOf(keys)
        devices
            .filter { wanted == null || it.optInt("deviceId", 1) in wanted }
            .filter { it.optInt("deviceId", 1) != ownDevice(mailbox) }
            .forEach { Store.account.startSession(mailbox, it) }
    }

    private fun ensureSessions(mailbox: String) {
        val account = Store.account
        if (account.devices(mailbox).isNotEmpty()) return
        checkNotNull(account.identity(mailbox)) { "No pinned identity" }
        startSessions(mailbox)
    }

    private fun seal(mailbox: String, padded: ByteArray): List<Sealed> {
        val account = Store.account
        val sealed = account.devices(mailbox).map { device ->
            val registration = account.registration(mailbox, device)
            Sealed(device, registration, account.seal(mailbox, device, padded))
        }
        sealed.firstOrNull()?.let { sealOverhead = it.body.size - padded.size }
        val own = ownDevice(mailbox) ?: return sealed
        return sealed + Sealed(own, account.localRegistrationId, ByteArray(0))
    }

    private fun refresh(mailbox: String, devices: JSONObject) {
        val stale = devices.optJSONArray("stale")?.ints().orEmpty()
        val extra = devices.optJSONArray("extra")?.ints().orEmpty()
        (stale + extra).forEach { Store.account.dropDevice(mailbox, it) }
        val wanted = stale + devices.optJSONArray("missing")?.ints().orEmpty()
        if (wanted.isNotEmpty()) startSessions(mailbox, wanted)
        unkey(mailbox)
    }

    private fun deliver(mailbox: String, payload: ByteArray) {
        val padded = pad(payload)
        repeat(3) {
            ensureSessions(mailbox)
            val sealed = seal(mailbox, padded)
            if (sealed.all { it.body.isEmpty() }) return
            val reply = Api.deliver(serverOf(mailbox), mailbox, sealed)
            when (reply.code) {
                204 -> return
                404 -> throw ServerError(404)
                else -> refresh(mailbox, JSONObject(String(reply.body)))
            }
        }
        throw ServerError(409)
    }

    private fun distributeSenderKey(group: Group, members: List<String>): Group {
        val missing = members.filter { it !in group.keyed }
        if (missing.isEmpty()) return group
        val distribution = Store.account.senderKeyFor(UUID.fromString(group.distribution))
        val json = JSONObject()
            .put("kind", "senderkey")
            .put("group", group.id)
            .put("name", Store.settings.value.name)
            .put("key", distribution.base64())
        missing.forEach { deliver(it, encode(json)) }
        return group.copy(keyed = group.keyed + missing).also(Store::saveGroup)
    }

    private fun deliverGroup(groupId: String, payload: ByteArray) {
        val stored = Store.group("g:$groupId") ?: return
        val members = stored.members.map { it.mailbox }.filter {
            it !=
                Store.account.mailbox
        }
        if (members.isEmpty()) return
        members.forEach(::ensureSessions)
        val group = distributeSenderKey(stored, members)
        members.groupBy(::serverOf).forEach { (server, recipients) ->
            val addresses = recipients.flatMap { member ->
                Store.account.devices(member).map { address(member, it) }
            }
            val sealed = Store.account.sealGroup(
                UUID.fromString(group.distribution),
                groupIdBytes(group.id),
                addresses,
                pad(payload)
            )
            Api.deliverMany(server, sealed, recipients.size)
                .forEach { deliver(it, payload) }
        }
    }

    private fun serverOf(mailbox: String) = when (mailbox) {
        Store.account.mailbox -> Store.settings.value.server
        else -> Store.peer(mailbox)?.server ?: Server.DEFAULT
    }

    private fun roots(): List<String> {
        val own = Store.settings.value.server.root
        val known = Store.contacts.value.map { it.server.root } +
            Store.groups.value.flatMap { group -> group.members.map { it.server.root } }
        return (known.distinct() - own) + own
    }

    private fun groupIdBytes(id: String) = id.chunked(2).map {
        it.toInt(16).toByte()
    }.toByteArray()

    private fun due(file: File): Boolean {
        val after = file.name.substringAfter("-after-", "").substringBefore("-")
        return (after.toLongOrNull() ?: 0) <= System.currentTimeMillis()
    }

    private fun sendQueued() {
        val items = outbox.listFiles()?.sortedBy { it.name }.orEmpty().filter(::due)
        val texts = items.map {
            it.name.substringAfter("-text-", "")
        }.filter(String::isNotEmpty)
        items.forEach {
            if (it.name.substringAfter("-typing-", "") in
                texts
            ) {
                it.delete()
            } else {
                sendItem(it)
            }
        }
    }

    private fun cover() {
        val cover = Store.settings.value.cover
        val covering = cover == Cover.Always || (cover == Cover.Open && foreground)
        if (covering) Api.discard(randomBytes(MIN_BUCKET + sealOverhead))
    }

    private fun sendItem(file: File) {
        val data = Vault.read(file) ?: return
        val split = data.indexOf('\n'.code.toByte())
        val header = JSONObject(String(data, 0, split))
        val payload = data.copyOfRange(split + 1, data.size)
        val messageId = header.optString("id")
        val chat = header.optString("chat")

        try {
            val to = header.optString("to")
            if (to.isNotEmpty()) {
                deliver(
                    to,
                    payload
                )
            } else {
                deliverGroup(header.getString("group"), payload)
            }
        } catch (untrusted: UntrustedIdentityException) {
            val mailbox = runCatching { mailboxOf(untrusted.name) }.getOrDefault("")
            untrusted.untrustedIdentity?.let { keyChanged(mailbox, it) }
            return fail(file, chat, messageId)
        } catch (error: ServerError) {
            return retry(file, chat, messageId)
        } catch (error: IOException) {
            throw error
        } catch (error: Exception) {
            return retry(file, chat, messageId)
        }

        file.delete()
        Store.online.value = true
        if (messageId.isEmpty()) return
        Store.changeMessage(chat, messageId) {
            if (it.status == Status.Queued) it.copy(status = Status.Sent) else it
        }
    }

    private fun retry(file: File, chat: String, messageId: String) {
        val queued = file.name.take(20).toLongOrNull() ?: 0
        if (System.currentTimeMillis() - queued > GIVE_UP) fail(file, chat, messageId)
    }

    private fun fail(file: File, chat: String, messageId: String) {
        file.delete()
        if (messageId.isEmpty()) return
        Store.changeMessage(chat, messageId) { it.copy(status = Status.Failed) }
    }

    private fun keyChanged(mailbox: String, identity: IdentityKey) {
        val contact = Store.contact(mailbox) ?: return
        if (contact.identityKey == identity) return
        val changed = identity.serialize().base64()
        Store.saveContact(contact.copy(verified = false, changedIdentity = changed))
    }

    private fun receiveAll() {
        val account = Store.account
        while (true) {
            val reply = Api.receive(
                account,
                acknowledged,
                if (Store.online.value) 25 else 0
            )
            acknowledged = null
            Store.online.value = true
            if (reply.code == 401 && !account.primary) return unlinked()
            if (reply.code == 404) return publishKeys()
            val counts = listOf("pre-keys", "kyber-keys")
                .mapNotNull { reply.headers[it]?.toIntOrNull() }
            counts.minOrNull()?.let { serverKeys = it }
            if (reply.code == 204) return
            val id = reply.headers["message-id"]?.takeIf(::isMailbox) ?: return
            runCatching { handle(reply.body) }
            acknowledged = id
        }
    }

    private fun unlinked() {
        Store.unlinked.value = true
        stop()
    }

    private fun handle(sealed: ByteArray) {
        val account = Store.account
        val result = try {
            account.open(sealed, roots())
        } catch (duplicate: ProtocolDuplicateMessageException) {
            return
        } catch (failure: ProtocolException) {
            return undecryptable(mailboxOf(failure.sender))
        }
        val sender = mailboxOf(result.senderUuid)
        val (json, bytes) = decode(unpad(result.paddedMessage))
        if (sender == account.mailbox) return synced(json, bytes)
        if (sender in Store.settings.value.blocked) return
        if (!known(sender)) return stranger(sender, json)
        account.seenIdentity(sender)?.let { keyChanged(sender, it) }
        val groupId = result.groupId.orElse(null)?.hex()
        dispatch(sender, result.deviceId, json, bytes, groupId)
    }

    private fun synced(json: JSONObject, bytes: ByteArray) {
        if (!Store.account.linked) Store.account.linked = true
        when (json.optString("kind")) {
            "sent" -> sent(json.getString("chat"), json.getJSONObject("inner"), bytes)

            "contact" -> learnContact(Contact.fromJson(json.getJSONObject("contact")))

            "group" -> learnGroup(Group.fromJson(json.getJSONObject("group")))

            "history" -> history(json.getJSONArray("messages"))

            "request" -> if (Store.account.primary) sendHistory()

            "file" -> json.optString("id").takeIf(::isUuid)
                ?.let { Store.saveAttachment(it, bytes) }
        }
    }

    private fun learnContact(contact: Contact) {
        if (Store.contact(contact.mailbox) != null) return
        Store.account.pin(contact.mailbox, contact.identityKey)
        Store.saveContact(contact)
    }

    private fun learnGroup(group: Group) {
        val me = Store.account.mailbox
        group.members.filter { it.mailbox != me }
            .forEach { Store.account.pin(it.mailbox, it.identityKey, introduced = true) }
        val local = Store.group(group.key)
        val members = group.members.map { it.mailbox }.toSet()
        if (local == null || local.members.map { it.mailbox }.toSet() != members) {
            return Store.saveGroup(rotated(group))
        }
        Store.saveGroup(
            group.copy(distribution = local.distribution, keyed = local.keyed)
        )
    }

    private fun sent(chat: String, json: JSONObject, bytes: ByteArray) {
        if (Store.contact(chat) == null && Store.group(chat) == null) return
        val target = json.optString("target")
        val own = Store.message(chat, target)?.takeIf { it.mine }
        when (json.optString("kind")) {
            "text" -> textMessage(chat, "", json, bytes, Status.Sent)

            "reaction" -> Store.message(chat, target)?.let {
                react(chat, it, Store.account.mailbox, json)
            }

            "edit" -> own?.let {
                val text = json.optString("text").take(20_000)
                Store.changeMessage(chat, target) { it.copy(text = text, edited = true) }
            }

            "delete" -> own?.let(Store::deleteMessage)

            "timer" -> json.optInt("seconds").takeIf { it in TIMERS }?.let { seconds ->
                Store.settings { it.copy(timers = it.timers + (chat to seconds)) }
            }

            "leave" -> Store.deleteChat(chat)
        }
    }

    private fun isUuid(text: String) = runCatching { UUID.fromString(text) }.isSuccess &&
        text.length == 36

    private fun history(messages: JSONArray) {
        val chats =
            Store.contacts.value.map { it.mailbox } + Store.groups.value.map { it.key }
        val restored = (0 until messages.length())
            .mapNotNull {
                runCatching { Message.fromJson(messages.getJSONObject(it)) }.getOrNull()
            }
            .filter { it.chat in chats }
        Store.restoreMessages(restored)
    }

    private fun sendHistory() {
        var batch = JSONArray()
        var size = 0
        fun flush() {
            if (batch.length() == 0) return
            syncOwn(JSONObject().put("kind", "history").put("messages", batch))
            batch = JSONArray()
            size = 0
        }
        Store.messages.value.sortedBy { it.at }.forEach { message ->
            val json = message.toJson()
            val length = json.toString().length
            if (size + length > HISTORY_BATCH) flush()
            batch.put(json)
            size += length
        }
        flush()
        Store.messages.value.mapNotNull { it.attachment }.forEach { attachment ->
            val bytes = Store.attachment(attachment.id) ?: return@forEach
            syncOwn(JSONObject().put("kind", "file").put("id", attachment.id), bytes)
        }
    }

    private fun syncOwn(json: JSONObject, bytes: ByteArray = ByteArray(0)) {
        if (!Store.account.linked) return
        write(JSONObject().put("to", Store.account.mailbox), encode(json, bytes))
    }

    private fun known(mailbox: String) = Store.contact(mailbox) != null ||
        Store.groups.value.any { group -> group.members.any { it.mailbox == mailbox } }

    private fun stranger(sender: String, json: JSONObject) {
        val account = Store.account
        val identity = account.seenIdentity(sender)
        val invited =
            json.optString("kind") == "hello" && Store.redeem(json.optString("token"))
        if (!invited || identity == null) return account.forget(sender)
        account.pin(sender, identity)
        val name = clean(json.optString("name"))
        val server = Server.parse(json.optString("server")) ?: Server.DEFAULT
        val contact =
            Contact(sender, identity.serialize().base64(), name, server = server)
        Store.saveContact(contact)
        syncOwn(JSONObject().put("kind", "contact").put("contact", contact.toJson()))
        notify(sender)
    }

    private fun undecryptable(sender: String) {
        if (Store.contact(sender) == null) return
        val now = System.currentTimeMillis()
        if (now - (retried[sender] ?: 0) > 3_600_000) {
            retried[sender] = now
            Store.account.resetSession(sender)
            queueTo(sender, JSONObject().put("kind", "retry"))
        }
        val message = Message(
            id = UUID.randomUUID().toString(),
            chat = sender,
            from = sender,
            text = "A message could not be decrypted",
            at = System.currentTimeMillis(),
            status = Status.Read
        )
        Store.addMessage(message)
    }

    private fun chatOf(sender: String, json: JSONObject, groupId: String?): String? {
        val id = groupId ?: json.optString("group").ifEmpty { null }
        if (id == null) return sender.takeIf { Store.contact(it) != null }
        val group = Store.group("g:$id") ?: return null
        return group.key.takeIf { group.members.any { it.mailbox == sender } }
    }

    private fun dispatch(
        sender: String,
        device: Int,
        json: JSONObject,
        bytes: ByteArray,
        groupId: String?
    ) {
        val kind = json.optString("kind")
        if (kind == "group") return receiveGroup(sender, json.getJSONObject("state"))
        val chat = chatOf(sender, json, groupId) ?: return
        val now = System.currentTimeMillis()
        val target = json.optString("target")
        val owned = Store.message(chat, target)?.takeIf { it.from == sender }
        when (kind) {
            "text" -> receiveText(sender, chat, json, bytes)

            "receipt" -> receipt(chat, json)

            "typing" -> Store.typing.update { it + (chat to now + 8_000) }

            "reaction" -> Store.message(chat, target)?.let {
                react(chat, it, sender, json)
            }

            "edit" -> owned?.let {
                val text = json.optString("text").take(20_000)
                Store.changeMessage(chat, target) { it.copy(text = text, edited = true) }
            }

            "delete" -> owned?.let {
                Store.deleteAttachment(it)
                Store.changeMessage(chat, target) {
                    it.copy(text = "", attachment = null, deleted = true)
                }
            }

            "senderkey" -> if (groupId == null && chat.startsWith("g:")) {
                val key = json.getString("key").unbase64()
                Store.account.acceptSenderKey(sender, device, key)
                rename(sender, json)
            }

            "leave" -> Store.group(chat)?.let { group ->
                val members = group.members.filter { it.mailbox != sender }
                val admins = group.admins - sender
                Store.saveGroup(rotated(group.copy(members = members, admins = admins)))
            }

            "timer" -> json.optInt("seconds").takeIf { it in TIMERS }
                ?.takeIf { Store.group(chat)?.admins?.contains(sender) ?: true }
                ?.let { seconds ->
                    Store.settings { it.copy(timers = it.timers + (chat to seconds)) }
                }

            "retry" -> unkey(sender)

            "profile", "hello" -> {
                rename(sender, json)
                moved(sender, json)
            }
        }
    }

    private fun moved(sender: String, json: JSONObject) {
        val server = Server.parse(json.optString("server")) ?: return
        Store.contact(sender)?.takeIf { it.server != server }
            ?.let { Store.saveContact(it.copy(server = server)) }
    }

    private fun rename(sender: String, json: JSONObject) {
        val name = clean(json.optString("name")).ifEmpty { return }
        Store.contact(sender)?.takeIf { it.name.isBlank() }?.let {
            return Store.saveContact(it.copy(name = name))
        }
        Store.groups.value.filter { group -> group.members.any { it.mailbox == sender } }
            .forEach { group ->
                val members = group.members.map {
                    if (it.mailbox == sender &&
                        it.name.isBlank()
                    ) {
                        it.copy(name = name)
                    } else {
                        it
                    }
                }
                Store.saveGroup(group.copy(members = members))
            }
    }

    private fun react(chat: String, message: Message, sender: String, json: JSONObject) {
        val emoji = json.optString("emoji").take(16)
        val reactions = message.reactions - sender
        Store.changeMessage(chat, message.id) {
            it.copy(
                reactions = if (emoji.isEmpty()) {
                    reactions
                } else {
                    reactions +
                        (sender to emoji)
                }
            )
        }
    }

    private fun localMime(name: String, voice: Boolean): String {
        if (voice) return "audio/ogg"
        val extension = name.substringAfterLast(".", "").lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
        val unsafe = mime == null || "html" in mime || "svg" in mime || "xml" in mime ||
            mime == "application/vnd.android.package-archive"
        return if (unsafe) "application/octet-stream" else mime
    }

    private fun textMessage(
        chat: String,
        from: String,
        json: JSONObject,
        bytes: ByteArray,
        status: Status
    ): Message? {
        val id = json.optString("id").takeIf { it.length in 1..64 } ?: return null
        if (Store.message(chat, id) != null) return null
        val now = System.currentTimeMillis()
        val attachment = json.optJSONObject("attachment")?.takeIf {
            bytes.isNotEmpty()
        }?.let {
            val name = clean(it.optString("name")).ifEmpty { "file" }
            val voice = it.optBoolean("voice")
            Attachment(
                UUID.randomUUID().toString(),
                name,
                localMime(name, voice),
                bytes.size,
                voice
            )
        }
        attachment?.let { Store.saveAttachment(it.id, bytes) }
        val timer = json.optInt("timer").takeIf { it in TIMERS } ?: 0
        val message = Message(
            id = id,
            chat = chat,
            from = from,
            text = json.optString("text").take(20_000),
            at = now,
            status = status,
            reply = json.optString("reply").ifEmpty { null },
            forwarded = json.optBoolean("forwarded"),
            attachment = attachment,
            timer = timer,
            expireAt = if (timer > 0) now + timer * 1000L else 0
        )
        return message.also(Store::addMessage)
    }

    private fun receiveText(
        sender: String,
        chat: String,
        json: JSONObject,
        bytes: ByteArray
    ) {
        val message = textMessage(chat, sender, json, bytes, Status.Received) ?: return
        Store.typing.update { it - chat }
        if (Store.settings.value.deliveryReceipts) {
            receipt(sender, chat, listOf(message.id), "delivered")
        }
        if (Store.visible.value != chat || !foreground) return notify(chat)
        markRead(chat)
        if (Store.settings.value.chatSounds) chime()
    }

    private fun receipt(chat: String, json: JSONObject) {
        val status = if (json.optString("type") ==
            "read"
        ) {
            Status.Read
        } else {
            Status.Delivered
        }
        json.optJSONArray("ids")?.strings().orEmpty().take(100).forEach { id ->
            Store.changeMessage(chat, id) {
                if (it.mine &&
                    it.status.ordinal < status.ordinal
                ) {
                    it.copy(status = status)
                } else {
                    it
                }
            }
        }
    }

    private fun rotated(group: Group) =
        group.copy(distribution = UUID.randomUUID().toString(), keyed = emptySet())

    private fun receiveGroup(sender: String, state: JSONObject) {
        val incoming = runCatching { Group.fromJson(state) }.getOrNull() ?: return
        val existing = Store.group(incoming.key)
        val me = Store.account.mailbox
        if (incoming.members.none { it.mailbox == me }) {
            existing?.takeIf { sender in it.admins }?.let {
                Store.saveGroup(
                    it.copy(
                        members = it.members.filter { m ->
                            m.mailbox !=
                                me
                        }
                    )
                )
            }
            return
        }
        val conflicting = incoming.members.any { member ->
            val pinned = Store.account.identity(member.mailbox)
            pinned != null && pinned != member.identityKey
        }
        if (conflicting) return

        val allowed = when {
            existing == null -> Store.contact(sender) != null && sender in incoming.admins

            sender in existing.admins -> true

            existing.adminsOnly -> false

            else ->
                incoming.admins == existing.admins &&
                    incoming.adminsOnly == existing.adminsOnly &&
                    existing.members.all { old ->
                        incoming.members.any {
                            it.mailbox ==
                                old.mailbox
                        }
                    }
        }
        if (!allowed) return

        incoming.members.filter { it.mailbox != me }
            .forEach { Store.account.pin(it.mailbox, it.identityKey, introduced = true) }
        val known = incoming.members.map { member ->
            val name = Store.contact(member.mailbox)?.name
                ?: existing?.members?.find { it.mailbox == member.mailbox }?.name
                ?: member.name
            member.copy(name = name, verified = false, changedIdentity = null)
        }
        val shrunk = existing != null &&
            existing.members.any { old -> known.none { it.mailbox == old.mailbox } }
        val base = existing ?: incoming
        val merged = base.copy(
            name = incoming.name,
            admins = incoming.admins,
            members = known,
            adminsOnly = incoming.adminsOnly
        )
        Store.saveGroup(if (shrunk) rotated(merged) else merged)
        if (existing == null) notify(incoming.key)
    }

    fun recipients(chat: String): List<Contact> {
        val group = Store.group(chat) ?: return listOfNotNull(Store.contact(chat))
        return group.members.filter { it.mailbox != Store.account.mailbox }
    }

    private fun unkey(mailbox: String) = Store.groups.value
        .filter { mailbox in it.keyed }
        .forEach { Store.saveGroup(it.copy(keyed = it.keyed - mailbox)) }

    private fun write(
        header: JSONObject,
        payload: ByteArray,
        tag: String = "",
        delay: Long = 0
    ) {
        val after = if (delay > 0) "-after-${System.currentTimeMillis() + delay}" else ""
        val stamp = System.currentTimeMillis()
        val name = "%020d-%s%s%s".format(stamp, randomBytes(4).hex(), after, tag)
        Vault.write(
            File(outbox, name),
            header.toString().toByteArray() + '\n'.code.toByte() + payload
        )
        wake.trySend(Unit)
    }

    private fun queue(chat: String, json: JSONObject, bytes: ByteArray = ByteArray(0)) {
        val group = Store.group(chat)
        if (group != null) json.put("group", group.id)
        val header = JSONObject().put("id", json.optString("id")).put("chat", chat)
        val payload = encode(json, bytes)
        val kind = json.optString("kind")
        val tag = if (kind == "typing" || kind == "text") "-$kind-$chat" else ""
        if (kind in SYNCED) {
            val transcript = JSONObject().put("kind", "sent").put("chat", chat)
            syncOwn(transcript.put("inner", json), bytes)
        }
        if (group != null) return write(header.put("group", group.id), payload, tag)
        Store.contact(chat)?.let { write(header.put("to", it.mailbox), payload, tag) }
    }

    private fun queueTo(mailbox: String, json: JSONObject, delay: Long = 0) =
        write(JSONObject().put("to", mailbox), encode(json), delay = delay)

    fun sendText(
        chat: String,
        text: String,
        reply: String? = null,
        forwarded: Boolean = false,
        attachment: Pair<Attachment, ByteArray>? = null
    ) = launch {
        val now = System.currentTimeMillis()
        val timer = Store.settings.value.timer(chat)
        val message = Message(
            id = UUID.randomUUID().toString(),
            chat = chat,
            from = "",
            text = text,
            at = now,
            status = Status.Queued,
            reply = reply,
            forwarded = forwarded,
            attachment = attachment?.first,
            timer = timer,
            expireAt = if (timer > 0) now + timer * 1000L else 0
        )
        attachment?.let { (meta, bytes) -> Store.saveAttachment(meta.id, bytes) }
        Store.addMessage(message)
        val wire = attachment?.first?.let {
            JSONObject().put("name", it.name).put("voice", it.voice)
        }
        val json = JSONObject()
            .put("kind", "text")
            .put("id", message.id)
            .put("text", text)
            .putOpt("reply", reply)
            .put("forwarded", forwarded)
            .put("timer", timer)
            .putOpt("attachment", wire)
        queue(chat, json, attachment?.second ?: ByteArray(0))
    }

    fun forward(message: Message, chat: String) {
        val attachment = message.attachment?.let { meta ->
            Store.attachment(meta.id)?.let {
                meta.copy(id = UUID.randomUUID().toString()) to
                    it
            }
        }
        sendText(chat, message.text, forwarded = true, attachment = attachment)
    }

    fun react(message: Message, emoji: String) = launch {
        val me = Store.account.mailbox
        Store.changeMessage(message.chat, message.id) {
            val reactions = it.reactions - me
            it.copy(
                reactions = if (emoji.isEmpty()) {
                    reactions
                } else {
                    reactions +
                        (me to emoji)
                }
            )
        }
        val json = JSONObject().put("kind", "reaction").put("target", message.id)
        queue(message.chat, json.put("emoji", emoji))
    }

    fun edit(message: Message, text: String) = launch {
        Store.changeMessage(message.chat, message.id) {
            it.copy(text = text, edited = true)
        }
        val json = JSONObject().put(
            "kind",
            "edit"
        ).put("target", message.id).put("text", text)
        queue(message.chat, json)
    }

    fun delete(message: Message, everyone: Boolean) = launch {
        Store.deleteMessage(message)
        if (everyone && message.mine) {
            queue(
                message.chat,
                JSONObject().put("kind", "delete").put("target", message.id)
            )
        }
    }

    fun typing(chat: String) {
        val now = System.currentTimeMillis()
        if (!Store.settings.value.typing || now - lastTyping < 6_000) return
        lastTyping = now
        launch { queue(chat, JSONObject().put("kind", "typing")) }
    }

    fun markRead(chat: String) {
        val unread = Store.messages.value.filter {
            it.chat == chat &&
                it.status == Status.Received
        }
        if (unread.isEmpty()) return
        Store.messages.update { list ->
            list.map { if (it in unread) it.copy(status = Status.Read) else it }
        }
        Store.save()
        context.getSystemService(NotificationManager::class.java).cancel(chat, 1)
        if (!Store.settings.value.readReceipts) return
        launch {
            unread.groupBy { it.from }.forEach { (author, messages) ->
                receipt(author, chat, messages.map { it.id }, "read")
            }
        }
    }

    private fun receipt(author: String, chat: String, ids: List<String>, type: String) {
        Store.peer(author) ?: return
        val json = JSONObject()
            .put("kind", "receipt")
            .put("type", type)
            .put("ids", JSONArray(ids))
            .putOpt("group", Store.group(chat)?.id)
        queueTo(author, json, Random.nextLong(5_000, 60_000))
    }

    fun setTimer(chat: String, seconds: Int) = launch {
        Store.settings { it.copy(timers = it.timers + (chat to seconds)) }
        queue(chat, JSONObject().put("kind", "timer").put("seconds", seconds))
    }

    fun announceName() = launch {
        val settings = Store.settings.value
        val json = JSONObject()
            .put("kind", "profile")
            .put("name", settings.name)
            .put("server", settings.server.link)
        Store.contacts.value.forEach { queueTo(it.mailbox, json) }
    }

    fun shareGroup(group: Group, previous: List<Contact> = emptyList()) = launch {
        val removed = previous.any { old ->
            group.members.none { it.mailbox == old.mailbox }
        }
        Store.saveGroup(if (removed) rotated(group) else group)
        val me = Store.account.mailbox
        syncOwn(JSONObject().put("kind", "group").put("group", group.toJson()))
        val json = JSONObject().put("kind", "group").put("state", group.wire())
        (group.members + previous).map { it.mailbox }.distinct()
            .filter { it != me }
            .forEach { queueTo(it, json) }
    }

    fun leave(group: Group) = launch {
        queue(group.key, JSONObject().put("kind", "leave"))
        Store.deleteChat(group.key)
    }

    fun switchServer(server: Server) {
        val settings = Store.settings.value
        if (server == settings.server) return
        Store.settings { it.copy(server = server) }
        Store.account.clearCertificate()
        published.delete()
        announceName()
    }

    fun self() = Contact(
        Store.account.mailbox,
        Store.account.identityKey.serialize().base64(),
        Store.settings.value.name
    )

    private val linkFlags = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING

    fun inviteLink(): String {
        val json = JSONObject()
            .put("m", Store.account.mailbox)
            .put("k", Store.account.identityKey.serialize().base64())
            .put("t", Store.newInvite())
            .put("n", Store.settings.value.name)
        val server = Store.settings.value.server
        if (server != Server.DEFAULT) json.put("s", server.link)
        return "nacre-chat:" +
            Base64.encodeToString(json.toString().toByteArray(), linkFlags)
    }

    fun parseInvite(link: String): Invite? = runCatching {
        val encoded = link.trim().removePrefix("nacre-chat:").removePrefix("//")
        val json = JSONObject(String(Base64.decode(encoded, linkFlags)))
        val invite = Invite(
            json.getString("m"),
            json.getString("k"),
            json.getString("t"),
            clean(json.optString("n")),
            Server.parse(json.optString("s")) ?: Server.DEFAULT
        )
        require(isMailbox(invite.mailbox) && invite.mailbox != Store.account.mailbox)
        require(isMailbox(invite.token))
        IdentityKey(invite.identity.unbase64())
        invite
    }.getOrNull()

    fun safetyNumber(invite: Invite) = Store.account.safetyNumber(
        invite.mailbox,
        IdentityKey(invite.identity.unbase64())
    )

    fun conflicts(invite: Invite): Boolean {
        val pinned = Store.account.identity(invite.mailbox) ?: return false
        if (Store.account.introduced(invite.mailbox)) return false
        return pinned.serialize().base64() != invite.identity
    }

    fun accept(invite: Invite): Contact? {
        if (conflicts(invite)) return null
        val contact = Store.contact(invite.mailbox)
            ?: Contact(
                invite.mailbox,
                invite.identity,
                invite.name,
                server = invite.server
            )
        Store.account.pin(invite.mailbox, IdentityKey(invite.identity.unbase64()))
        Store.saveContact(contact)
        launch {
            syncOwn(JSONObject().put("kind", "contact").put("contact", contact.toJson()))
            val hello = JSONObject()
                .put("kind", "hello")
                .put("token", invite.token)
                .put("name", Store.settings.value.name)
                .put("server", Store.settings.value.server.link)
            queueTo(invite.mailbox, hello)
        }
        return contact
    }

    fun linkCode(token: String, key: ECKeyPair): String {
        val json = JSONObject()
            .put("t", token)
            .put("k", key.publicKey.serialize().base64())
            .put("n", clean(Build.MODEL))
        val server = Store.settings.value.server
        if (server != Server.DEFAULT) json.put("s", server.link)
        return "nacre-link:" +
            Base64.encodeToString(json.toString().toByteArray(), linkFlags)
    }

    fun parseLink(text: String): LinkRequest? = runCatching {
        val encoded = text.trim().removePrefix("nacre-link:")
        require(encoded != text.trim())
        val json = JSONObject(String(Base64.decode(encoded, linkFlags)))
        LinkRequest(
            json.getString("t").also { require(isMailbox(it)) },
            ECPublicKey(json.getString("k").unbase64()),
            clean(json.optString("n")).ifEmpty { "New device" },
            Server.parse(json.optString("s")) ?: Server.DEFAULT
        )
    }.getOrNull()

    fun link(request: LinkRequest) {
        val account = Store.account
        val password = randomBytes(32)
        val device = Api.registerDevice(account, sha256(password).hex())
        val settings = Store.settings.value
        val payload = account.linkPayload(device, password)
            .put("name", settings.name)
            .put("server", settings.server.link)
            .put("contacts", JSONArray(Store.contacts.value.map(Contact::toJson)))
            .put("groups", JSONArray(Store.groups.value.map(Group::toJson)))
        val aad = request.token.toByteArray()
        val sealed = request.key.seal(payload.toString().toByteArray(), LINK_INFO, aad)
        Api.provide(request.server, request.token, sealed)
        account.nameDevice(device, request.name)
        account.linked = true
    }

    fun unlink(device: Int) {
        val account = Store.account
        Api.unlink(account, device)
        account.dropDevice(account.mailbox, device)
        account.linked = Api.devices(account).size > 1
    }

    fun awaitLink(token: String, key: ECKeyPair): Boolean {
        val body = Api.collect(Store.settings.value.server, token) ?: return false
        val payload =
            JSONObject(String(key.privateKey.open(body, LINK_INFO, token.toByteArray())))
        stop()
        if (published.exists()) runCatching { Api.close(Store.account) }
        Store.link(payload)
        return true
    }

    fun trustNewKey(contact: Contact) = launch {
        val identity = contact.changedIdentity ?: return@launch
        val updated = contact.copy(
            identity = identity,
            changedIdentity = null,
            verified = false
        )
        Store.account.replaceIdentity(contact.mailbox, updated.identityKey)
        Store.saveContact(updated)
        unkey(contact.mailbox)
    }

    fun openApp(context: Context, chat: String?): PendingIntent =
        PendingIntent.getActivity(
            context,
            chat.hashCode(),
            ownIntent(context).putExtra("chat", chat),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun notify(chat: String) {
        if (chat in Store.settings.value.muted) return
        val settings = Store.settings.value
        val last = Store.messages.value.lastOrNull { it.chat == chat }
        val title = if (settings.reveal == Reveal.Nothing) "Chat" else Store.title(chat)
        val text = when (settings.reveal) {
            Reveal.Everything -> preview(last, Store.group(chat) != null)
            else -> ""
        }.ifEmpty { "New message" }
        val hidden = Notification.Builder(context, MESSAGES_CHANNEL)
            .setSmallIcon(R.drawable.ic_chat)
            .setContentTitle("Chat")
            .setContentText("New message")
            .build()
        val notification = Notification.Builder(context, MESSAGES_CHANNEL)
            .setSmallIcon(R.drawable.ic_chat)
            .setContentTitle(title)
            .setContentText(text)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(hidden)
            .setContentIntent(openApp(context, chat))
            .setAutoCancel(true)
            .build()
        context.getSystemService(
            NotificationManager::class.java
        ).notify(chat, 1, notification)
    }
}
