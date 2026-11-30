package org.nacre.chat

import IPtProxy.IPtProxy
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.IBinder
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.stream.LongStream
import org.json.JSONArray
import org.json.JSONObject
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.torproject.jni.TorService

private const val ONION = "a7cs6wjkq3g6k7tuiboizejylcoyc5qjxsf6vrx7oaagbhcy7wuvq5qd.onion"
private const val TRUST_ROOT = "BYNGiny5rOhqlgREujAcxqRy0DutrchPmL9W7vrsIE1X"
private val ONION_HOST = Regex("[a-z2-7]{56}\\.onion")
private const val POW_EPOCH = 600
private const val MAX_RESPONSE = 2 shl 20

private const val ICE = "ice=stun:stun.epygi.com:3478,stun:stun.uls.co.za:3478," +
    "stun:stun.voipgate.com:3478,stun:stun.mixvoip.com:3478,stun:stun.telnyx.com:3478," +
    "stun:stun.hot-chilli.net:3478,stun:stun.fitauto.ru:3478,stun:stun.m-online.net:3478"
private const val FRONT = "url=https://1098762253.rsc.cdn77.org/ " +
    "fronts=app.datapacket.com,www.datapacket.com"

private val SNOWFLAKE = listOf(
    "192.0.2.3:80 2B280B23E1107BB62ABFC40DDCC8824814F80A72",
    "192.0.2.4:80 8838024498816A039FCBBAB14E6F40A0843051FA"
).map { bridge ->
    val fingerprint = bridge.substringAfter(" ")
    "snowflake $bridge fingerprint=$fingerprint $FRONT $ICE " +
        "utls-imitate=hellorandomizedalpn"
}

enum class Bridge(val label: String, val summary: String) {
    Snowflake("Snowflake", "Looks like a video call, so Tor is harder to detect"),
    Custom("Private bridge", "An obfs4 or WebTunnel bridge only you know"),
    Direct("Direct", "Fastest, but your provider can see you use Tor")
}

fun customBridges(text: String): List<String> {
    val lines = text.lines()
        .map { it.trim().removePrefix("Bridge ").trim() }
        .filter { it.startsWith("obfs4 ") || it.startsWith("webtunnel ") }
        .filter { line -> line.none { it.isISOControl() } }
    val transport = lines.firstOrNull()?.substringBefore(" ")
    return lines.filter { it.substringBefore(" ") == transport }
}

data class Server(val host: String, val root: String) {
    val link get() = "nacre-server:$host#" + root.unbase64().urlBase64()

    companion object {
        val DEFAULT = Server(ONION, TRUST_ROOT)

        fun of(text: String) = parse(text) ?: DEFAULT

        fun parse(text: String): Server? = runCatching {
            val body = text.trim().removePrefix("nacre-server:").removePrefix("//")
            val host = body.substringBefore("#").lowercase()
            val root = Base64.getUrlDecoder().decode(body.substringAfter("#"))
            require(ONION_HOST.matches(host))
            ECPublicKey(root)
            Server(host, root.base64())
        }.getOrNull()
    }
}

class ServerError(val code: Int) : IOException("Server answered $code")

class Reply(val code: Int, val headers: Map<String, String>, val body: ByteArray)

class Sealed(val device: Int, val registration: Int, val body: ByteArray)

