package org.nacre.chat

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Bundle
import android.view.Surface
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import kotlinx.coroutines.flow.MutableStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

private const val OPUS = MediaFormat.MIMETYPE_AUDIO_OPUS
private const val AVC = MediaFormat.MIMETYPE_VIDEO_AVC
private const val INPUT_RATE = 16_000
private const val OUTPUT_RATE = 48_000
private const val VOICE_BITRATE = 24_000
private const val FRAME_RATE = 15
private const val MAX_PIXELS = 1280 * 720

class CallAudio(
    private val context: Context,
    private val transport: CallTransport,
) {
    private val audio = context.getSystemService(AudioManager::class.java)

    @Volatile
    private var running = true

    @Volatile
    var muted = false

    init {
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        thread(name = "call-mic") { runCatching(::capture) }
        thread(name = "call-speaker") { runCatching(::play) }
    }

    fun route(speaker: Boolean) {
        val type =
            if (speaker) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            } else {
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            }
        val device = audio.availableCommunicationDevices.find { it.type == type }
        if (device == null) {
            audio.clearCommunicationDevice()
        } else {
            audio.setCommunicationDevice(device)
        }
    }

    private fun capture() {
        val permission = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
        if (permission != PackageManager.PERMISSION_GRANTED) return
        val frame = INPUT_RATE / 1000 * FRAME_MILLIS * 2
        val minimum =
            AudioRecord.getMinBufferSize(
                INPUT_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        val recorder =
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                INPUT_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minimum, frame * 4),
            )
        AcousticEchoCanceler.create(recorder.audioSessionId)?.enabled = true
        NoiseSuppressor.create(recorder.audioSessionId)?.enabled = true
        val format = MediaFormat.createAudioFormat(OPUS, INPUT_RATE, 1)
        format.setInteger(MediaFormat.KEY_BIT_RATE, VOICE_BITRATE)
        val encoder = MediaCodec.createEncoderByType(OPUS)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
        recorder.startRecording()
        val pcm = ByteArray(frame)
        var sequence = 0
        var samples = 0L
        try {
            while (running) {
                if (recorder.read(pcm, 0, frame) != frame) continue
                if (muted) pcm.fill(0)
                val index = encoder.dequeueInputBuffer(10_000)
                if (index >= 0) {
                    encoder.getInputBuffer(index)?.apply {
                        clear()
                        put(pcm)
                    }
                    val time = samples * 1_000_000 / INPUT_RATE
                    encoder.queueInputBuffer(index, 0, frame, time, 0)
                    samples += frame / 2
                }
                drain(encoder) { bytes, _ ->
                    transport.send(Packet(AUDIO, sequence++, transport.now, bytes))
                }
            }
        } finally {
            recorder.release()
            encoder.release()
        }
    }

    private fun play() {
        val frame = OUTPUT_RATE / 1000 * FRAME_MILLIS * 2
        val attributes =
            AudioAttributes
                .Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        val track =
            AudioTrack
                .Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(
                    AudioFormat
                        .Builder()
                        .setSampleRate(OUTPUT_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                ).setBufferSizeInBytes(frame * 4)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
        val decoder = MediaCodec.createDecoderByType(OPUS)
        decoder.configure(opusFormat(), null, null, 0)
        decoder.start()
        track.play()
        var last = ByteArray(frame)
        var silent = 0
        try {
            while (running) {
                val decoded =
                    transport.jitter.pop(transport.now)?.let {
                        decode(decoder, it)
                    }
                silent = if (decoded == null) silent + 1 else 0
                last = decoded ?: conceal(last, silent, frame)
                track.write(last, 0, last.size)
            }
        } finally {
            track.release()
            decoder.release()
        }
    }

    private fun decode(
        decoder: MediaCodec,
        payload: ByteArray,
    ): ByteArray? {
        val index = decoder.dequeueInputBuffer(10_000)
        if (index < 0) return null
        decoder.getInputBuffer(index)?.apply {
            clear()
            put(payload)
        }
        decoder.queueInputBuffer(index, 0, payload.size, 0, 0)
        val info = MediaCodec.BufferInfo()
        val output = decoder.dequeueOutputBuffer(info, 20_000)
        if (output < 0) return null
        val bytes = ByteArray(info.size)
        decoder.getOutputBuffer(output)?.get(bytes)
        decoder.releaseOutputBuffer(output, false)
        return bytes
    }

    private fun conceal(
        last: ByteArray,
        silent: Int,
        frame: Int,
    ): ByteArray {
        if (silent > 3 || last.size != frame) return ByteArray(frame)
        val samples = ByteBuffer.wrap(last).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val faded = ByteBuffer.allocate(frame).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frame / 2) { faded.putShort((samples.get(it) / 2).toShort()) }
        return faded.array()
    }

    private fun opusFormat(): MediaFormat {
        val head =
            ByteBuffer
                .allocate(19)
                .order(ByteOrder.LITTLE_ENDIAN)
                .put("OpusHead".toByteArray())
                .put(1)
                .put(1)
                .putShort(0)
                .putInt(INPUT_RATE)
                .putShort(0)
                .put(0)
                .array()

        fun nanos(value: Long) =
            ByteBuffer
                .allocate(8)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putLong(value)
                .array()
        return MediaFormat.createAudioFormat(OPUS, OUTPUT_RATE, 1).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(head))
            setByteBuffer("csd-1", ByteBuffer.wrap(nanos(0)))
            setByteBuffer("csd-2", ByteBuffer.wrap(nanos(80_000_000)))
        }
    }

    fun close() {
        running = false
        audio.clearCommunicationDevice()
        audio.mode = AudioManager.MODE_NORMAL
    }
}

