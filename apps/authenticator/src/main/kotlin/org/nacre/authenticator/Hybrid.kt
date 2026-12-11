package org.nacre.authenticator

import android.Manifest
import android.app.Activity
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.hardware.biometrics.BiometricPrompt.AuthenticationResult
import android.os.CancellationSignal
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelUuid
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

private const val PREFIX = "FIDO:/"
private const val TUNNEL_DOMAIN = "cable.ua5v.com"
private const val CABLE_UUID = "0000fff9-0000-1000-8000-00805f9b34fb"
private const val SESSION_MILLIS = 120_000L
private const val MAX_MESSAGE_BYTES = 64 shl 10

private const val SHUTDOWN = 0
private const val CTAP = 1
private const val MAKE_CREDENTIAL = 0x01
private const val GET_ASSERTION = 0x02
private const val GET_INFO = 0x04
private const val OK = 0x00
private const val INVALID_COMMAND = 0x01
private const val CREDENTIAL_EXCLUDED = 0x19
private const val UNSUPPORTED_ALGORITHM = 0x26
private const val OPERATION_DENIED = 0x27
private const val NO_CREDENTIALS = 0x2E
private const val ES256 = -7L

class HybridException(message: String) : Exception(message)

fun isHybridLink(text: String) = text.startsWith(PREFIX, ignoreCase = true)

object Hybrid {
    val pending = MutableStateFlow<String?>(null)
}

data class HybridQr(val peerIdentity: ByteArray, val secret: ByteArray)

fun parseHybridQr(text: String): HybridQr? {
    if (!isHybridLink(text)) return null
    val bytes = digitsToBytes(text.substring(PREFIX.length)) ?: return null
    val map = runCatching { CborReader(bytes).read() as Map<*, *> }.getOrNull() ?: return null
    val key = map[0L] as? ByteArray ?: return null
    val secret = (map[1L] as? ByteArray)?.takeIf { it.size == 16 } ?: return null
    val identity = runCatching { decompress(key) }.getOrNull() ?: return null
    return HybridQr(uncompressed(identity), secret)
}

private val TRAILING_DIGITS = mapOf(3 to 1, 5 to 2, 8 to 3, 10 to 4, 13 to 5, 15 to 6)

fun digitsToBytes(digits: String): ByteArray? {
    if (!digits.all { it in '0'..'9' }) return null
    val output = ByteArrayOutputStream()
    val chunks = digits.chunked(17)
    for (chunk in chunks) {
        val size = if (chunk.length == 17) 7 else TRAILING_DIGITS[chunk.length] ?: return null
        val value = chunk.toLong()
        if (value ushr (size * 8) != 0L) return null
        repeat(size) { output.write((value ushr (it * 8)).toInt()) }
    }
    return output.toByteArray()
}

class CborReader(private val bytes: ByteArray) {
    private var position = 0

    fun read(depth: Int = 0): Any? {
        require(depth < 8 && position < bytes.size)
        val initial = bytes[position++].toInt() and 0xff
        val major = initial shr 5
        val info = initial and 31
        if (major == 7) return simple(info)

        val argument = argument(info)
        val remaining = bytes.size - position
        return when (major) {
            0 -> argument
            1 -> -1 - argument
            2 -> take(argument)
            3 -> take(argument).decodeToString()
            4 -> {
                require(argument <= remaining)
                List(argument.toInt()) { read(depth + 1) }
            }
            5 -> {
                require(argument <= remaining)
                (0 until argument).associate { read(depth + 1) to read(depth + 1) }
            }
            6 -> read(depth + 1)
            else -> throw IllegalArgumentException("Invalid CBOR")
        }
    }

    private fun simple(info: Int) = when (info) {
        20 -> false
        21 -> true
        22 -> null
        else -> throw IllegalArgumentException("Unsupported CBOR value")
    }

    private fun argument(info: Int): Long {
        val size = when (info) {
            in 0..23 -> return info.toLong()
            24 -> 1
            25 -> 2
            26 -> 4
            27 -> 8
            else -> throw IllegalArgumentException("Invalid CBOR")
        }
        val value = take(size.toLong()).fold(0L) { total, byte ->
            (total shl 8) or (byte.toLong() and 0xff)
        }
        require(value >= 0)
        return value
    }

    private fun take(length: Long): ByteArray {
        require(length <= bytes.size - position)
        return bytes.copyOfRange(position, position + length.toInt())
            .also { position += length.toInt() }
    }
}

