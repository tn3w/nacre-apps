package org.nacre.chat

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.view.Surface
import android.widget.Toast
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow

private const val MAX_SIDE = 1600

private const val QUALITY = 80

private const val LONGEST_SIDE = 854

private const val MAX_VIDEO_RATE = 600_000

private const val MIN_VIDEO_RATE = 100_000

private const val AUDIO_RATE = 48_000

const val MAX_SOURCE_SIDE = 4096

private const val TIMEOUT = 10_000L

val videoProgress = MutableStateFlow<Float?>(null)

class VideoTooLong(val seconds: Long) : Exception()

private class Overshoot : Exception()

private class Sample(val data: ByteArray, val time: Long, val flags: Int)

private class Track(
    val format: MediaFormat,
    val samples: List<Sample>,
    val rotation: Int = 0
) {
    val size get() = samples.sumOf { it.data.size }
}

private class Source(context: Context, uri: Uri, prefix: String) {
    val extractor = MediaExtractor().apply { setDataSource(context, uri, null) }
    val index = (0 until extractor.trackCount).firstOrNull {
        val mime = extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)
        mime?.startsWith(prefix) == true
    }
    val format = index?.let(extractor::getTrackFormat)

    init {
        index?.let(extractor::selectTrack)
    }
}

fun sendAttachment(
    context: Context,
    uri: Uri,
    send: (Pair<Attachment, ByteArray>) -> Unit
) {
    thread {
        runCatching { readAttachment(context, uri)?.let(send) }.onFailure {
            val text = if (it is VideoTooLong) {
                "Video too long: max about ${it.seconds} s"
            } else {
                "Couldn't read the file"
            }
            notify(context, text)
        }
    }
}

private fun readAttachment(context: Context, uri: Uri): Pair<Attachment, ByteArray>? {
    val own = uri.authority == "${context.packageName}.files"
    if (uri.scheme != "content" || own) return null
    val resolver = context.contentResolver
    val name = describe(resolver, uri)
    val mime = resolver.getType(uri) ?: "application/octet-stream"
    if (mime.startsWith("video/")) {
        val video = transcodeVideo(context, uri)
        return attachment("${name.substringBeforeLast('.')}.mp4", "video/mp4", video)
    }
    val photo = mime.startsWith("image/") && mime != "image/gif"
    val image = if (photo) shrink(resolver, uri) else null
    if (photo && image == null) {
        notify(context, "Couldn't process this photo")
        return null
    }
    val bytes = image ?: resolver.openInputStream(uri)?.use {
        it.readNBytes(MAX_ATTACHMENT + 1)
    } ?: return null

    if (bytes.size > MAX_ATTACHMENT) {
        notify(context, "Files over ${format(context, MAX_ATTACHMENT)} can't be sent")
        return null
    }
    if (image == null) return attachment(name, mime, bytes)
    return attachment("${name.substringBeforeLast('.')}.webp", "image/webp", bytes)
}

private fun attachment(name: String, mime: String, bytes: ByteArray) =
    Attachment(UUID.randomUUID().toString(), name, mime, bytes.size) to bytes

private fun describe(resolver: ContentResolver, uri: Uri): String {
    val columns = arrayOf(OpenableColumns.DISPLAY_NAME)
    val name = resolver.query(uri, columns, null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
    return name ?: uri.lastPathSegment ?: "file"
}

private fun shrink(resolver: ContentResolver, uri: Uri): ByteArray? = runCatching {
    val source = ImageDecoder.createSource(resolver, uri)
    val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val (width, height) = info.size.width to info.size.height
        val scale = MAX_SIDE.toFloat() / maxOf(width, height)
        if (scale < 1) {
            decoder.setTargetSize((width * scale).toInt(), (height * scale).toInt())
        }
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
    ByteArrayOutputStream().also {
        bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, QUALITY, it)
        bitmap.recycle()
    }.toByteArray()
}.getOrNull()

private fun format(context: Context, bytes: Int) =
    Formatter.formatShortFileSize(context, bytes.toLong())

private fun notify(context: Context, text: String) = context.mainExecutor.execute {
    Toast.makeText(context, text, Toast.LENGTH_LONG).show()
}

