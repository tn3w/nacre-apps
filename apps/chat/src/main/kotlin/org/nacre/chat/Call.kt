package org.nacre.chat

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.TreeMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

const val AUDIO = 1
const val VIDEO = 2
const val KEY_FRAME = 3
const val REPORT = 4
const val FRAME_MILLIS = 20
const val TOKEN_SIZE = 32
const val MIN_BITRATE = 120_000
const val MAX_BITRATE = 400_000
private const val HEADER = 9
private const val MAX_PAYLOAD = 65_535 - HEADER
private const val VIDEO_BACKLOG = 40_000
private const val AUDIO_BACKLOG = 25
private const val SILENT_LINK = 8_000
private const val DIAL_ATTEMPTS = 3
private const val QUALITY_WINDOW = 10
private const val MAX_UPGRADES = 2
private const val DIAL_STAGGER = 4_000L
private const val ACCEPTED = 1
private const val CAMERA = 2
private const val ENDED = 4

class Packet(
    val type: Int,
    val sequence: Int,
    val time: Int,
    val payload: ByteArray = ByteArray(0),
)

data class LinkState(
    val accepted: Boolean = false,
    val camera: Boolean = false,
    val ended: Boolean = false,
    val delay: Int = 0,
) {
    fun packet(time: Int): Packet {
        val flags =
            (if (accepted) ACCEPTED else 0) or (if (camera) CAMERA else 0) or
                (if (ended) ENDED else 0)
        val payload = ByteBuffer.allocate(2).putShort(delay.coerceIn(0, 30_000).toShort())
        return Packet(REPORT, flags, time, payload.array())
    }

    companion object {
        fun of(packet: Packet) =
            LinkState(
                accepted = packet.sequence and ACCEPTED != 0,
                camera = packet.sequence and CAMERA != 0,
                ended = packet.sequence and ENDED != 0,
                delay = ByteBuffer.wrap(packet.payload.copyOf(2)).short.toInt(),
            )
    }
}

fun DataOutputStream.writePacket(packet: Packet) {
    writeShort(HEADER + packet.payload.size)
    writeByte(packet.type)
    writeInt(packet.sequence)
    writeInt(packet.time)
    write(packet.payload)
}

fun DataInputStream.readPacket(): Packet {
    val size = readUnsignedShort()
    if (size < HEADER) throw IOException("Malformed packet")
    val type = readUnsignedByte()
    val sequence = readInt()
    val time = readInt()
    return Packet(type, sequence, time, ByteArray(size - HEADER).also(::readFully))
}

class Link(
    input: InputStream,
    output: OutputStream,
    private val socket: Closeable,
    private val receive: (Packet) -> Unit,
) {
    private val reader = DataInputStream(input.buffered())
    private val writer = DataOutputStream(BufferedOutputStream(output, 16_384))
    private val urgent = ArrayDeque<Packet>()
    private val video = ArrayDeque<Packet>()
    private val ready = Semaphore(0)
    private var videoBytes = 0

    @Volatile
    var open = true
        private set

    @Volatile
    var heard = System.nanoTime()
        private set

    @Volatile
    var videoDropped = false
        private set

    init {
        thread(isDaemon = true, name = "call-read") { read() }
        thread(isDaemon = true, name = "call-write") { write() }
    }

    fun send(packet: Packet) {
        if (!open || packet.payload.size > MAX_PAYLOAD) return
        synchronized(this) {
            if (packet.type == AUDIO || packet.type == REPORT) {
                if (urgent.size > AUDIO_BACKLOG) urgent.removeFirst()
                urgent.addLast(packet)
            } else {
                queueVideo(packet)
            }
        }
        ready.release()
    }

    private fun queueVideo(packet: Packet) {
        if (videoBytes > VIDEO_BACKLOG) {
            video.clear()
            videoBytes = 0
            videoDropped = true
        }
        if (videoDropped && packet.type != KEY_FRAME) return
        videoDropped = false
        video.addLast(packet)
        videoBytes += packet.payload.size
    }

    private fun next() =
        synchronized(this) {
            urgent.removeFirstOrNull() ?: video.removeFirstOrNull()?.also {
                videoBytes -= it.payload.size
            }
        }

    private fun idle() = synchronized(this) { urgent.isEmpty() && video.isEmpty() }

    private fun read() {
        runCatching {
            while (open) {
                val packet = reader.readPacket()
                heard = System.nanoTime()
                receive(packet)
            }
        }
        abort()
    }

    private fun write() {
        runCatching {
            while (true) {
                ready.acquire()
                val packet = next() ?: if (open) continue else break
                writer.writePacket(packet)
                if (idle()) writer.flush()
            }
            writer.flush()
        }
        abort()
    }

    val silent get() = (System.nanoTime() - heard) / 1_000_000 > SILENT_LINK

    fun close() {
        open = false
        ready.release()
        thread(isDaemon = true) {
            Thread.sleep(1_000)
            abort()
        }
    }

    fun abort() {
        open = false
        ready.release()
        runCatching { socket.close() }
    }
}