private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    return mac.doFinal(data)
}

fun hkdf(secret: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
    val key = hmac(salt.takeIf { it.isNotEmpty() } ?: ByteArray(32), secret)
    val output = ByteArrayOutputStream()
    var block = ByteArray(0)
    var counter = 1
    while (output.size() < length) {
        block = hmac(key, block + info + counter++.toByte())
        output.write(block)
    }
    return output.toByteArray().copyOf(length)
}

private fun derive(secret: ByteArray, salt: ByteArray, type: Int, length: Int) =
    hkdf(secret, salt, byteArrayOf(type.toByte(), 0, 0, 0), length)

private fun gcm(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray, data: ByteArray) =
    Cipher.getInstance("AES/GCM/NoPadding").run {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        updateAAD(aad)
        doFinal(data)
    }

private fun counterBytes(counter: Int) = byteArrayOf(
    (counter ushr 24).toByte(),
    (counter ushr 16).toByte(),
    (counter ushr 8).toByte(),
    counter.toByte()
)

private val P256: ECParameterSpec = AlgorithmParameters.getInstance("EC").run {
    init(ECGenParameterSpec("secp256r1"))
    getParameterSpec(ECParameterSpec::class.java)
}
private val FIELD = BigInteger(
    "FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF",
    16
)

private fun publicKey(point: ECPoint): PublicKey =
    KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, P256))

private fun decompress(compressed: ByteArray): ECPoint {
    require(compressed.size == 33 && compressed[0].toInt() in 2..3)
    val x = BigInteger(1, compressed.copyOfRange(1, 33))
    val curve = P256.curve
    val right = (x.pow(3) + curve.a * x + curve.b).mod(FIELD)
    var y = right.modPow((FIELD + BigInteger.ONE) / BigInteger.valueOf(4), FIELD)
    require(y.modPow(BigInteger.TWO, FIELD) == right)
    if (y.testBit(0) != (compressed[0].toInt() == 3)) y = FIELD - y
    return ECPoint(x, y)
}

private fun uncompressed(point: ECPoint): ByteArray =
    byteArrayOf(4) + fixed(point.affineX) + fixed(point.affineY)

private fun fixed(value: BigInteger): ByteArray {
    val bytes = value.toByteArray().takeLast(32).toByteArray()
    return ByteArray(32 - bytes.size) + bytes
}

private fun pointOf(bytes: ByteArray): ECPoint {
    require(bytes.size == 65 && bytes[0].toInt() == 4)
    val x = BigInteger(1, bytes.copyOfRange(1, 33))
    val y = BigInteger(1, bytes.copyOfRange(33, 65))
    val curve = P256.curve
    val right = (x.pow(3) + curve.a * x + curve.b).mod(FIELD)
    require(x < FIELD && y < FIELD && y.modPow(BigInteger.TWO, FIELD) == right)
    return ECPoint(x, y)
}

private fun ecdh(own: KeyPair, peer: ByteArray): ByteArray =
    KeyAgreement.getInstance("ECDH").run {
        init(own.private)
        doPhase(publicKey(pointOf(peer)), true)
        generateSecret()
    }

private class Noise {
    private var chainingKey = "Noise_KNpsk0_P256_AESGCM_SHA256".toByteArray().copyOf(32)
    private var hash = chainingKey.copyOf()
    private var key = ByteArray(32)
    private var nonce = 0

    fun mixHash(data: ByteArray) {
        hash = sha256(hash + data)
    }

    fun mixKey(material: ByteArray) {
        val output = hkdf(material, chainingKey, ByteArray(0), 64)
        chainingKey = output.copyOf(32)
        key = output.copyOfRange(32, 64)
        nonce = 0
    }

    fun mixKeyAndHash(material: ByteArray) {
        val output = hkdf(material, chainingKey, ByteArray(0), 96)
        chainingKey = output.copyOf(32)
        mixHash(output.copyOfRange(32, 64))
        key = output.copyOfRange(64, 96)
        nonce = 0
    }

    fun encryptAndHash(plain: ByteArray) =
        gcm(Cipher.ENCRYPT_MODE, key, nextNonce(), hash, plain).also(::mixHash)

    fun decryptAndHash(sealed: ByteArray) =
        gcm(Cipher.DECRYPT_MODE, key, nextNonce(), hash, sealed).also { mixHash(sealed) }