fun transcodeVideo(context: Context, uri: Uri): ByteArray {
    videoProgress.value = 0f
    val audio = Source(context, uri, "audio/")
    try {
        val sound = audio.format?.let { transcodeSound(audio, it) }
        val video = transcodePictures(context, uri, MAX_ATTACHMENT - (sound?.size ?: 0))
        val bytes = mux(context, listOfNotNull(video, sound), video.rotation)
        return bytes.takeIf { it.size <= MAX_ATTACHMENT }
            ?: throw VideoTooLong(maxSeconds())
    } finally {
        audio.extractor.release()
        videoProgress.value = null
    }
}

private fun transcodePictures(context: Context, uri: Uri, limit: Int): Track {
    var rate = 0L
    repeat(2) {
        val source = Source(context, uri, "video/")
        try {
            val format = source.format ?: error("No video track")
            val width = format.getInteger(MediaFormat.KEY_WIDTH)
            val height = format.getInteger(MediaFormat.KEY_HEIGHT)
            val duration = format.getLong(MediaFormat.KEY_DURATION)
            val sides = 1..MAX_SOURCE_SIDE
            if (width !in sides || height !in sides) error("Too large")
            if (duration <= 0) error("Unknown duration")
            if (rate == 0L) rate = limit * 8L * 9 / 10 * 1_000_000 / duration
            rate = rate.coerceAtMost(MAX_VIDEO_RATE.toLong())
            if (rate < MIN_VIDEO_RATE) throw VideoTooLong(maxSeconds())
            try {
                return transcodeFrames(source, format, rate.toInt(), duration, limit)
            } catch (overshoot: Overshoot) {
                rate = rate * 7 / 10
            }
        } finally {
            source.extractor.release()
        }
    }
    throw VideoTooLong(maxSeconds())
}

private fun maxSeconds() = MAX_ATTACHMENT * 8L * 9 / 10 / (MIN_VIDEO_RATE + AUDIO_RATE)

private fun quality(rate: Int) = when {
    rate >= 300_000 -> LONGEST_SIDE to 30
    rate >= 180_000 -> 640 to 24
    else -> 480 to 15
}

private fun decoderFor(format: MediaFormat): MediaCodec {
    val mime = format.getString(MediaFormat.KEY_MIME)!!
    val software = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull {
        !it.isEncoder && it.isSoftwareOnly && it.supportedTypes.contains(mime)
    }
    return software?.let { MediaCodec.createByCodecName(it.name) }
        ?: MediaCodec.createDecoderByType(mime)
}

private fun MediaFormat.getIntegerOrZero(key: String) =
    if (containsKey(key)) getInteger(key) else 0

private fun scaled(width: Int, height: Int, longest: Int): Pair<Int, Int> {
    val scale = minOf(1f, longest.toFloat() / maxOf(width, height))
    fun aligned(side: Int) = ((side * scale).toInt() / 16 * 16).coerceAtLeast(16)
    return aligned(width) to aligned(height)
}

private fun transcodeFrames(
    source: Source,
    input: MediaFormat,
    rate: Int,
    duration: Long,
    limit: Int
): Track {
    val (longest, fps) = quality(rate)
    val (width, height) = scaled(
        input.getInteger(MediaFormat.KEY_WIDTH),
        input.getInteger(MediaFormat.KEY_HEIGHT),
        longest
    )
    val output = MediaFormat.createVideoFormat(
        MediaFormat.MIMETYPE_VIDEO_AVC,
        width,
        height
    ).apply {
        setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
        )
        setInteger(MediaFormat.KEY_BIT_RATE, rate)
        setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
    }
    val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    val cbr = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
    val capabilities = encoder.codecInfo
        .getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).encoderCapabilities
    if (capabilities?.isBitrateModeSupported(cbr) == true) {
        output.setInteger(MediaFormat.KEY_BITRATE_MODE, cbr)
    }
    encoder.configure(output, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    val renderer = Renderer(encoder.createInputSurface())
    encoder.start()
    val decoder = decoderFor(input)
    decoder.configure(input, renderer.decoderSurface, null, 0)
    decoder.start()

    val samples = mutableListOf<Sample>()
    val info = MediaCodec.BufferInfo()
    var format: MediaFormat? = null
    var next = 0L
    try {
        while (true) {
            feed(source.extractor, decoder)
            format = drain(encoder, samples, limit) ?: format
            if (samples.lastOrNull()?.isEnd() == true) break
            val index = decoder.dequeueOutputBuffer(info, TIMEOUT)
            if (index < 0) continue
            val frame = info.size > 0
            decoder.releaseOutputBuffer(index, frame)
            if (frame) {
                val keep = info.presentationTimeUs >= next
                if (keep) next = info.presentationTimeUs + 1_000_000L / fps - 1_000
                renderer.draw(info.presentationTimeUs, keep)
                videoProgress.value =
                    0.1f + info.presentationTimeUs.toFloat() / duration * 0.9f
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                encoder.signalEndOfInputStream()
            }
        }
    } finally {
        decoder.release()
        encoder.release()
        renderer.release()
    }
    return Track(format!!, samples, input.getIntegerOrZero(MediaFormat.KEY_ROTATION))
}