object Tor {
    @Volatile
    private var service: TorService? = null
    private var bound = false
    private lateinit var socks: File

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service = (binder as TorService.LocalBinder).service
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
        }
    }

    val ready get() = service != null && socks.exists()

    val progress: Int?
        get() = runCatching {
            val phase = service?.getInfo("status/bootstrap-phase") ?: return null
            Regex("PROGRESS=(\\d+)").find(phase)?.groupValues?.get(1)?.toInt()
        }.getOrNull()

    @Synchronized
    fun start(context: Context) {
        if (bound) return
        val directory = File(context.noBackupFilesDir, "tor").apply { mkdirs() }
        socks = File(directory, "socks:1").apply { delete() }
        val settings = Store.settings.value.effective
        val config = "SocksPort unix:${socks.path} IsolateSOCKSAuth\n" +
            "HTTPTunnelPort 0\nConnectionPadding 1\nSafeLogging 1\nConfluxEnabled 0\n" +
            bridges(context, settings.bridge, settings.bridgeLine)
        TorService.getTorrc(context).writeText(config)
        val intent = Intent(context, TorService::class.java)
        bound = context.applicationContext
            .bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    private fun bridges(context: Context, bridge: Bridge, custom: String): String {
        val lines = when (bridge) {
            Bridge.Direct -> return ""
            Bridge.Snowflake -> SNOWFLAKE
            Bridge.Custom -> customBridges(custom).ifEmpty { SNOWFLAKE }
        }
        val transport = lines.first().substringBefore(" ")
        val state = File(context.noBackupFilesDir, "pt").apply { mkdirs() }
        val controller = IPtProxy.newController(state.path, false, false, "ERROR", null)
        if (transport == IPtProxy.Snowflake) {
            controller.snowflakeBrokerUrl = "https://1098762253.rsc.cdn77.org/"
            controller.snowflakeFrontDomains = "app.datapacket.com,www.datapacket.com"
            controller.snowflakeIceServers = ICE.removePrefix("ice=")
        }
        controller.start(transport, "")
        val port = controller.port(transport)
        return "UseBridges 1\nClientTransportPlugin $transport socks5 127.0.0.1:$port\n" +
            lines.joinToString("") { "Bridge $it\n" }
    }

    private fun connect(
        host: String,
        isolation: String,
        request: ByteArray
    ): LocalSocket {
        if (!ready) throw IOException("Tor is starting")
        val socket = LocalSocket()
        socket.connect(
            LocalSocketAddress(socks.path, LocalSocketAddress.Namespace.FILESYSTEM)
        )
        socket.soTimeout = 20_000
        val output = socket.outputStream
        val input = DataInputStream(socket.inputStream)

        output.write(byteArrayOf(5, 1, 2))
        if (input.readShort().toInt() != 0x0502) throw IOException("SOCKS refused")
        val user = isolation.toByteArray()
        output.write(
            byteArrayOf(1, user.size.toByte()) + user + byteArrayOf(1, 'x'.code.toByte())
        )
        if (input.readShort().toInt() != 0x0100) throw IOException("SOCKS auth refused")

        val name = host.toByteArray()
        val target =
            byteArrayOf(5, 1, 0, 3, name.size.toByte()) + name + byteArrayOf(0, 80)
        output.write(target + request)
        output.flush()
        val reply = ByteArray(4).also(input::readFully)
        if (reply[1].toInt() != 0) throw IOException("Server unreachable (${reply[1]})")
        val bound = when (reply[3].toInt()) {
            1 -> 4
            4 -> 16
            else -> input.readUnsignedByte()
        }
        input.readFully(ByteArray(bound + 2))
        socket.soTimeout = 45_000
        return socket
    }

    private fun InputStream.readLimited(): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16_384)
        while (true) {
            val count = read(buffer)
            if (count < 0) return output.toByteArray()
            output.write(buffer, 0, count)
            if (output.size() > MAX_RESPONSE) throw IOException("Response too large")
        }
    }

    fun request(
        method: String,
        path: String,
        isolation: String = randomBytes(8).hex(),
        headers: Map<String, String> = emptyMap(),
        body: ByteArray = ByteArray(0),
        host: String = Store.settings.value.server.host
    ): Reply {
        val head = buildString {
            append("$method $path HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n")
            append("Content-Length: ${body.size}\r\n")
            headers.forEach { (name, value) -> append("$name: $value\r\n") }
            append("\r\n")
        }
        return connect(host, isolation, head.toByteArray() + body).use(::read)
    }

    private fun read(socket: LocalSocket): Reply {
        val response = socket.inputStream.readLimited()
        val split = String(response, Charsets.ISO_8859_1).indexOf("\r\n\r\n")
        if (split < 0) throw IOException("Malformed response")
        val lines = String(response, 0, split, Charsets.ISO_8859_1).split("\r\n")
        val code = lines[0].split(" ").getOrNull(1)?.toIntOrNull()
            ?: throw IOException("Malformed status")
        return Reply(
            code = code,
            headers = lines.drop(1).associate {
                it.substringBefore(":").lowercase() to it.substringAfter(":").trim()
            },
            body = response.copyOfRange(split + 4, response.size)
        )
    }
}

private val ESCALATION = listOf(18, 22, 23, 24, 25)

object Api {
    @Volatile
    private var clockOffset = 0L

    @Volatile
    private var circuit = randomBytes(8).hex()

    private fun Reply.expect(vararg codes: Int) = also {
        headers["date"]?.let(::syncClock)
        if (code !in codes) throw ServerError(code)
    }

