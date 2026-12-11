package org.nacre.chat

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.Context
import android.content.Intent
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.freehaven.tor.control.RawEventListener
import net.freehaven.tor.control.TorControlConnection
import org.json.JSONObject
import org.signal.libsignal.protocol.ecc.ECKeyPair
import java.io.Closeable
import java.io.File
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

const val CALLS_CHANNEL = "calls"
private const val RING_MILLIS = 60_000L
private const val CONNECT_MILLIS = 90_000L
private const val OFFER_AGE = 45_000L
private const val PUBLISH_MILLIS = 30_000L
private const val UPLOADS = 3
private val ONION_ID = Regex("[a-z2-7]{56}")

enum class Phase { Calling, Ringing, Incoming, Connecting, Active, Ended }

data class CallState(
    val id: String,
    val peer: String,
    val video: Boolean,
    val outgoing: Boolean,
    val phase: Phase,
    val since: Long = SystemClock.elapsedRealtime(),
    val connected: Long = 0,
    val muted: Boolean = false,
    val speaker: Boolean = video,
    val camera: Boolean = video,
    val front: Boolean = true,
    val remoteCamera: Boolean = false,
    val reason: String = "",
) {
    val name get() = Store.title(peer)
}

object Calls {
    val state = MutableStateFlow<CallState?>(null)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var transport: CallTransport? = null
    private var server: Closeable? = null
    private var service: String? = null
    private var authorized: String? = null
    private var watcher: Job? = null

    @SuppressLint("StaticFieldLeak")
    private var voice: CallAudio? = null
    val video = CallVideo()

    val allowed get() = !Store.settings.value.lockdown

    @Synchronized
    fun start(
        context: Context,
        peer: String,
        video: Boolean,
    ) {
        if (!allowed || state.value != null || !Tor.ready) return
        val id = UUID.randomUUID().toString()
        state.value = CallState(id, peer, video, outgoing = true, phase = Phase.Calling)
        signal(peer, "call", id) {
            put("video", video).put("at", System.currentTimeMillis())
        }
        openCall(context)
        foreground(context)
        watch(context)
    }

    @Synchronized
    fun offered(
        context: Context,
        peer: String,
        json: JSONObject,
    ) {
        val id = json.optString("id").takeIf(::isUuid) ?: return
        val video = json.optBoolean("video")
        val age = System.currentTimeMillis() - json.optLong("at")
        if (!allowed) return
        if (age !in
            -OFFER_AGE..OFFER_AGE
        ) {
            return history(peer, id, video, false, "Missed")
        }
        if (state.value != null) {
            if (state.value?.id != id) signal(peer, "busy", id)
            return history(peer, id, video, false, "Missed")
        }
        state.value = CallState(id, peer, video, outgoing = false, phase = Phase.Incoming)
        scope.launch {
            runCatching { listen(peer, id) }.onFailure { end(context, "Call failed") }
        }
        ring(context)
        watch(context)
    }