private fun transcodeSound(source: Source, input: MediaFormat): Track {
    val rate = input.getInteger(MediaFormat.KEY_SAMPLE_RATE)
    val channels = input.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
    val output = MediaFormat.createAudioFormat(
        MediaFormat.MIMETYPE_AUDIO_AAC,
        rate,
        1
    ).apply {
        setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_RATE)
        setInteger(
            MediaFormat.KEY_AAC_PROFILE,
            MediaCodecInfo.CodecProfileLevel.AACObjectLC
        )
    }
    val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    encoder.configure(output, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    encoder.start()
    val decoder = decoderFor(input)
    decoder.configure(input, null, null, 0)
    decoder.start()

    val samples = mutableListOf<Sample>()
    val info = MediaCodec.BufferInfo()
    var format: MediaFormat? = null
    var pending = ByteBuffer.allocate(0)
    var decoded = false
    var written = 0L
    try {
        while (samples.lastOrNull()?.isEnd() != true) {
            feed(source.extractor, decoder)
            format = drain(encoder, samples, MAX_ATTACHMENT) ?: format
            if (!pending.hasRemaining() && !decoded) {
                val index = decoder.dequeueOutputBuffer(info, TIMEOUT)
                if (index >= 0) {
                    pending = mono(decoder.getOutputBuffer(index)!!, info, channels)
                    decoded = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    decoder.releaseOutputBuffer(index, false)
                }
            }
            if (!pending.hasRemaining() && !decoded) continue
            val index = encoder.dequeueInputBuffer(TIMEOUT)
            if (index < 0) continue
            val buffer = encoder.getInputBuffer(index)!!
            val count = minOf(buffer.remaining(), pending.remaining())
            buffer.put(pending.array(), pending.position(), count)
            pending.position(pending.position() + count)
            val end = decoded && !pending.hasRemaining()
            val flags = if (end) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
            encoder.queueInputBuffer(index, 0, count, written * 1_000_000 / rate, flags)
            written += count / 2
        }
    } finally {
        decoder.release()
        encoder.release()
    }
    videoProgress.value = 0.1f
    return Track(format!!, samples)
}

private fun mono(
    buffer: ByteBuffer,
    info: MediaCodec.BufferInfo,
    channels: Int
): ByteBuffer {
    buffer.position(info.offset).limit(info.offset + info.size)
    val input = buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
    val frames = input.remaining() / channels
    val output = ByteBuffer.allocate(frames * 2).order(ByteOrder.nativeOrder())
    repeat(frames) {
        var sum = 0
        repeat(channels) { sum += input.get() }
        output.putShort((sum / channels).toShort())
    }
    return output.apply { flip() }
}

private fun Sample.isEnd() = flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0

private fun feed(extractor: MediaExtractor, decoder: MediaCodec) {
    val index = decoder.dequeueInputBuffer(0)
    if (index < 0) return
    val size = extractor.readSampleData(decoder.getInputBuffer(index)!!, 0)
    if (size < 0) {
        decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        return
    }
    decoder.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
    extractor.advance()
}