    private fun syncClock(date: String) = runCatching {
        val server = ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME)
        val offset = server.toInstant().toEpochMilli() - System.currentTimeMillis()
        clockOffset = offset.coerceIn(-3_600_000, 3_600_000)
    }

    private fun checked(mailbox: String) = mailbox.also { require(isMailbox(it)) }

    private fun own(
        account: Account,
        method: String,
        path: String,
        body: ByteArray = ByteArray(0),
        headers: Map<String, String> = emptyMap()
    ): Reply {
        val signed = headers + ("Authorization" to account.authorization)
        return Tor.request(method, path, circuit, signed, body)
    }

    private fun anonymous(
        server: Server,
        method: String,
        path: String,
        headers: Map<String, String>,
        body: ByteArray = ByteArray(0)
    ) = Tor.request(method, path, headers = headers, body = body, host = server.host)

    fun publishKeys(account: Account, keys: JSONObject) {
        val body = keys.toString().toByteArray()
        ESCALATION.forEach { bits ->
            val pow = mapOf("Pow" to work(account.mailbox, body, bits))
            val reply = own(account, "PUT", "/v1/keys", body, pow)
            if (reply.code != 402) return reply.expect(204).let { }
        }
        throw ServerError(402)
    }

    fun fetchKeys(server: Server, mailbox: String): JSONObject? {
        val pow = mapOf("Pow" to work(checked(mailbox), ByteArray(0)))
        val reply = anonymous(server, "GET", "/v1/keys/$mailbox", pow).expect(200, 404)
        return if (reply.code == 200) JSONObject(String(reply.body)) else null
    }

    fun certificate(account: Account): ByteArray =
        own(account, "GET", "/v1/certificate").expect(200).body

    private fun frames(messages: List<Sealed>): ByteArray {
        val buffer = ByteBuffer.allocate(messages.sumOf { 12 + it.body.size })
        messages.forEach {
            buffer.putInt(it.device).putInt(it.registration)
            buffer.putInt(it.body.size).put(it.body)
        }
        return buffer.array()
    }

    fun deliver(server: Server, mailbox: String, messages: List<Sealed>): Reply {
        val single = messages.singleOrNull()?.takeIf { it.device == 1 }
        val body = single?.body ?: frames(messages)
        val listing = single?.let { "Devices" to "1:${it.registration}" }
            ?: ("Content-Type" to "application/x-nacre-devices")
        val headers = mapOf("Pow" to work(checked(mailbox), body), listing)
        return anonymous(server, "POST", "/v1/inbox/$mailbox", headers, body)
            .expect(204, 404, 409, 410)
    }

    fun registerDevice(account: Account, passwordHash: String): Int {
        val reply = own(account, "POST", "/v1/devices", passwordHash.toByteArray())
        return JSONObject(String(reply.expect(200).body)).getInt("deviceId")
    }

    fun devices(account: Account): List<Int> {
        val reply = own(account, "GET", "/v1/devices").expect(200)
        return JSONArray(String(reply.body)).objects().map { it.getInt("id") }
    }

    fun unlink(account: Account, device: Int) {
        own(account, "DELETE", "/v1/devices/$device").expect(204)
    }

    fun provide(server: Server, token: String, body: ByteArray) {
        val path = "/v1/provision/${checked(token)}"
        ESCALATION.forEach { bits ->
            val pow = mapOf("Pow" to work("provision", body, bits))
            val reply = anonymous(server, "PUT", path, pow, body)
            if (reply.code != 402) return reply.expect(204).let { }
        }
        throw ServerError(402)
    }

    fun collect(server: Server, token: String): ByteArray? {
        val path = "/v1/provision/${checked(token)}"
        val reply = anonymous(server, "GET", path, mapOf("Wait" to "25")).expect(200, 204)
        return reply.body.takeIf { reply.code == 200 }
    }

    fun deliverMany(server: Server, sealed: ByteArray, recipients: Int): List<String> {
        val bits =
            18 + Integer.numberOfTrailingZeros(Integer.highestOneBit(recipients * 2 - 1))
        val pow = mapOf("Pow" to work("multi", sealed, bits))
        val reply = anonymous(server, "POST", "/v1/multi", pow, sealed).expect(200)
        return JSONArray(String(reply.body)).strings().filter(::isMailbox)
    }

    fun discard(body: ByteArray) {
        val pow = mapOf("Pow" to work("discard", body))
        anonymous(
            Store.settings.value.server,
            "POST",
            "/v1/discard",
            pow,
            body
        ).expect(204)
    }

    fun receive(account: Account, acknowledged: String?, wait: Int): Reply {
        val headers = mapOf("Wait" to "$wait") +
            listOfNotNull(acknowledged?.takeIf(::isMailbox)?.let { "Ack" to it })
        return try {
            own(account, "GET", "/v1/inbox", headers = headers).expect(200, 204, 401, 404)
        } catch (error: IOException) {
            circuit = randomBytes(8).hex()
            throw error
        }
    }

    fun close(account: Account) {
        own(account, "DELETE", "/v1/account").expect(204)
    }

    private fun work(scope: String, body: ByteArray, bits: Int = 18): String {
        val epoch = (System.currentTimeMillis() + clockOffset) / 1000 / POW_EPOCH
        val prefix = MessageDigest.getInstance("SHA-256").apply {
            update("nacre-chat-pow".toByteArray())
            update(ByteBuffer.allocate(8).putLong(epoch).array())
            update(scope.toByteArray())
            update(sha256(body))
        }
        val start = SecureRandom().nextLong() ushr 2
        val nonce = LongStream.iterate(start) { it + 1 }.parallel().filter { counter ->
            val bytes = ByteBuffer.allocate(8).putLong(counter).array()
            val digest = (prefix.clone() as MessageDigest).digest(bytes)
            BigInteger(1, digest).bitLength() <= 256 - bits
        }.findAny().asLong
        return "$epoch:$nonce"
    }
}