    private fun listen(
        peer: String,
        id: String,
    ) {
        val path = File(Sync.context.noBackupFilesDir, "call").apply { delete() }.path
        val bound =
            LocalSocket().apply {
                bind(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM))
            }
        val socket = LocalServerSocket(bound.fileDescriptor)
        val closer =
            Closeable {
                socket.close()
                bound.close()
                File(path).delete()
            }
        val token = randomBytes(TOKEN_SIZE)
        val keys = ECKeyPair.generate()
        val access = "V3Auth ClientAuthV3=" + keys.publicKey.publicKeyBytes.base32()
        val onion =
            runCatching { publish("unix:$path", access) }
                .onFailure { closer.close() }
                .getOrThrow()
        synchronized(this) {
            if (!live(id)) {
                closer.close()
                runCatching { Tor.control?.delOnion(onion) }
                return
            }
            server = closer
            service = onion
        }
        connect(id, CallTransport(false, { answering(socket, token) }, video::receive))
        signal(peer, "answer", id) {
            put("onion", onion)
            put("key", keys.privateKey.serialize().base64())
            put("token", token.base64())
        }
    }

    private fun answering(
        server: LocalServerSocket,
        token: ByteArray,
    ): Stream {
        val socket = server.accept()
        socket.soTimeout = 20_000
        val stream =
            verified(Stream(socket.inputStream, socket.outputStream, socket), token)
        socket.soTimeout = 0
        return stream
    }

    private fun publish(
        target: String,
        access: String,
    ): String {
        val control = control() ?: error("No Tor control connection")
        val uploads = LinkedBlockingQueue<String>()
        val listener =
            RawEventListener { keyword, data ->
                if (keyword == "HS_DESC" && data.startsWith("UPLOADED ")) {
                    uploads.put(data.split(" ")[1])
                }
            }
        control.addRawEventListener(listener)
        try {
            control.setEvents(listOf("HS_DESC"))
            val ports = mapOf(80 to target)
            val reply =
                control.addOnion(
                    "NEW:ED25519-V3",
                    ports,
                    listOf("DiscardPK", access),
                )
            val onion =
                reply["onionAddress"]?.takeIf(ONION_ID::matches) ?: error("No onion")
            val deadline = SystemClock.elapsedRealtime() + PUBLISH_MILLIS
            var uploaded = 0
            while (uploaded < UPLOADS) {
                val left = deadline - SystemClock.elapsedRealtime()
                if (left <= 0) break
                if (uploads.poll(left, TimeUnit.MILLISECONDS) == onion) uploaded++
            }
            return onion
        } finally {
            control.removeRawEventListener(listener)
            runCatching { control.setEvents(emptyList()) }
        }
    }

    private fun control(): TorControlConnection? {
        repeat(20) {
            Tor.control?.let { return it }
            Thread.sleep(500)
        }
        return null
    }

    @Synchronized
    fun answered(
        peer: String,
        json: JSONObject,
    ) {
        val current = state.value ?: return
        if (!current.outgoing || current.peer != peer ||
            current.id != json.optString("id")
        ) {
            return
        }
        if (transport != null) return
        val onion = json.optString("onion").takeIf(ONION_ID::matches) ?: return
        val key = runCatching { json.getString("key").unbase64() }.getOrNull() ?: return
        val token =
            runCatching { json.getString("token").unbase64() }.getOrNull() ?: return
        if (key.size != 32 || token.size != TOKEN_SIZE) return
        scope.launch {
            val added = runCatching { control()?.onionClientAuthAdd(onion, key.base64()) }
            if (added.getOrNull() == null) return@launch end(Sync.context, "Call failed")
            val stale =
                synchronized(this@Calls) {
                    if (live(current.id)) authorized = onion
                    !live(current.id)
                }
            if (stale) {
                runCatching { control()?.onionClientAuthRemove(onion) }
                return@launch
            }
            val host = "$onion.onion"
            val open = {
                val socket =
                    runCatching { Tor.stream(host, randomBytes(8).hex(), 60_000) }
                val stream = socket.getOrThrow()
                Stream(stream.inputStream, stream.outputStream, stream)
            }
            connect(
                current.id,
                CallTransport(true, { dial(token, open) }, video::receive),
            )
        }
    }

    private fun live(id: String) =
        state.value?.let { it.id == id && it.phase != Phase.Ended } == true

    @Synchronized
    private fun connect(
        id: String,
        created: CallTransport,
    ) {
        val current = state.value?.takeIf { live(id) } ?: return created.close()
        transport = created
        if (current.outgoing) {
            created.local = LinkState(accepted = true, camera = current.camera)
            return change { it.copy(phase = Phase.Ringing) }
        }
        if (current.phase != Phase.Connecting) return
        created.local = LinkState(accepted = true, camera = current.camera)
        startMedia(Sync.context)
    }

    fun signaled(
        context: Context,
        peer: String,
        json: JSONObject,
    ) {
        val current = state.value ?: return
        if (current.peer != peer || current.id != json.optString("id")) return
        val reason =
            when (json.optString("kind")) {
                "busy" -> "Busy"
                "decline" -> "Declined"
                else -> "Call ended"
            }
        end(context, reason, signal = false)
    }

    @Synchronized
    fun accept(context: Context) {
        val current =
            state.value?.takeIf { !it.outgoing && it.phase == Phase.Incoming } ?: return
        cancelRing(context)
        change {
            it.copy(phase = Phase.Connecting, since = SystemClock.elapsedRealtime())
        }
        foreground(context)
        val link = transport ?: return
        link.local = LinkState(accepted = true, camera = current.camera)
        startMedia(context)
    }

    fun decline(context: Context) {
        val current = state.value ?: return
        signal(current.peer, "decline", current.id)
        end(context, "Declined", signal = false)
    }

    fun hangup(context: Context) = end(context, "Call ended")

    fun mute() {
        change { it.copy(muted = !it.muted) }
        voice?.muted = state.value?.muted == true
    }

    fun speaker() {
        change { it.copy(speaker = !it.speaker) }
        voice?.route(state.value?.speaker == true)
    }

    fun camera() {
        change { it.copy(camera = !it.camera) }
        transport?.let { it.local = it.local.copy(camera = state.value?.camera == true) }
    }

    fun flip() = change { it.copy(front = !it.front) }

    val sender get() = transport

    private fun change(update: (CallState) -> CallState) =
        state.update {
            it?.let(update)
        }

    private fun watch(context: Context) {
        watcher?.cancel()
        watcher =
            scope.launch {
                while (isActive) {
                    delay(250)
                    val current = state.value ?: return@launch
                    if (current.phase == Phase.Ended) return@launch
                    tick(context, current)
                }
            }
    }

    private fun tick(
        context: Context,
        current: CallState,
    ) {
        val link = transport
        val incoming = current.phase == Phase.Incoming
        val limit =
            when {
                incoming -> RING_MILLIS
                current.outgoing -> RING_MILLIS + CONNECT_MILLIS
                else -> CONNECT_MILLIS
            }
        val waited = SystemClock.elapsedRealtime() - current.since
        if (current.connected == 0L && waited > limit) {
            val reached = link?.linked == true && current.phase != Phase.Connecting
            val reason =
                when {
                    incoming -> "Missed"
                    reached -> "No answer"
                    else -> "Call failed"
                }
            return end(context, reason)
        }
        link ?: return
        if (link.remote.ended) return end(context, "Call ended", signal = false)
        val connected = link.linked && link.remote.accepted && link.local.accepted
        if (connected && current.phase != Phase.Active) {
            change {
                it.copy(phase = Phase.Active, connected = SystemClock.elapsedRealtime())
            }
            if (current.outgoing) startMedia(context)
        }
        if (current.phase == Phase.Active && !link.linked) {
            change { it.copy(phase = Phase.Connecting) }
        }
        if (link.remote.camera != current.remoteCamera) {
            change { it.copy(remoteCamera = link.remote.camera) }
        }
    }

    private fun startMedia(context: Context) {
        val link = transport ?: return
        val current = state.value ?: return
        voice =
            CallAudio(context.applicationContext, link).also { it.route(current.speaker) }
    }

    private fun foreground(context: Context) =
        runCatching {
            context.startForegroundService(Intent(context, CallService::class.java))
        }

    @Synchronized
    fun end(
        context: Context,
        reason: String,
        signal: Boolean = true,
    ) {
        val current = state.value?.takeIf { it.phase != Phase.Ended } ?: return
        if (signal) signal(current.peer, "hangup", current.id)
        voice?.close()
        voice = null
        video.close()
        transport?.close()
        transport = null
        runCatching { server?.close() }
        server = null
        val control = Tor.control
        service?.let { runCatching { control?.delOnion(it) } }
        authorized?.let { runCatching { control?.onionClientAuthRemove(it) } }
        service = null
        authorized = null
        cancelRing(context)
        context.stopService(Intent(context, CallService::class.java))
        val seconds =
            if (current.connected > 0) {
                (SystemClock.elapsedRealtime() - current.connected) / 1000
            } else {
                null
            }
        val outcome =
            when {
                seconds != null -> clock(seconds)
                reason == "Call failed" -> "Failed"
                current.outgoing -> "Unanswered"
                reason == "Declined" -> "Declined"
                else -> "Missed"
            }
        history(current.peer, current.id, current.video, current.outgoing, outcome)
        if (outcome == "Missed") notifyMessage(context, current.peer)
        state.value = current.copy(phase = Phase.Ended, reason = reason)
        scope.launch {
            delay(1_500)
            state.update { if (it?.id == current.id) null else it }
        }
    }

    private fun signal(
        peer: String,
        kind: String,
        id: String,
        extra: JSONObject.() -> Unit = {},
    ) = Sync.queueTo(peer, JSONObject().put("kind", kind).put("id", id).apply(extra))

    private fun history(
        peer: String,
        id: String,
        video: Boolean,
        outgoing: Boolean,
        outcome: String,
    ) {
        if (Store.contact(peer) == null || Store.message(peer, id) != null) return
        val kind = if (video) "video call" else "call"
        val text =
            when (outcome) {
                "Missed", "Declined", "Unanswered", "Failed" -> "$outcome $kind"
                else -> "${kind.replaceFirstChar(Char::uppercase)} $outcome"
            }
        val message =
            Message(
                id = id,
                chat = peer,
                from = if (outgoing) "" else peer,
                text = text,
                at = System.currentTimeMillis(),
                status = if (outcome == "Missed") Status.Received else Status.Read,
                call = true,
            )
        Store.addMessage(message)
    }

    private fun ring(context: Context) {
        val current = state.value ?: return
        val reveal = Store.settings.value.effective.reveal != Reveal.Nothing
        val name = if (reveal) current.name else "Chat"
        val screen =
            PendingIntent.getActivity(
                context,
                0,
                Intent(context, CallActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            )
        val answer =
            PendingIntent.getActivity(
                context,
                1,
                Intent(context, CallActivity::class.java).setAction(ANSWER),
                PendingIntent.FLAG_IMMUTABLE,
            )
        val decline =
            PendingIntent.getBroadcast(
                context,
                2,
                Intent(context, CallReceiver::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            )
        val notification =
            Notification
                .Builder(context, CALLS_CHANNEL)
                .setSmallIcon(R.drawable.ic_call)
                .setContentTitle(name)
                .setContentText(
                    if (current.video) "Incoming video call" else "Incoming call",
                ).setCategory(Notification.CATEGORY_CALL)
                .setContentIntent(screen)
                .setOngoing(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.canUseFullScreenIntent()) {
            val person = Person.Builder().setName(name).build()
            notification
                .setFullScreenIntent(screen, true)
                .setStyle(Notification.CallStyle.forIncomingCall(person, decline, answer))
        } else {
            notification
                .addAction(Notification.Action.Builder(null, "Decline", decline).build())
                .addAction(Notification.Action.Builder(null, "Answer", answer).build())
        }
        val built = notification.build()
        built.flags = built.flags or Notification.FLAG_INSISTENT
        manager.notify(CALL_NOTIFICATION, built)
    }

    private fun cancelRing(context: Context) =
        context
            .getSystemService(
                NotificationManager::class.java,
            ).cancel(CALL_NOTIFICATION)
}

const val CALL_NOTIFICATION = 3
const val ANSWER = "org.nacre.chat.ANSWER"

fun clock(seconds: Long) = "%d:%02d".format(seconds / 60, seconds % 60)