private fun drain(
    encoder: MediaCodec,
    samples: MutableList<Sample>,
    limit: Int
): MediaFormat? {
    val info = MediaCodec.BufferInfo()
    var format: MediaFormat? = null
    while (true) {
        val index = encoder.dequeueOutputBuffer(info, 0)
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) format = encoder.outputFormat
        if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return format
        if (index < 0) continue
        val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
        val buffer = encoder.getOutputBuffer(index)!!
        buffer.position(info.offset).limit(info.offset + info.size)
        val data = ByteArray(if (config) 0 else info.size).also { buffer.get(it) }
        encoder.releaseOutputBuffer(index, false)
        if (!config) samples += Sample(data, info.presentationTimeUs, info.flags)
        if (samples.sumOf { it.data.size } > limit) throw Overshoot()
        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return format
    }
}

private fun mux(context: Context, tracks: List<Track>, rotation: Int): ByteArray {
    val file = File.createTempFile("video", ".mp4", context.cacheDir)
    try {
        val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer.setOrientationHint(rotation)
        val indices = tracks.map { muxer.addTrack(it.format) }
        muxer.start()
        val info = MediaCodec.BufferInfo()
        tracks.zip(indices).forEach { (track, index) ->
            track.samples.filter { it.data.isNotEmpty() }.forEach {
                info.set(0, it.data.size, it.time, it.flags)
                muxer.writeSampleData(index, ByteBuffer.wrap(it.data), info)
            }
        }
        muxer.stop()
        muxer.release()
        return file.readBytes()
    } finally {
        file.delete()
    }
}

private class Renderer(private val encoderSurface: Surface) {
    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val context: android.opengl.EGLContext
    private val surface: android.opengl.EGLSurface
    private val texture: SurfaceTexture
    private val frames = Semaphore(0)
    private val matrix = FloatArray(16)
    private val program: Int
    val decoderSurface: Surface

    init {
        EGL14.eglInitialize(display, null, 0, null, 0)
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, IntArray(1), 0)
        val version = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        context =
            EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, version, 0)
        val none = intArrayOf(EGL14.EGL_NONE)
        surface =
            EGL14.eglCreateWindowSurface(display, configs[0], encoderSurface, none, 0)
        EGL14.eglMakeCurrent(display, surface, surface, context)

        program = program()
        val textures = IntArray(1).also { GLES20.glGenTextures(1, it, 0) }
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textures[0])
        texture = SurfaceTexture(textures[0])
        texture.setOnFrameAvailableListener { frames.release() }
        decoderSurface = Surface(texture)
    }

    fun draw(time: Long, keep: Boolean) {
        if (!frames.tryAcquire(2, TimeUnit.SECONDS)) error("Frame timeout")
        texture.updateTexImage()
        if (!keep) return
        texture.getTransformMatrix(matrix)
        GLES20.glUniformMatrix4fv(
            GLES20.glGetUniformLocation(program, "matrix"),
            1,
            false,
            matrix,
            0
        )
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        EGLExt.eglPresentationTimeANDROID(display, surface, time * 1000)
        EGL14.eglSwapBuffers(display, surface)
    }

    fun release() {
        decoderSurface.release()
        texture.release()
        EGL14.eglDestroySurface(display, surface)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglTerminate(display)
        encoderSurface.release()
    }

    private fun program(): Int {
        val vertex = """
            attribute vec2 position;
            uniform mat4 matrix;
            varying vec2 coordinate;
            void main() {
                gl_Position = vec4(position * 2.0 - 1.0, 0.0, 1.0);
                coordinate = (matrix * vec4(position, 0.0, 1.0)).xy;
            }
        """
        val fragment = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES frame;
            varying vec2 coordinate;
            void main() { gl_FragColor = texture2D(frame, coordinate); }
        """
        val program = GLES20.glCreateProgram()
        listOf(GLES20.GL_VERTEX_SHADER to vertex, GLES20.GL_FRAGMENT_SHADER to fragment)
            .forEach { (type, code) ->
                val shader = GLES20.glCreateShader(type)
                GLES20.glShaderSource(shader, code)
                GLES20.glCompileShader(shader)
                GLES20.glAttachShader(program, shader)
            }
        GLES20.glLinkProgram(program)
        GLES20.glUseProgram(program)
        val corners = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
        val buffer = ByteBuffer.allocateDirect(corners.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().put(corners).position(0)
        val position = GLES20.glGetAttribLocation(program, "position")
        GLES20.glEnableVertexAttribArray(position)
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, buffer)
        return program
    }
}
