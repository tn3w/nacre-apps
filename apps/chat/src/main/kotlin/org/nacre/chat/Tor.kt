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
        val settings = Store.settings.value
        val config = buildString {
            append("SocksPort unix:${socks.path} IsolateSOCKSAuth\n")
            append(
                "HTTPTunnelPort 0\nConnectionPadding 1\nSafeLogging 1\nConfluxEnabled 0\n"
            )
            append(bridges(context, settings.bridge, settings.bridgeLine))
        }
        TorService.getTorrc(context).writeText(config)
        val intent = Intent(context, TorService::class.java)
        bound = context.applicationContext.bindService(
            intent,
            connection,
            Context.BIND_AUTO_CREATE
        )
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

object Api {
    @Volatile
    private var clockOffset = 0L

    @Volatile
    private var circuit = randomBytes(8).hex()

    private fun auth(account: Account) = "Authorization" to account.authorization

    private fun Reply.expect(vararg codes: Int) = also {
        headers["date"]?.let { date ->
            runCatching {
                val server = ZonedDateTime.parse(
                    date,
                    DateTimeFormatter.RFC_1123_DATE_TIME
                )
                val offset =
                    server.toInstant().toEpochMilli() - System.currentTimeMillis()
                clockOffset = offset.coerceIn(-3_600_000, 3_600_000)
            }
        }
        if (code !in codes) throw ServerError(code)
    }

    private fun checked(mailbox: String) = mailbox.also { require(isMailbox(it)) }

    fun publishKeys(account: Account, keys: JSONObject) {
        val body = keys.toString().toByteArray()
        listOf(18, 22).forEach { bits ->
            val headers = mapOf(auth(account), "Pow" to work(account.mailbox, body, bits))
            val reply = Tor.request("PUT", "/v1/keys", circuit, headers, body)
            if (reply.code != 402) return reply.expect(204).let { }
        }
        throw ServerError(402)
    }

    fun fetchKeys(server: Server, mailbox: String): JSONObject? {
        val headers = mapOf("Pow" to work(checked(mailbox), ByteArray(0)))
        val path = "/v1/keys/$mailbox"
        val reply = Tor.request("GET", path, headers = headers, host = server.host)
            .expect(200, 404)
        return if (reply.code == 200) JSONObject(String(reply.body)) else null
    }

    fun certificate(account: Account): ByteArray = Tor.request(
        "GET",
        "/v1/certificate",
        circuit,
        mapOf(auth(account))
    ).expect(200).body

    private fun frames(messages: List<Sealed>): ByteArray {
        val size = messages.sumOf { 12 + it.body.size }
        val buffer = ByteBuffer.allocate(size)
        messages.forEach {
            buffer.putInt(
                it.device
            ).putInt(it.registration).putInt(it.body.size).put(it.body)
        }
        return buffer.array()
    }

    fun deliver(server: Server, mailbox: String, messages: List<Sealed>): Reply {
        val single = messages.singleOrNull()?.takeIf { it.device == 1 }
        val body = single?.body ?: frames(messages)
        val listing = single?.let { "Devices" to "1:${it.registration}" }
            ?: ("Content-Type" to "application/x-nacre-devices")
        val headers = mapOf("Pow" to work(checked(mailbox), body), listing)
        val path = "/v1/inbox/$mailbox"
        val reply = Tor.request(
            "POST",
            path,
            headers = headers,
            body = body,
            host = server.host
        )
        return reply.expect(204, 404, 409, 410)
    }

    fun registerDevice(account: Account, passwordHash: String): Int {
        val body = passwordHash.toByteArray()
        val reply = Tor.request(
            "POST",
            "/v1/devices",
            circuit,
            mapOf(auth(account)),
            body
        )
        return JSONObject(String(reply.expect(200).body)).getInt("deviceId")
    }

    fun devices(account: Account): List<Int> {
        val reply = Tor.request("GET", "/v1/devices", circuit, mapOf(auth(account)))
        return JSONArray(String(reply.expect(200).body)).objects().map { it.getInt("id") }
    }

    fun unlink(account: Account, device: Int) {
        val path = "/v1/devices/$device"
        Tor.request("DELETE", path, circuit, mapOf(auth(account))).expect(204)
    }

    fun provide(server: Server, token: String, body: ByteArray) {
        val headers = mapOf("Pow" to work("provision", body))
        val path = "/v1/provision/${checked(token)}"
        Tor.request(
            "PUT",
            path,
            headers = headers,
            body = body,
            host = server.host
        ).expect(204)
    }

    fun collect(server: Server, token: String): ByteArray? {
        val path = "/v1/provision/${checked(token)}"
        val reply = Tor.request(
            "GET",
            path,
            headers = mapOf("Wait" to "25"),
            host = server.host
        )
        return reply.expect(200, 204).body.takeIf { reply.code == 200 }
    }

    fun deliverMany(server: Server, sealed: ByteArray, recipients: Int): List<String> {
        val bits =
            18 + Integer.numberOfTrailingZeros(Integer.highestOneBit(recipients * 2 - 1))
        val headers = mapOf("Pow" to work("multi", sealed, bits))
        val reply = Tor.request(
            "POST",
            "/v1/multi",
            headers = headers,
            body = sealed,
            host = server.host
        )
            .expect(200)
        val failed = JSONArray(String(reply.body))
        return List(failed.length(), failed::getString).filter(::isMailbox)
    }

    fun discard(body: ByteArray) {
        val headers = mapOf("Pow" to work("discard", body))
        Tor.request("POST", "/v1/discard", headers = headers, body = body).expect(204)
    }

    fun receive(account: Account, acknowledged: String?, wait: Int): Reply {
        val headers = mapOf(auth(account), "Wait" to "$wait") +
            listOfNotNull(acknowledged?.takeIf(::isMailbox)?.let { "Ack" to it })
        return try {
            Tor.request("GET", "/v1/inbox", circuit, headers).expect(200, 204, 401, 404)
        } catch (error: IOException) {
            circuit = randomBytes(8).hex()
            throw error
        }
    }

    fun close(account: Account) {
        Tor.request("DELETE", "/v1/account", circuit, mapOf(auth(account))).expect(204)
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
