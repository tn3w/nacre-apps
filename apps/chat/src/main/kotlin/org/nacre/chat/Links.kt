package org.nacre.chat

import android.os.Build
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPublicKey

private const val INVITE = "nacre-chat:"
private const val LINK = "nacre-link:"
private const val LINK_INFO = "nacre-chat-link"
private const val FLAGS = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING

data class Invite(
    val mailbox: String,
    val identity: String,
    val token: String,
    val name: String,
    val server: Server = Server.DEFAULT
) {
    val identityKey get() = IdentityKey(identity.unbase64())
}

class LinkRequest(
    val token: String,
    val key: ECPublicKey,
    val name: String,
    val server: Server
)

object Links {
    private fun encode(prefix: String, json: JSONObject): String {
        val server = Store.settings.value.server
        if (server != Server.DEFAULT) json.put("s", server.link)
        return prefix + Base64.encodeToString(json.toString().toByteArray(), FLAGS)
    }

    private fun decode(encoded: String) =
        JSONObject(String(Base64.decode(encoded, FLAGS)))

    fun invite(): String = encode(
        INVITE,
        JSONObject()
            .put("m", Store.account.mailbox)
            .put("k", Store.account.identityKey.serialize().base64())
            .put("t", Store.newInvite())
            .put("n", Store.settings.value.name)
    )

    fun parseInvite(link: String): Invite? = runCatching {
        val json = decode(link.trim().removePrefix(INVITE).removePrefix("//"))
        val invite = Invite(
            json.getString("m"),
            json.getString("k"),
            json.getString("t"),
            clean(json.optString("n")),
            Server.of(json.optString("s"))
        )
        require(isMailbox(invite.mailbox) && invite.mailbox != Store.account.mailbox)
        require(isMailbox(invite.token))
        invite.identityKey
        invite
    }.getOrNull()

    fun safetyNumber(invite: Invite) =
        Store.account.safetyNumber(invite.mailbox, invite.identityKey)

    fun conflicts(invite: Invite): Boolean {
        val pinned = Store.account.identity(invite.mailbox) ?: return false
        if (Store.account.introduced(invite.mailbox)) return false
        return pinned.serialize().base64() != invite.identity
    }

    fun linkCode(token: String, key: ECKeyPair): String = encode(
        LINK,
        JSONObject()
            .put("t", token)
            .put("k", key.publicKey.serialize().base64())
            .put("n", clean(Build.MODEL))
    )

    fun parseLink(text: String): LinkRequest? = runCatching {
        val encoded = text.trim().removePrefix(LINK)
        require(encoded != text.trim())
        val json = decode(encoded)
        LinkRequest(
            json.getString("t").also { require(isMailbox(it)) },
            ECPublicKey(json.getString("k").unbase64()),
            clean(json.optString("n")).ifEmpty { "New device" },
            Server.of(json.optString("s"))
        )
    }.getOrNull()

    fun link(request: LinkRequest) {
        check(!Store.settings.value.lockdown) { "Blocked by Lockdown Mode" }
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
        Store.groups.value.forEach { Store.saveGroup(it.rotated()) }
    }

    fun awaitLink(token: String, key: ECKeyPair): Boolean {
        val body = Api.collect(Store.settings.value.server, token) ?: return false
        val opened = key.privateKey.open(body, LINK_INFO, token.toByteArray())
        Sync.stop()
        if (Sync.published.exists()) runCatching { Api.close(Store.account) }
        Store.link(JSONObject(String(opened)))
        return true
    }
}
