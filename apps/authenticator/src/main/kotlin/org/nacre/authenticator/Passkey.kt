package org.nacre.authenticator

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.URI
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

data class Passkey(
    val credentialId: String,
    val privateKeyPem: String,
    val rpId: String,
    val username: String,
    val userHandle: String,
    val origin: String = ""
) {
    val app get() = origin.startsWith(APK_KEY_HASH)
}

class ExcludedCredentialException : Exception("A passkey for this account already exists")

class UnsupportedAlgorithmException : Exception("Only ES256 passkeys are supported")

const val APK_KEY_HASH = "android:apk-key-hash:"

private const val MAX_REQUEST_CHARS = 64 shl 10
private const val ES256 = -7
private const val CREDENTIAL_ID_BYTES = 32
private const val USER_PRESENT = 0x01
private const val USER_VERIFIED = 0x04
private const val BACKUP_ELIGIBLE = 0x08
private const val BACKED_UP = 0x10
private const val ATTESTED = 0x40
private const val ASSERTION_FLAGS =
    USER_PRESENT or USER_VERIFIED or BACKUP_ELIGIBLE or BACKED_UP
private val AAGUID = ByteArray(16)

private val PASSKEY_FIELDS = listOf(
    "KPEX_PASSKEY_CREDENTIAL_ID",
    "KPEX_PASSKEY_PRIVATE_KEY_PEM",
    "KPEX_PASSKEY_RELYING_PARTY",
    "KPEX_PASSKEY_USERNAME",
    "KPEX_PASSKEY_USER_HANDLE"
)

private const val ORIGIN_FIELD = "NACRE_PASSKEY_ORIGIN"

fun passkeyOf(fields: Map<String, String>): Passkey? {
    val (id, pem, rp, username, handle) = PASSKEY_FIELDS.map { fields[it].orEmpty() }
    if (id.isEmpty() || pem.isEmpty() || rp.isEmpty()) return null
    return Passkey(id, pem, rp, username, handle, fields[ORIGIN_FIELD].orEmpty())
}

fun passkeyFields(passkey: Passkey): List<Pair<String, String>> {
    val values = with(passkey) {
        listOf(credentialId, privateKeyPem, rpId, username, userHandle)
    }
    val origin = listOf(ORIGIN_FIELD to passkey.origin).filter { it.second.isNotEmpty() }
    return PASSKEY_FIELDS.zip(values) + origin
}

fun base64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding()
    .encodeToString(bytes)

