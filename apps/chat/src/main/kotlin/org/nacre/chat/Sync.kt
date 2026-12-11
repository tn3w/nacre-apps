package org.nacre.chat

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ApplicationInfo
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
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.UntrustedIdentityException

const val MAX_ATTACHMENT = 896 shl 10
val TIMERS = setOf(0, 300, 3600, 86_400, 604_800)
private const val MIN_BUCKET = 4096
private const val RETRY = 400L
private const val GIVE_UP = 86_400_000L
private const val REPUBLISH = 3_600_000L
private val SYNCED = setOf("text", "reaction", "edit", "delete", "timer", "leave")

@SuppressLint("StaticFieldLeak")
object Sync {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var sealOverhead = 512
    private var jobs = emptyList<Job>()
    private var lastTyping = 0L
    var serverKeys: Int? = null
    lateinit var context: Context
    private val outbox get() = File(context.filesDir, "outbox")
    val published get() = File(context.filesDir, "published")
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
        if (demo(context)) return run { Store.online.value = true }
        val restored = File(context.filesDir, "restored")
        if (restored.delete()) {
            Store.groups.value.forEach {
                Store.saveGroup(it.rotated())
            }
        }
        Tor.start(context)
        jobs = listOf(
            loop({ RETRY }, reports = true) {
                Inbox.receiveAll()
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

    fun publishKeys() {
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

    fun unpad(padded: ByteArray): ByteArray {
        val end = padded.indexOfLast { it != 0.toByte() }
        require(end >= 0 && padded[end] == 0x80.toByte())
        return padded.copyOf(end)
    }

    private fun encode(json: JSONObject, bytes: ByteArray = ByteArray(0)): ByteArray {
        val raw = json.toString().toByteArray()
        return ByteBuffer.allocate(4 + raw.size + bytes.size)
            .putInt(raw.size).put(raw).put(bytes).array()
    }

    fun decode(payload: ByteArray): Pair<JSONObject, ByteArray> {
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
        val me = Store.account.mailbox
        val members = stored.members.map { it.mailbox }.filter { it != me }
        if (members.isEmpty()) return
        val (ready, unready) = members.partition {
            runCatching { ensureSessions(it) }.isSuccess
        }
        unready.forEach { write(JSONObject().put("to", it), payload) }
        if (ready.isEmpty()) return
        val group = distributeSenderKey(stored, ready)
        ready.groupBy(::serverOf).forEach { (server, recipients) ->
            val addresses = recipients.flatMap { member ->
                Store.account.devices(member).map { address(member, it) }
            }
            val sealed = Store.account.sealGroup(
                UUID.fromString(group.distribution),
                group.id.unhex(),
                addresses,
                pad(payload)
            )
            Api.deliverMany(server, sealed, recipients.size)
                .filter { it in recipients }
                .forEach { deliver(it, payload) }
        }
    }

    private fun serverOf(mailbox: String) = when (mailbox) {
        Store.account.mailbox -> Store.settings.value.server
        else -> Store.peer(mailbox)?.server ?: Server.DEFAULT
    }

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
            val superseded = it.name.substringAfter("-typing-", "") in texts
            if (superseded) it.delete() else sendItem(it)
        }
    }

    private fun cover() {
        val cover = Store.settings.value.effective.cover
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
        val to = header.optString("to")

        try {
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
        } catch (error: IOException) {
            if (error !is ServerError && !Store.online.value) throw error
            return retry(file, chat, messageId)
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

    fun keyChanged(mailbox: String, identity: IdentityKey) {
        val contact = Store.contact(mailbox) ?: return
        if (contact.identityKey == identity) return
        val changed = identity.serialize().base64()
        Store.saveContact(contact.copy(verified = false, changedIdentity = changed))
    }

    fun unkey(mailbox: String) = Store.groups.value
        .filter { mailbox in it.keyed }
        .forEach { Store.saveGroup(it.copy(keyed = it.keyed - mailbox)) }

    private fun write(
        header: JSONObject,
        payload: ByteArray,
        tag: String = "",
        delay: Long = 0
    ) {
        val now = System.currentTimeMillis()
        val after = if (delay > 0) "-after-${now + delay}" else ""
        val name = "%020d-%s%s%s".format(now, randomBytes(4).hex(), after, tag)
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

    fun queueTo(mailbox: String, json: JSONObject, delay: Long = 0) =
        write(JSONObject().put("to", mailbox), encode(json), delay = delay)

    fun syncOwn(json: JSONObject, bytes: ByteArray = ByteArray(0)) {
        if (!Store.account.linked) return
        write(JSONObject().put("to", Store.account.mailbox), encode(json, bytes))
    }

    fun message(
        chat: String,
        from: String,
        json: JSONObject,
        status: Status,
        attachment: Attachment?
    ): Message? {
        val id = json.optString("id").takeIf { it.length in 1..64 } ?: return null
        if (Store.message(chat, id) != null) return null
        val now = System.currentTimeMillis()
        val timer = json.optInt("timer").takeIf { it in TIMERS } ?: 0
        return Message(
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
    }

    fun sendText(
        chat: String,
        text: String,
        reply: String? = null,
        forwarded: Boolean = false,
        attachment: Pair<Attachment, ByteArray>? = null
    ) = launch {
        val wire = attachment?.first?.let {
            JSONObject().put("name", it.name).put("voice", it.voice)
        }
        val json = JSONObject()
            .put("kind", "text")
            .put("id", UUID.randomUUID().toString())
            .put("text", text)
            .putOpt("reply", reply)
            .put("forwarded", forwarded)
            .put("timer", Store.settings.value.effective.timer(chat))
            .putOpt("attachment", wire)
        val message =
            message(chat, "", json, Status.Queued, attachment?.first) ?: return@launch
        attachment?.let { (meta, bytes) -> Store.saveAttachment(meta.id, bytes) }
        Store.addMessage(message)
        queue(chat, json, attachment?.second ?: ByteArray(0))
    }

    fun forward(message: Message, chat: String) {
        val attachment = message.attachment?.let { meta ->
            val bytes = Store.attachment(meta.id) ?: return@let null
            meta.copy(id = UUID.randomUUID().toString()) to bytes
        }
        sendText(chat, message.text, forwarded = true, attachment = attachment)
    }

    fun react(message: Message, emoji: String) = launch {
        val me = Store.account.mailbox
        Store.changeMessage(message.chat, message.id) { it.reacted(me, emoji) }
        val json = JSONObject().put("kind", "reaction").put("target", message.id)
        queue(message.chat, json.put("emoji", emoji))
    }

    fun edit(message: Message, text: String) = launch {
        Store.changeMessage(message.chat, message.id) {
            it.copy(text = text, edited = true)
        }
        val json = JSONObject().put("kind", "edit").put("target", message.id)
        queue(message.chat, json.put("text", text))
    }

    fun delete(message: Message, everyone: Boolean) = launch {
        Store.deleteMessage(message)
        if (!everyone || !message.mine) return@launch
        queue(message.chat, JSONObject().put("kind", "delete").put("target", message.id))
    }

    fun typing(chat: String) {
        val now = System.currentTimeMillis()
        if (!Store.settings.value.effective.typing || now - lastTyping < 6_000) return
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
        if (!Store.settings.value.effective.readReceipts) return
        launch {
            unread.groupBy { it.from }.forEach { (author, messages) ->
                receipt(author, chat, messages.map { it.id }, "read")
            }
        }
    }

    fun receipt(author: String, chat: String, ids: List<String>, type: String) {
        Store.peer(author) ?: return
        val json = JSONObject()
            .put("kind", "receipt")
            .put("type", type)
            .put("ids", JSONArray(ids))
            .putOpt("group", Store.group(chat)?.id)
        queueTo(author, json, Random.nextLong(5_000, 60_000))
    }

    fun setTimer(chat: String, seconds: Int) = launch {
        Store.setTimer(chat, seconds)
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
        val removed = previous.any { !group.has(it.mailbox) }
        Store.saveGroup(if (removed) group.rotated() else group)
        syncOwn(JSONObject().put("kind", "group").put("group", group.toJson()))
        val json = JSONObject().put("kind", "group").put("state", group.wire())
        ((group.members + previous).map { it.mailbox }.distinct() - Store.account.mailbox)
            .forEach { queueTo(it, json) }
    }

    fun leave(group: Group) = launch {
        queue(group.key, JSONObject().put("kind", "leave"))
        Store.deleteChat(group.key)
    }

    fun switchServer(server: Server) {
        if (server == Store.settings.value.server) return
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

    fun accept(invite: Invite): Contact? {
        if (Links.conflicts(invite)) return null
        val contact = Store.contact(invite.mailbox)
            ?: Contact(
                invite.mailbox,
                invite.identity,
                invite.name,
                server = invite.server
            )
        Store.account.pin(invite.mailbox, invite.identityKey)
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
}

private fun demo(context: Context): Boolean {
    val debuggable =
        context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    return debuggable && File(context.filesDir, "demo").exists()
}