private fun drain(
    codec: MediaCodec,
    config: (ByteArray) -> Unit = {},
    send: (ByteArray, Boolean) -> Unit,
) {
    val info = MediaCodec.BufferInfo()
    while (true) {
        val index = codec.dequeueOutputBuffer(info, 0)
        if (index < 0) return
        val bytes = ByteArray(info.size)
        codec.getOutputBuffer(index)?.get(bytes)
        codec.releaseOutputBuffer(index, false)
        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
            config(bytes)
        } else {
            send(bytes, key)
        }
    }
}

class CallVideo : ImageAnalysis.Analyzer {
    val rotation = MutableStateFlow(0)
    val size = MutableStateFlow(0 to 0)
    private var encoder: MediaCodec? = null
    private var encoded = 0 to 0
    private var parameters = ByteArray(0)
    private var bitrate = 0
    private var sequence = 0
    private var lastFrame = 0L
    private var decoder: MediaCodec? = null
    private var surface: Surface? = null
    private var waitingForKey = true

    override fun analyze(image: ImageProxy) {
        image.use { runCatching { encode(it) } }
    }

    @Synchronized
    private fun encode(image: ImageProxy) {
        val transport = Calls.sender ?: return
        if (Calls.state.value?.camera != true) return
        val now = image.imageInfo.timestamp
        if (now - lastFrame < 1_000_000_000L / FRAME_RATE) return
        lastFrame = now
        val codec = encoderFor(image.width, image.height, transport.bitrate)
        if (transport.bitrate != bitrate) {
            bitrate = transport.bitrate
            codec.setParameters(bundle(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrate))
        }
        if (transport.keyFrameNeeded) {
            codec.setParameters(bundle(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0))
        }
        val index = codec.dequeueInputBuffer(10_000)
        if (index >= 0) {
            codec.getInputImage(index)?.let { copy(image, it) }
            val bytes = image.width * image.height * 3 / 2
            codec.queueInputBuffer(index, 0, bytes, now / 1000, 0)
        }
        val turn = (image.imageInfo.rotationDegrees / 90).toByte()
        drain(codec, { parameters = it }) { bytes, key ->
            val payload =
                byteArrayOf(turn) + (if (key) parameters else ByteArray(0)) + bytes
            transport.send(
                Packet(if (key) KEY_FRAME else VIDEO, sequence++, transport.now, payload),
            )
        }
    }

    private fun encoderFor(
        width: Int,
        height: Int,
        rate: Int,
    ): MediaCodec {
        encoder?.takeIf { encoded == width to height }?.let { return it }
        encoder?.release()
        val format =
            MediaFormat.createVideoFormat(AVC, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
                )
                setInteger(MediaFormat.KEY_BIT_RATE, rate)
                setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
        val codec = MediaCodec.createEncoderByType(AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        encoder = codec
        encoded = width to height
        bitrate = rate
        return codec
    }

    private fun copy(
        source: ImageProxy,
        target: android.media.Image,
    ) {
        source.planes.zip(target.planes).forEachIndexed { plane, (from, to) ->
            val shift = if (plane == 0) 0 else 1
            val width = source.width shr shift
            val height = source.height shr shift
            val input = from.buffer
            val output = to.buffer
            repeat(height) { row ->
                repeat(width) { column ->
                    val value =
                        input.get(
                            row * from.rowStride + column * from.pixelStride,
                        )
                    output.put(row * to.rowStride + column * to.pixelStride, value)
                }
            }
        }
    }

    @Synchronized
    fun show(target: Surface?) {
        decoder?.release()
        decoder = null
        surface = target
        waitingForKey = true
    }

    @Synchronized
    fun receive(packet: Packet) {
        val target = surface ?: return
        if (packet.payload.size < 2) return
        val key = packet.type == KEY_FRAME
        if (waitingForKey && !key) return
        rotation.value = packet.payload[0].toInt().coerceIn(0, 3) * 90
        runCatching {
            val codec = decoder ?: decoderFor(target)
            waitingForKey = false
            val index = codec.dequeueInputBuffer(20_000)
            if (index < 0) return
            val body = packet.payload.copyOfRange(1, packet.payload.size)
            codec.getInputBuffer(index)?.apply {
                clear()
                put(body)
            }
            codec.queueInputBuffer(index, 0, body.size, packet.time * 1000L, 0)
            render(codec)
        }.onFailure { show(target) }
    }

    private fun decoderFor(target: Surface): MediaCodec {
        val format =
            MediaFormat.createVideoFormat(AVC, 640, 480).apply {
                setInteger(MediaFormat.KEY_MAX_WIDTH, 1280)
                setInteger(MediaFormat.KEY_MAX_HEIGHT, 1280)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65_536)
            }
        return MediaCodec.createDecoderByType(AVC).also {
            it.configure(format, target, null, 0)
            it.start()
            decoder = it
        }
    }

    private fun render(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = codec.outputFormat
                val width = format.getInteger(MediaFormat.KEY_WIDTH)
                val height = format.getInteger(MediaFormat.KEY_HEIGHT)
                check(width * height <= MAX_PIXELS)
                size.value = width to height
                continue
            }
            if (index < 0) return
            codec.releaseOutputBuffer(index, true)
        }
    }

    @Synchronized
    fun close() {
        encoder?.release()
        encoder = null
        decoder?.release()
        decoder = null
        surface = null
        size.value = 0 to 0
    }
}

private fun bundle(
    key: String,
    value: Int,
) = Bundle().apply { putInt(key, value) }
