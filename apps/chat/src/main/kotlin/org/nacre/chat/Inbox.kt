package org.nacre.chat

import android.webkit.MimeTypeMap
import java.util.UUID
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import org.signal.libsignal.metadata.ProtocolDuplicateMessageException
import org.signal.libsignal.metadata.ProtocolException

private const val HISTORY_BATCH = 400_000

private val UNAPPROVED = setOf("text", "receipt", "typing", "reaction")

object Inbox {
    private var acknowledged: String? = null
    private val retried = mutableMapOf<String, Long>()

    fun receiveAll() {
        val account = Store.account
        while (true) {
            val wait = if (Store.online.value) 25 else 0
            val reply = Api.receive(account, acknowledged, wait)
            acknowledged = null
            if (!Store.online.value) Sync.launch { Api.prepare() }
            Store.online.value = true
            if (reply.code == 401 && !account.primary) return unlinked()
            if (reply.code == 404) return Sync.publishKeys()
            listOf("pre-keys", "kyber-keys")
                .mapNotNull { reply.headers[it]?.toIntOrNull() }
                .minOrNull()
                ?.let { Sync.serverKeys = it }
            if (reply.code == 204) return
            val id = reply.headers["message-id"]?.takeIf(::isMailbox) ?: return
            runCatching { handle(reply.body) }
            acknowledged = id
        }
    }

    private fun unlinked() {
        Store.unlinked.value = true
        Sync.stop()
    }

    private fun handle(sealed: ByteArray) {
        val account = Store.account
        val opened = try {
            account.open(sealed, ::rootsFor)
        } catch (duplicate: ProtocolDuplicateMessageException) {
            return
        } catch (failure: ProtocolException) {
            return undecryptable(mailboxOf(failure.sender))
        }
        val sender = mailboxOf(opened.result.senderUuid)
        val (json, bytes) = Sync.decode(Sync.unpad(opened.result.paddedMessage))
        if (sender == account.mailbox) return synced(json, bytes)
        if (sender in Store.settings.value.blocked) return
        if (!Store.known(sender)) return stranger(sender, json, opened.root)
        val seen = account.seenIdentity(sender)
        seen?.let { Sync.keyChanged(sender, it) }
        val approved = seen == null || seen == account.identity(sender)
        if (!approved && json.optString("kind") !in UNAPPROVED) return
        val groupId = opened.result.groupId.orElse(null)?.hex()
        dispatch(sender, opened.result.deviceId, json, bytes, groupId)
    }

    private fun rootsFor(uuid: String): List<String> {
        val own = Store.settings.value.server.root
        val mailbox = mailboxOf(uuid)
        if (mailbox == Store.account.mailbox) return listOf(own)
        Store.peer(mailbox)?.let { return listOf(it.server.root) }
        val known = Store.contacts.value.map { it.server.root } +
            Store.groups.value.flatMap { group -> group.members.map { it.server.root } }
        return (listOf(own) + known).distinct()
    }

    private fun synced(json: JSONObject, bytes: ByteArray) {
        if (!Store.account.linked) Store.account.linked = true
        when (json.optString("kind")) {
            "sent" -> sent(json.getString("chat"), json.getJSONObject("inner"), bytes)

            "contact" -> learnContact(Contact.fromJson(json.getJSONObject("contact")))

            "group" -> learnGroup(Group.fromJson(json.getJSONObject("group")))

            "history" -> history(json.getJSONArray("messages"))

            "request" -> if (Store.account.primary) sendHistory()

            "file" -> json.optString("id").takeIf(::isUuid)?.let {
                Store.saveAttachment(it, bytes)
            }
        }
    }

    private fun learnContact(contact: Contact) {
        if (Store.contact(contact.mailbox) != null) return
        Store.account.pin(contact.mailbox, contact.identityKey)
        Store.saveContact(contact)
    }

    private fun pinMembers(group: Group) = group.members
        .filter { it.mailbox != Store.account.mailbox }
        .forEach { Store.account.pin(it.mailbox, it.identityKey, introduced = true) }

    private fun learnGroup(group: Group) {
        pinMembers(group)
        val local = Store.group(group.key)
        val members = group.members.map { it.mailbox }.toSet()
        if (local == null || local.members.map { it.mailbox }.toSet() != members) {
            return Store.saveGroup(group.rotated())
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
            "reaction" -> react(chat, target, Store.account.mailbox, json)
            "edit" -> own?.let { edit(chat, target, json) }
            "delete" -> own?.let(Store::deleteMessage)
            "timer" -> timer(chat, json)
            "leave" -> Store.deleteChat(chat)
        }
    }