fun sha256(bytes: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(bytes)

fun rpIdMatchesOrigin(origin: String, rpId: String): Boolean {
    val uri = runCatching { URI(origin) }.getOrNull() ?: return false
    val host = uri.host?.lowercase() ?: return false
    val relyingParty = rpId.lowercase()
    val secure = uri.scheme == "https" || uri.scheme == "http" && host == "localhost"
    if (!secure) return false
    if (host == relyingParty) return true

    val ipAddress = ':' in relyingParty || relyingParty.all { it.isDigit() || it == '.' }
    return !ipAddress && '.' in relyingParty && host.endsWith(".$relyingParty")
}

object Cbor {
    fun encode(value: Any): ByteArray =
        ByteArrayOutputStream().also { write(it, value) }.toByteArray()

    private fun write(output: ByteArrayOutputStream, value: Any) {
        when (value) {
            is Int -> integer(output, value.toLong())
            is Long -> integer(output, value)
            is Boolean -> output.write(if (value) 0xf5 else 0xf4)
            is ByteArray -> bytes(output, 2, value)
            is String -> bytes(output, 3, value.toByteArray())
            is List<*> -> {
                head(output, 4, value.size.toLong())
                value.forEach { write(output, it!!) }
            }
            is Map<*, *> -> {
                head(output, 5, value.size.toLong())
                value.forEach { (key, item) ->
                    write(output, key!!)
                    write(output, item!!)
                }
            }
            else -> throw IllegalArgumentException("Unsupported CBOR value")
        }
    }

    private fun bytes(output: ByteArrayOutputStream, major: Int, bytes: ByteArray) {
        head(output, major, bytes.size.toLong())
        output.write(bytes)
    }

    private fun integer(output: ByteArrayOutputStream, value: Long) =
        if (value >= 0) head(output, 0, value) else head(output, 1, -1 - value)

    private fun head(output: ByteArrayOutputStream, major: Int, value: Long) {
        val type = major shl 5
        val (marker, size) = when {
            value < 24 -> return output.write(type or value.toInt())
            value < 0x100 -> 24 to 1
            value < 0x10000 -> 25 to 2
            value < 0x100000000 -> 26 to 4
            else -> 27 to 8
        }
        output.write(type or marker)
        val bytes = ByteBuffer.allocate(8).putLong(value).array()
        output.write(bytes, 8 - size, size)
    }
}

fun authenticatorData(rpId: String, flags: Int, attested: ByteArray = ByteArray(0)) =
    sha256(rpId.toByteArray()) + flags.toByte() + ByteArray(4) + attested

fun clientData(type: String, challenge: String, origin: String) =
    "{\"type\":\"$type\",\"challenge\":${jsonString(challenge)}," +
        "\"origin\":${jsonString(origin)},\"crossOrigin\":false}"

private const val QUOTE = '\"'
private const val BACKSLASH = '\\'

private fun jsonString(text: String) = buildString {
    append(QUOTE)
    text.forEach { char ->
        when {
            char == QUOTE || char == BACKSLASH -> append(BACKSLASH).append(char)
            char < ' ' -> append("\\u%04x".format(char.code))
            else -> append(char)
        }
    }
    append(QUOTE)
}

private fun request(json: String): JSONObject {
    require(json.length <= MAX_REQUEST_CHARS)
    return JSONObject(json)
}

private fun credentialIds(array: JSONArray?) =
    List(array?.length() ?: 0) { array!!.getJSONObject(it).getString("id") }.toSet()

private fun checkOrigin(origin: String, rpId: String) =
    require(origin.startsWith(APK_KEY_HASH) || rpIdMatchesOrigin(origin, rpId))

private fun coseKey(key: ECPublicKey) = Cbor.encode(
    mapOf(
        1 to 2,
        3 to ES256,
        -1 to 1,
        -2 to coordinate(key.w.affineX),
        -3 to coordinate(key.w.affineY)
    )
)

private fun coordinate(value: BigInteger): ByteArray {
    val bytes = value.toByteArray().takeLast(32).toByteArray()
    return ByteArray(32 - bytes.size) + bytes
}

private fun pem(key: PrivateKey): String {
    val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(key.encoded)
    return "-----BEGIN PRIVATE KEY-----\n$body\n-----END PRIVATE KEY-----"
}

private fun privateKey(pem: String): PrivateKey {
    val body = pem.lines().filterNot { it.startsWith("-----") }.joinToString("")
    val spec = PKCS8EncodedKeySpec(Base64.getMimeDecoder().decode(body))
    return KeyFactory.getInstance("EC").generatePrivate(spec)
}

data class CreatedPasskey(
    val passkey: Passkey,
    val authData: ByteArray,
    val publicKey: ByteArray
)

fun createPasskey(
    rpId: String,
    username: String,
    userHandle: String,
    origin: String
): CreatedPasskey {
    val generator = KeyPairGenerator.getInstance("EC")
    generator.initialize(ECGenParameterSpec("secp256r1"))
    val keyPair = generator.generateKeyPair()
    val credentialId = ByteArray(CREDENTIAL_ID_BYTES).also(SecureRandom()::nextBytes)
    val length = byteArrayOf(0, CREDENTIAL_ID_BYTES.toByte())
    val publicKey = coseKey(keyPair.public as ECPublicKey)
    val attested = AAGUID + length + credentialId + publicKey
    val authData = authenticatorData(rpId, ASSERTION_FLAGS or ATTESTED, attested)
    val passkey = Passkey(
        credentialId = base64Url(credentialId),
        privateKeyPem = pem(keyPair.private),
        rpId = rpId,
        username = username,
        userHandle = userHandle,
        origin = origin
    )
    return CreatedPasskey(passkey, authData, keyPair.public.encoded)
}

fun sign(passkey: Passkey, clientDataHash: ByteArray): Pair<ByteArray, ByteArray> {
    val authData = authenticatorData(passkey.rpId, ASSERTION_FLAGS)
    val signer = Signature.getInstance("SHA256withECDSA")
    signer.initSign(privateKey(passkey.privateKeyPem))
    signer.update(authData + clientDataHash)
    return authData to signer.sign()
}

object WebAuthn {
    fun register(
        json: String,
        origin: String,
        existing: List<Passkey>
    ): Pair<Passkey, String> {
        val request = request(json)
        val rpId = request.getJSONObject("rp").getString("id")
        checkOrigin(origin, rpId)
        val parameters = request.getJSONArray("pubKeyCredParams")
        val algorithms = List(parameters.length()) {
            parameters.getJSONObject(it).optInt("alg")
        }
        if (ES256 !in algorithms) throw UnsupportedAlgorithmException()
        val excluded = credentialIds(request.optJSONArray("excludeCredentials"))
        if (existing.any { it.rpId == rpId && it.credentialId in excluded }) {
            throw ExcludedCredentialException()
        }

        val user = request.getJSONObject("user")
        val (passkey, authData, publicKey) =
            createPasskey(rpId, user.optString("name"), user.getString("id"), origin)
        val attestation = Cbor.encode(
            mapOf(
                "fmt" to "none",
                "attStmt" to emptyMap<Any, Any>(),
                "authData" to authData
            )
        )
        val challenge = request.getString("challenge")
        val clientData = clientData("webauthn.create", challenge, origin).toByteArray()
        val id = passkey.credentialId
        val response = JSONObject()
            .put("clientDataJSON", base64Url(clientData))
            .put("attestationObject", base64Url(attestation))
            .put("authenticatorData", base64Url(authData))
            .put("transports", JSONArray(listOf("internal", "hybrid")))
            .put("publicKeyAlgorithm", ES256)
            .put("publicKey", base64Url(publicKey))
        val properties = JSONObject().put("credProps", JSONObject().put("rk", true))
        return passkey to credentialJson(id, response)
            .put("clientExtensionResults", properties)
            .toString()
    }

    fun candidates(passkeys: List<Passkey>, json: String, origin: String): List<Passkey> {
        val request = request(json)
        val rpId = request.getString("rpId")
        val app = origin.startsWith(APK_KEY_HASH)
        if (!app && !rpIdMatchesOrigin(origin, rpId)) return emptyList()
        val allowed = credentialIds(request.optJSONArray("allowCredentials"))
        return passkeys.filter {
            val bound = if (app) it.origin == origin else !it.app
            bound && it.rpId == rpId && (allowed.isEmpty() || it.credentialId in allowed)
        }
    }

    fun assert(
        passkey: Passkey,
        json: String,
        origin: String,
        clientDataHash: ByteArray?
    ): String {
        require(passkey in candidates(listOf(passkey), json, origin))
        val request = request(json)
        val challenge = request.getString("challenge")
        val clientData = clientData("webauthn.get", challenge, origin).toByteArray()
        val browserHash = clientDataHash?.takeUnless { origin.startsWith(APK_KEY_HASH) }
        val (authData, signature) = sign(passkey, browserHash ?: sha256(clientData))

        val response = JSONObject()
            .put("clientDataJSON", base64Url(clientData))
            .put("authenticatorData", base64Url(authData))
            .put("signature", base64Url(signature))
            .put("userHandle", passkey.userHandle)
        return credentialJson(passkey.credentialId, response)
            .put("clientExtensionResults", JSONObject())
            .toString()
    }

    private fun credentialJson(id: String, response: JSONObject) = JSONObject()
        .put("id", id)
        .put("rawId", id)
        .put("type", "public-key")
        .put("authenticatorAttachment", "platform")
        .put("response", response)
}