class JitterBuffer(
    private val minimum: Int = 150,
    private val maximum: Int = 500,
    private val percentile: Double = 0.95,
    private val window: Int = 500,
) {
    private val frames = TreeMap<Int, Packet>()
    private val transits = ArrayDeque<Int>()
    private var next = -1
    private var sorted = emptyList<Int>()
    var delay = minimum
        private set
    var played = 0
        private set
    var concealed = 0
        private set
    var dropped = 0
        private set
    var late = 0
        private set

    @Synchronized
    fun push(
        packet: Packet,
        now: Int,
    ) {
        transits.addLast(now - packet.time)
        if (transits.size > window) transits.removeFirst()
        if (packet.sequence < next) return run { late++ }
        frames[packet.sequence] = packet
        if (frames.size > window) frames.pollFirstEntry()
    }

    @Synchronized
    fun queuing(): Int {
        val recent = transits.takeLast(50).sorted()
        val base = transits.minOrNull() ?: return 0
        return recent.getOrNull(recent.size / 2)?.minus(base) ?: 0
    }

    fun deadline(time: Int): Int {
        val base = sorted.firstOrNull() ?: 0
        return time + base + delay
    }

    @Synchronized
    fun pop(now: Int): ByteArray? {
        sorted = transits.sorted()
        val base = sorted.firstOrNull() ?: return null
        val spread = sorted[((sorted.size - 1) * percentile).toInt()] - base
        delay = (spread + FRAME_MILLIS).coerceIn(minimum, maximum)
        if (next < 0) next = frames.firstEntry()?.key ?: return null
        while (true) {
            val head = frames.ceilingEntry(next)?.value ?: return conceal()
            val time = head.time - (head.sequence - next) * FRAME_MILLIS
            val lateness = now - deadline(time)
            if (lateness < -FRAME_MILLIS) return null
            if (lateness <= FRAME_MILLIS * 2) break
            if (frames.remove(next) != null) dropped++
            next++
        }
        val packet = frames.remove(next) ?: return conceal()
        next++
        played++
        return packet.payload
    }

    private fun conceal(): ByteArray? {
        next++
        concealed++
        return null
    }
}

