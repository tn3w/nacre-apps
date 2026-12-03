package org.nacre.authenticator

import java.security.SecureRandom
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

data class Entry(
    val id: String = UUID.randomUUID().toString(),
    val title: String = "",
    val username: String = "",
    val password: String = "",
    val url: String = "",
    val notes: String = "",
    val group: String = "",
    val otp: Token? = null,
    val passkey: Passkey? = null
) {
    val label get() = title.ifBlank { otp?.label.orEmpty() }.ifBlank { "Unnamed" }

    fun matches(query: String) = listOf(title, username, url, group, otp?.label.orEmpty())
        .any { it.contains(query.trim(), ignoreCase = true) }

    companion object {
        fun of(token: Token) =
            Entry(title = token.issuer, username = token.name, otp = token)
    }
}

data class Vault(
    val entries: List<Entry> = emptyList(),
    val keePassPassword: String? = null
) {
    fun toJson(): String = JSONObject()
        .put("entries", JSONArray(entries.map(::entryJson)))
        .put("keePassPassword", keePassPassword)
        .toString()

    fun merge(added: List<Entry>): Vault {
        val fresh = fresh(added).associateBy { it.id }
        val updated = entries.map { old ->
            fresh[old.id]?.let { keepCounter(old, it) } ?: old
        }
        val ids = entries.map { it.id }.toSet()
        return copy(entries = updated + fresh.values.filter { it.id !in ids })
    }

    fun replacedBy(added: List<Entry>): Int {
        val ids = entries.map { it.id }.toSet()
        return fresh(added).distinctBy { it.id }.count { it.id in ids }
    }

    private fun fresh(added: List<Entry>): List<Entry> {
        val known = entries.map { it.copy(id = "") }
        return added.filter { it.copy(id = "") !in known }
    }

    companion object {
        fun fromJson(json: String): Vault {
            val vault = JSONObject(json)
            val entries = vault.getJSONArray("entries")
            val list = List(entries.length()) { entry(entries.getJSONObject(it)) }
            return Vault(
                list.distinctBy { it.id },
                vault.optString("keePassPassword").ifEmpty { null }
            )
        }
    }
}

private fun keepCounter(old: Entry, new: Entry): Entry {
    val counter = old.otp?.counter ?: return new
    val token = new.otp?.takeIf { it.counterBased && it.counter < counter } ?: return new
    return new.copy(otp = token.copy(counter = counter))
}

private fun entryJson(entry: Entry) = JSONObject()
    .put("id", entry.id)
    .put("title", entry.title)
    .put("username", entry.username)
    .put("password", entry.password)
    .put("url", entry.url)
    .put("notes", entry.notes)
    .put("group", entry.group)
    .put("otp", entry.otp?.uri())
    .put("passkey", entry.passkey?.let { JSONObject(passkeyFields(it).toMap()) })

private fun entry(json: JSONObject) = Entry(
    id = json.getString("id"),
    title = json.optString("title"),
    username = json.optString("username"),
    password = json.optString("password"),
    url = json.optString("url"),
    notes = json.optString("notes"),
    group = json.optString("group"),
    otp = parseUri(json.optString("otp")),
    passkey = json.optJSONObject("passkey")?.let { passkey ->
        passkeyOf(passkey.keys().asSequence().associateWith(passkey::getString))
    }
)

val CHARACTER_CLASSES = mapOf(
    "a-z" to "abcdefghijklmnopqrstuvwxyz",
    "A-Z" to "ABCDEFGHIJKLMNOPQRSTUVWXYZ",
    "0-9" to "0123456789",
    "!#%" to "!#$%&()*+,-./:;<=>?@[]^_{|}~"
)

fun generatePassword(length: Int, classes: Collection<String>): String {
    val pools = classes.map(CHARACTER_CLASSES::getValue)
    require(pools.isNotEmpty() && length >= pools.size)

    val random = SecureRandom()
    val all = pools.joinToString("")
    val required = pools.map { it[random.nextInt(it.length)] }
    val rest = List(length - pools.size) { all[random.nextInt(all.length)] }
    return (required + rest).shuffled(random).joinToString("")
}