    private fun history(messages: JSONArray) {
        val chats = Store.chats()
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
            Sync.syncOwn(JSONObject().put("kind", "history").put("messages", batch))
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
            Sync.syncOwn(JSONObject().put("kind", "file").put("id", attachment.id), bytes)
        }
    }

    private fun stranger(sender: String, json: JSONObject, root: String) {
        val account = Store.account
        val identity = account.seenIdentity(sender)
        val vouched = Server.of(json.optString("server")).root == root
        val invited = json.optString("kind") == "hello" && vouched &&
            Store.redeem(json.optString("token"))
        if (!invited || identity == null) return account.forget(sender)
        account.pin(sender, identity)
        val name = clean(json.optString("name"))
        val server = Server.of(json.optString("server"))
        val contact =
            Contact(sender, identity.serialize().base64(), name, server = server)
        Store.saveContact(contact)
        Sync.syncOwn(JSONObject().put("kind", "contact").put("contact", contact.toJson()))
        notifyMessage(Sync.context, sender)
    }

    private fun undecryptable(sender: String) {
        if (Store.contact(sender) == null) return
        val now = System.currentTimeMillis()
        if (now - (retried[sender] ?: 0) > 3_600_000) {
            retried[sender] = now
            Store.account.resetSession(sender)
            Sync.queueTo(sender, JSONObject().put("kind", "retry"))
        }
        val message = Message(
            id = UUID.randomUUID().toString(),
            chat = sender,
            from = sender,
            text = "A message could not be decrypted",
            at = now,
            status = Status.Read
        )
        Store.addMessage(message)
    }

    private fun chatOf(sender: String, json: JSONObject, groupId: String?): String? {
        val id = groupId ?: json.optString("group").ifEmpty { null }
        if (id == null) return sender.takeIf { Store.contact(it) != null }
        val group = Store.group("g:$id") ?: return null
        return group.key.takeIf { group.has(sender) }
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
        val target = json.optString("target")
        val owned = Store.message(chat, target)?.takeIf { it.from == sender }
        when (kind) {
            "text" -> receiveText(sender, chat, json, bytes)

            "receipt" -> receipt(chat, json)

            "typing" -> Store.typing.update {
                it +
                    (chat to System.currentTimeMillis() + 8_000)
            }

            "reaction" -> react(chat, target, sender, json)

            "edit" -> owned?.let { edit(chat, target, json) }

            "delete" -> owned?.let { deleted(it) }

            "senderkey" -> if (groupId == null && chat.startsWith("g:")) {
                Store.account.acceptSenderKey(
                    sender,
                    device,
                    json.getString("key").unbase64()
                )
                rename(sender, json)
            }

            "leave" -> Store.group(chat)?.let { left(it, sender) }

            "timer" -> if (Store.group(chat)?.admins?.contains(sender) != false) {
                timer(chat, json)
            }

            "retry" -> Sync.unkey(sender)

            "call" -> if (chat == sender) Calls.offered(Sync.context, sender, json)

            "answer" -> if (chat == sender) Calls.answered(sender, json)

            "hangup", "busy", "decline" -> Calls.signaled(Sync.context, sender, json)

            "profile", "hello" -> {
                rename(sender, json)
                moved(sender, json)
            }
        }
    }

    private fun edit(chat: String, target: String, json: JSONObject) {
        val text = json.optString("text").take(20_000)
        Store.changeMessage(chat, target) { it.copy(text = text, edited = true) }
    }

    private fun deleted(message: Message) {
        Store.deleteAttachment(message)
        Store.changeMessage(message.chat, message.id) {
            it.copy(text = "", attachment = null, deleted = true)
        }
    }

    private fun timer(chat: String, json: JSONObject) {
        val seconds = json.optInt("seconds").takeIf { it in TIMERS } ?: return
        Store.setTimer(chat, seconds)
    }

    private fun left(group: Group, sender: String) {
        val members = group.members.filter { it.mailbox != sender }
        Store.saveGroup(
            group.copy(members = members, admins = group.admins - sender).rotated()
        )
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
        Store.groups.value.filter { it.has(sender) }.forEach { group ->
            val members = group.members.map {
                val unnamed = it.mailbox == sender && it.name.isBlank()
                if (unnamed) it.copy(name = name) else it
            }
            Store.saveGroup(group.copy(members = members))
        }
    }

    private fun react(chat: String, target: String, sender: String, json: JSONObject) {
        Store.message(chat, target) ?: return
        val emoji = json.optString("emoji").take(16)
        Store.changeMessage(chat, target) { it.reacted(sender, emoji) }
    }

    private fun ByteArray.startsWith(magic: String, offset: Int = 0) =
        size >= offset + magic.length &&
            String(copyOfRange(offset, offset + magic.length), Charsets.ISO_8859_1) ==
            magic

    private fun localMime(name: String, voice: Boolean, bytes: ByteArray): String {
        if (voice) return "audio/ogg"
        if (bytes.startsWith("RIFF") && bytes.startsWith("WEBP", 8)) return "image/webp"
        if (bytes.startsWith("ftyp", 4)) return "video/mp4"
        val extension = name.substringAfterLast(".", "").lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
        val media =
            mime == null || mime.startsWith("image/") || mime.startsWith("video/") ||
                mime.startsWith("audio/")
        val unsafe = media || "html" in mime || "svg" in mime || "xml" in mime ||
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
        val attachment = json.optJSONObject("attachment")?.takeIf {
            bytes.isNotEmpty()
        }?.let {
            val name = clean(it.optString("name")).ifEmpty { "file" }
            val voice = it.optBoolean("voice") && bytes.startsWith("OggS")
            Attachment(
                UUID.randomUUID().toString(),
                name,
                localMime(name, voice, bytes),
                bytes.size,
                voice
            )
        }
        val message = Sync.message(chat, from, json, status, attachment) ?: return null
        attachment?.let { Store.saveAttachment(it.id, bytes) }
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
            Sync.receipt(sender, chat, listOf(message.id), "delivered")
        }
        if (Store.visible.value != chat || !Sync.foreground) {
            return notifyMessage(Sync.context, chat)
        }
        Sync.markRead(chat)
        if (Store.settings.value.chatSounds) chime()
    }

    private fun receipt(chat: String, json: JSONObject) {
        val read = json.optString("type") == "read"
        val status = if (read) Status.Read else Status.Delivered
        json.optJSONArray("ids")?.strings().orEmpty().take(100).forEach { id ->
            Store.changeMessage(chat, id) {
                val upgrade = it.mine && it.status.ordinal < status.ordinal
                if (upgrade) it.copy(status = status) else it
            }
        }
    }

    private fun receiveGroup(sender: String, state: JSONObject) {
        val incoming = runCatching { Group.fromJson(state) }.getOrNull() ?: return
        val existing = Store.group(incoming.key)
        val me = Store.account.mailbox
        if (!incoming.has(me)) {
            val removed = existing?.takeIf { sender in it.admins } ?: return
            val remaining = removed.members.filter { it.mailbox != me }
            return Store.saveGroup(removed.copy(members = remaining))
        }
        val conflicting = incoming.members.any { member ->
            val pinned = Store.account.identity(member.mailbox)
            pinned != null && pinned != member.identityKey
        }
        if (conflicting || !allowed(sender, incoming, existing)) return

        pinMembers(incoming)
        val known = incoming.members.map { member ->
            val name = Store.contact(member.mailbox)?.name
                ?: existing?.members?.find { it.mailbox == member.mailbox }?.name
                ?: member.name
            member.copy(name = name, verified = false, changedIdentity = null)
        }
        val shrunk = existing != null &&
            existing.members.any { old -> known.none { it.mailbox == old.mailbox } }
        val merged = (existing ?: incoming).copy(
            name = incoming.name,
            admins = incoming.admins,
            members = known,
            adminsOnly = incoming.adminsOnly
        )
        Store.saveGroup(if (shrunk) merged.rotated() else merged)
        if (existing == null) notifyMessage(Sync.context, incoming.key)
    }

    private fun allowed(sender: String, incoming: Group, existing: Group?) = when {
        existing == null -> Store.contact(sender) != null && sender in incoming.admins

        sender in existing.admins -> true

        existing.adminsOnly -> false

        else ->
            incoming.admins == existing.admins &&
                incoming.adminsOnly == existing.adminsOnly &&
                existing.members.all { incoming.has(it.mailbox) }
    }
}