    fun trafficKeys() = hkdf(ByteArray(0), chainingKey, ByteArray(0), 64)

    private fun nextNonce() = counterBytes(nonce++) + ByteArray(8)
}

class Crypter(private val readKey: ByteArray, private val writeKey: ByteArray) {
    private var reads = 0
    private var writes = 0

    fun encrypt(message: ByteArray): ByteArray {
        val size = (message.size + 1 + 31) / 32 * 32
        val padded = message.copyOf(size)
        padded[size - 1] = (size - message.size - 1).toByte()
        return gcm(Cipher.ENCRYPT_MODE, writeKey, nonce(writes++), ByteArray(0), padded)
    }

    fun decrypt(sealed: ByteArray): ByteArray {
        val plain = gcm(Cipher.DECRYPT_MODE, readKey, nonce(reads), ByteArray(0), sealed)
        reads++
        val padding = plain.lastOrNull()?.toInt()?.and(0xff) ?: error("Empty message")
        require(padding + 1 <= plain.size)
        return plain.copyOf(plain.size - padding - 1)
    }

    private fun nonce(counter: Int) = ByteArray(8) + counterBytes(counter)
}

fun respondToHandshake(
    psk: ByteArray,
    peerIdentity: ByteArray,
    message: ByteArray
): Pair<ByteArray, Crypter> {
    require(message.size >= 65)
    val peerEphemeral = message.copyOf(65)
    val noise = Noise()
    noise.mixHash(byteArrayOf(1))
    noise.mixHash(peerIdentity)
    noise.mixKeyAndHash(psk)
    noise.mixHash(peerEphemeral)
    noise.mixKey(peerEphemeral)
    require(noise.decryptAndHash(message.copyOfRange(65, message.size)).isEmpty())

    val ephemeral = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"))
        generateKeyPair()
    }
    val ephemeralBytes = uncompressed((ephemeral.public as ECPublicKey).w)
    noise.mixHash(ephemeralBytes)
    noise.mixKey(ephemeralBytes)
    noise.mixKey(ecdh(ephemeral, peerEphemeral))
    noise.mixKey(ecdh(ephemeral, peerIdentity))
    val response = ephemeralBytes + noise.encryptAndHash(ByteArray(0))
    val keys = noise.trafficKeys()
    return response to Crypter(keys.copyOf(32), keys.copyOfRange(32, 64))
}