class CallTransport(
    private val dialing: Boolean,
    private val connect: () -> Stream,
    private val video: (Packet) -> Unit = {},
) : Closeable {
    private val started = System.nanoTime()
    val jitter = JitterBuffer()

    @Volatile
    private var link: Link? = null

    @Volatile
    var active = true
        private set

    @Volatile
    var remote = LinkState()
        private set

    @Volatile
    var local = LinkState()
        set(value) {
            field = value
            report()
        }

    @Volatile
    var bitrate = 300_000
        private set

    @Volatile
    var links = 0
        private set

    @Volatile
    private var keyFrameSent = false

    @Volatile
    private var upgrade = false
    private var upgrades = 0
    private var counted = 0
    private var late = 0

    val now get() = ((System.nanoTime() - started) / 1_000_000).toInt()
    val linked get() = link?.open == true
    val keyFrameNeeded get() = !keyFrameSent || link?.videoDropped == true

    init {
        thread(isDaemon = true, name = "call-connect") { connectLoop() }
        thread(isDaemon = true, name = "call-report") { reportLoop() }
    }

    private fun connectLoop() {
        while (active) {
            if (dialing && linked && !upgrade) {
                Thread.sleep(100)
                continue
            }
            val next =
                runCatching { connect() }
                    .getOrNull()
                    ?.let { Link(it.input, it.output, it.socket, ::receive) }
            upgrade = false
            if (next == null) {
                Thread.sleep(1_000)
                continue
            }
            if (!active) return next.abort()
            link?.abort()
            link = next
            links++
            keyFrameSent = false
            report()
        }
    }

    private fun reportLoop() {
        var ticks = 0
        while (active) {
            Thread.sleep(1_000)
            link?.takeIf { it.silent }?.abort()
            report()
            if (++ticks % QUALITY_WINDOW == 0) judge()
        }
    }

    private fun judge() {
        val slots = jitter.played + jitter.concealed + jitter.dropped
        val bad = jitter.concealed + jitter.dropped
        val window = slots - counted
        val poor = window > QUALITY_WINDOW * 25 && (bad - late) * 10 > window
        counted = slots
        late = bad
        if (!dialing || !poor || upgrades >= MAX_UPGRADES) return
        upgrades++
        upgrade = true
    }

    private fun report() {
        link?.send(local.copy(delay = jitter.queuing()).packet(now))
    }

    private fun receive(packet: Packet) {
        when (packet.type) {
            AUDIO -> jitter.push(packet, now)
            VIDEO, KEY_FRAME -> video(packet)
            REPORT -> adapt(LinkState.of(packet))
        }
    }

    private fun adapt(status: LinkState) {
        remote = status
        bitrate =
            when {
                status.delay > 400 -> bitrate * 7 / 10
                status.delay < 150 -> bitrate * 21 / 20
                else -> bitrate
            }.coerceIn(MIN_BITRATE, MAX_BITRATE)
    }

    fun send(packet: Packet) {
        val current = link ?: return
        current.send(packet)
        if (packet.type == KEY_FRAME) keyFrameSent = true
    }

    override fun close() {
        if (!active) return
        local = local.copy(ended = true)
        active = false
        link?.close()
    }
}

class Stream(
    val input: InputStream,
    val output: OutputStream,
    val socket: Closeable,
)

fun verified(
    stream: Stream,
    token: ByteArray,
): Stream {
    val offered =
        runCatching {
            ByteArray(TOKEN_SIZE).also(DataInputStream(stream.input)::readFully)
        }.getOrNull()
    if (offered == null || !MessageDigest.isEqual(offered, token)) {
        stream.socket.close()
        throw IOException("Unknown caller")
    }
    return stream
}

fun dial(
    token: ByteArray,
    open: () -> Stream,
): Stream {
    val stream = race(open)
    stream.output.write(token)
    stream.output.flush()
    return stream
}

private fun race(open: () -> Stream): Stream {
    val results = LinkedBlockingQueue<Result<Stream>>()
    val done = AtomicBoolean()
    repeat(DIAL_ATTEMPTS) { index ->
        thread(isDaemon = true, name = "call-dial") {
            Thread.sleep(index * DIAL_STAGGER)
            if (done.get()) return@thread results.put(Result.failure(IOException("Late")))
            results.put(runCatching(open))
        }
    }
    repeat(DIAL_ATTEMPTS) { finished ->
        val stream = results.take().getOrNull() ?: return@repeat
        done.set(true)
        thread(isDaemon = true) {
            repeat(DIAL_ATTEMPTS - finished - 1) {
                results
                    .take()
                    .getOrNull()
                    ?.socket
                    ?.close()
            }
        }
        return stream
    }
    throw IOException("Unreachable")
}

fun ByteArray.base32(): String {
    val alphabet = "abcdefghijklmnopqrstuvwxyz234567"
    val bits = joinToString("") { (it.toInt() and 0xff).toString(2).padStart(8, '0') }
    return bits.chunked(5).joinToString("") {
        alphabet[it.padEnd(5, '0').toInt(2)].toString()
    }
}