fun encryptAdvert(plain: ByteArray, key: ByteArray): ByteArray {
    val cipher = Cipher.getInstance("AES/ECB/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key.copyOf(32), "AES"))
    val sealed = cipher.doFinal(plain)
    return sealed + hmac(key.copyOfRange(32, 64), sealed).copyOf(4)
}

private class Tunnel(url: String) : WebSocketListener() {
    val opened = CompletableDeferred<Response>()
    val messages = Channel<ByteArray>(Channel.UNLIMITED)
    private val client = OkHttpClient()
    private val socket = client.newWebSocket(
        Request.Builder().url(url).header("Sec-WebSocket-Protocol", "fido.cable").build(),
        this
    )

    override fun onOpen(webSocket: WebSocket, response: Response) {
        opened.complete(response)
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        if (bytes.size > MAX_MESSAGE_BYTES) return fail(HybridException("Message too large"))
        messages.trySend(bytes.toByteArray())
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        messages.close()
    }

    override fun onFailure(webSocket: WebSocket, error: Throwable, response: Response?) =
        fail(error)

    suspend fun receive() = messages.receiveCatching().getOrNull()
        ?: throw HybridException("The computer disconnected.")

    fun send(bytes: ByteArray) = socket.send(bytes.toByteString())

    fun close() {
        socket.close(1000, null)
        client.dispatcher.executorService.shutdown()
    }

    private fun fail(error: Throwable) {
        opened.completeExceptionally(error)
        messages.close(error)
        socket.cancel()
    }
}

@SuppressLint("MissingPermission")
private class Advert(context: Context, payload: ByteArray) : AdvertiseCallback() {
    private val advertiser = context.getSystemService(BluetoothManager::class.java)
        .adapter?.takeIf { it.isEnabled }?.bluetoothLeAdvertiser
        ?: throw HybridException("Turn on Bluetooth to sign in on the other device.")

    init {
        val permission = context.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE)
        if (permission != PackageManager.PERMISSION_GRANTED) {
            throw HybridException("Nearby devices permission is needed.")
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceData(ParcelUuid.fromString(CABLE_UUID), payload)
            .build()
        advertiser.startAdvertising(settings, data, this)
    }

    fun stop() = advertiser.stopAdvertising(this)
}

typealias Verify = suspend (title: String) -> Boolean

class HybridSession(private val context: Context, private val verify: Verify) {
    suspend fun run(link: String) = withContext(Dispatchers.IO) {
        val qr = parseHybridQr(link) ?: throw HybridException("Not a passkey QR code.")
        val tunnelId = derive(qr.secret, ByteArray(0), 2, 16)
        val eidKey = derive(qr.secret, ByteArray(0), 1, 64)
        val hex = tunnelId.joinToString("") { "%02X".format(it) }
        val tunnel = Tunnel("wss://$TUNNEL_DOMAIN/cable/new/$hex")
        try {
            withTimeout(SESSION_MILLIS) { transact(tunnel, qr, eidKey) }
        } finally {
            tunnel.close()
        }
    }

    private suspend fun transact(tunnel: Tunnel, qr: HybridQr, eidKey: ByteArray) {
        val routing = tunnel.opened.await().header("X-caBLE-Routing-ID")
            ?.chunked(2)?.map { it.toInt(16).toByte() }?.toByteArray()
            ?.takeIf { it.size == 3 }
            ?: throw HybridException("The tunnel server did not answer.")
        val nonce = ByteArray(10).also(SecureRandom()::nextBytes)
        val eid = byteArrayOf(0) + nonce + routing + byteArrayOf(0, 0)
        val advert = Advert(context, encryptAdvert(eid, eidKey))
        val crypter = try {
            val psk = derive(qr.secret, eid, 3, 32)
            val (response, crypter) = respondToHandshake(psk, qr.peerIdentity, tunnel.receive())
            tunnel.send(response)
            crypter
        } finally {
            advert.stop()
        }

        val info = mapOf(1 to Cbor.encode(GET_INFO_RESPONSE), 3 to listOf("ctap"))
        tunnel.send(crypter.encrypt(Cbor.encode(info)))
        while (true) {
            val message = crypter.decrypt(tunnel.receive())
            if (message.isEmpty() || message[0].toInt() == SHUTDOWN) return
            if (message[0].toInt() != CTAP || message.size < 2) continue
            val command = message[1].toInt()
            val reply = handle(command, message.copyOfRange(2, message.size))
            tunnel.send(crypter.encrypt(byteArrayOf(CTAP.toByte()) + reply))
            if (command != GET_INFO) return
        }
    }

    private suspend fun handle(command: Int, body: ByteArray): ByteArray {
        val request = runCatching { CborReader(body).read() as? Map<*, *> }.getOrNull()
        return when {
            command == GET_INFO -> success(GET_INFO_RESPONSE)
            request == null -> status(INVALID_COMMAND)
            command == MAKE_CREDENTIAL -> makeCredential(request)
            command == GET_ASSERTION -> getAssertion(request)
            else -> status(INVALID_COMMAND)
        }
    }

    private suspend fun makeCredential(request: Map<*, *>): ByteArray {
        val rpId = ((request[2L] as? Map<*, *>)?.get("id") as? String)
            ?.takeIf(RP_ID::matches)
            ?: return status(INVALID_COMMAND)
        val user = request[3L] as? Map<*, *> ?: return status(INVALID_COMMAND)
        val userId = user["id"] as? ByteArray ?: return status(INVALID_COMMAND)
        val username = user["name"] as? String ?: ""
        val algorithms = (request[4L] as? List<*>).orEmpty().map { (it as? Map<*, *>)?.get("alg") }
        if (ES256 !in algorithms) return status(UNSUPPORTED_ALGORITHM)

        val excluded = credentialIds(request[5L])
        val existing = webPasskeys().filter { it.rpId == rpId }
        if (existing.any { it.credentialId in excluded }) return status(CREDENTIAL_EXCLUDED)
        if (!verify("Save passkey for $rpId")) return status(OPERATION_DENIED)

        val created = createPasskey(rpId, username, base64Url(userId), "https://$rpId")
        val saved = withContext(Dispatchers.Main) {
            Store.put(passkeyEntry("", created.passkey))
            Store.vault.value?.entries.orEmpty().any { it.passkey == created.passkey }
        }
        if (!saved) throw HybridException("The passkey could not be saved.")
        val attestation = mapOf(1 to "none", 2 to created.authData, 3 to emptyMap<Any, Any>())
        return success(attestation)
    }

    private suspend fun getAssertion(request: Map<*, *>): ByteArray {
        val rpId = request[1L] as? String ?: return status(INVALID_COMMAND)
        val clientDataHash = (request[2L] as? ByteArray)?.takeIf { it.size == 32 }
            ?: return status(INVALID_COMMAND)
        val allowed = credentialIds(request[3L])
        val candidates = webPasskeys().filter {
            it.rpId == rpId && (allowed.isEmpty() || it.credentialId in allowed)
        }
        if (candidates.isEmpty()) return status(NO_CREDENTIALS)
        if (!verify("Sign in to $rpId")) return status(OPERATION_DENIED)

        val passkey = candidates.first()
        val (authData, signature) = sign(passkey, clientDataHash)
        val decoder = Base64.getUrlDecoder()
        val credential = mapOf(
            "id" to decoder.decode(passkey.credentialId),
            "type" to "public-key"
        )
        val user = mapOf(
            "id" to decoder.decode(passkey.userHandle),
            "name" to passkey.username
        )
        return success(mapOf(1 to credential, 2 to authData, 3 to signature, 4 to user))
    }

    private fun webPasskeys() =
        Store.vault.value?.entries.orEmpty().mapNotNull { it.passkey }.filterNot { it.app }

    private fun credentialIds(list: Any?) = (list as? List<*>).orEmpty()
        .mapNotNull { ((it as? Map<*, *>)?.get("id") as? ByteArray)?.let(::base64Url) }
        .toSet()

    private fun status(code: Int) = byteArrayOf(code.toByte())

    private fun success(body: Any) = status(OK) + Cbor.encode(body)
}

private const val LABEL = "[a-z0-9]([a-z0-9-]*[a-z0-9])?"
private val RP_ID = Regex("$LABEL(\\.$LABEL)+")

private val GET_INFO_RESPONSE = mapOf(
    1 to listOf("FIDO_2_0", "FIDO_2_1"),
    3 to ByteArray(16),
    4 to mapOf("rk" to true, "uv" to true),
    9 to listOf("cable", "hybrid", "internal")
)

private fun hybridError(context: Context, error: Throwable): String {
    val network = context.checkSelfPermission(Manifest.permission.INTERNET)
    return when {
        error is HybridException -> error.message.orEmpty()
        network != PackageManager.PERMISSION_GRANTED ->
            "Allow Network for Authenticator in Settings, then try again."
        error is TimeoutCancellationException -> "The computer did not respond in time."
        error is IOException -> "Could not reach the passkey relay. Check your connection."
        else -> "The connection failed (${error.javaClass.simpleName}). Try again."
    }
}

private suspend fun Activity.verifyUser(title: String): Boolean =
    suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: AuthenticationResult) =
                continuation.resume(true)

            override fun onAuthenticationError(code: Int, message: CharSequence) =
                continuation.resume(false)
        }
        BiometricPrompt.Builder(this)
            .setTitle(title)
            .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
            .build()
            .authenticate(signal, mainExecutor, callback)
    }

@Composable
fun HybridScreen(link: String, onDone: () -> Unit) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    var status by remember { mutableStateOf("Allow nearby devices to reach your computer.") }
    var granted by remember { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(RequestPermission()) { allowed ->
        if (allowed) granted = true else status = "Nearby devices permission is needed."
    }
    LaunchedEffect(Unit) { request.launch(Manifest.permission.BLUETOOTH_ADVERTISE) }

    LaunchedEffect(granted) {
        if (!granted) return@LaunchedEffect
        status = "Connecting to your computer…"
        val session = HybridSession(context) { title ->
            withContext(Dispatchers.Main) { activity?.verifyUser(title) == true }
        }
        status = runCatching { session.run(link) }.fold(
            { "Done. Continue on your computer." },
            { hybridError(context, it) }
        )
    }

    Page("Passkey", onDone) {
        Column(
            Modifier.fillMaxSize().padding(24.dp),
            Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            Alignment.CenterHorizontally
        ) {
            Text(status, color = MaterialTheme.colorScheme.outline)
            TextButton(onDone) { Text("Close") }
        }
    }
}
