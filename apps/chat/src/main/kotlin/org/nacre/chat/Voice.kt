package org.nacre.chat

import android.content.Context
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.SystemClock
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

private const val VOICE_RATE = 16_000
private val speeds = listOf(1f, 1.5f, 2f)

data class Playback(
    val id: String,
    val sender: String,
    val position: Int,
    val duration: Int,
    val playing: Boolean,
    val speed: Float
)

object VoicePlayer {
    val state = MutableStateFlow<Playback?>(null)
    private val scope = CoroutineScope(Dispatchers.Main)
    private var player: MediaPlayer? = null
    private var ticker: Job? = null

    fun toggle(context: Context, attachment: Attachment, sender: String) {
        val current = state.value
        if (current?.id == attachment.id) return playPause()
        close()
        val uri = Store.openable(context, attachment) ?: return
        val media = MediaPlayer.create(context, uri) ?: return
        media.setOnCompletionListener { close() }
        player = media
        state.value = Playback(attachment.id, sender, 0, media.duration, false, 1f)
        resume()
    }

    fun playPause() {
        if (state.value?.playing == true) pause() else resume()
    }

    fun seek(fraction: Float) {
        val media = player ?: return
        val position = (media.duration * fraction).toInt()
        media.seekTo(position)
        state.value = state.value?.copy(position = position)
    }

    fun cycleSpeed() {
        val current = state.value ?: return
        val speed = speeds[(speeds.indexOf(current.speed) + 1) % speeds.size]
        state.value = current.copy(speed = speed)
        if (current.playing) applySpeed()
    }

    fun close() {
        ticker?.cancel()
        player?.release()
        player = null
        state.value = null
    }

    private fun pause() {
        player?.pause()
        ticker?.cancel()
        state.value = state.value?.copy(playing = false)
    }

    private fun resume() {
        val media = player ?: return
        media.start()
        applySpeed()
        state.value = state.value?.copy(playing = true)
        ticker?.cancel()
        ticker = scope.launch {
            while (true) {
                state.value = state.value?.copy(position = media.currentPosition)
                delay(100)
            }
        }
    }

    private fun applySpeed() {
        val media = player ?: return
        val speed = state.value?.speed ?: 1f
        media.playbackParams = media.playbackParams.setSpeed(speed)
    }
}

class VoiceRecorder(context: Context, onFull: () -> Unit) {
    private val file = File(context.cacheDir, "open/voice.ogg").apply {
        parentFile?.mkdirs()
    }
    private val started = SystemClock.elapsedRealtime()
    private val recorder = MediaRecorder(context).apply {
        setAudioSource(MediaRecorder.AudioSource.MIC)
        setOutputFormat(MediaRecorder.OutputFormat.OGG)
        setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
        setAudioChannels(1)
        setAudioSamplingRate(VOICE_RATE)
        setAudioEncodingBitRate(VOICE_RATE)
        setMaxFileSize(MAX_ATTACHMENT.toLong())
        setOnInfoListener { _, what, _ ->
            if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) onFull()
        }
        setOutputFile(file)
        prepare()
        start()
    }

    fun finish(): Pair<Attachment, ByteArray>? {
        val stopped = runCatching { recorder.stop() }.isSuccess
        recorder.release()
        val bytes = file.readBytes().also { file.delete() }
        val short = SystemClock.elapsedRealtime() - started < 500
        if (!stopped || short || bytes.isEmpty()) return null
        val id = UUID.randomUUID().toString()
        return Attachment(id, "Voice message.ogg", "audio/ogg", bytes.size, true) to bytes
    }

    fun cancel() {
        runCatching { recorder.stop() }
        recorder.release()
        file.delete()
    }
}

private fun clock(millis: Int): String {
    val seconds = millis / 1000
    return "%d:%02d".format(seconds / 60, seconds % 60)
}

private fun speedLabel(speed: Float) =
    if (speed == speed.toInt().toFloat()) "${speed.toInt()}×" else "$speed×"

@Composable
fun VoiceBubble(attachment: Attachment, sender: String) {
    val context = LocalContext.current
    val playback by VoicePlayer.state.collectAsState()
    val current = playback?.takeIf { it.id == attachment.id }
    val estimate = attachment.size * 8_000L / VOICE_RATE
    val duration = current?.duration ?: estimate.toInt()
    val progress =
        current?.let { it.position / it.duration.coerceAtLeast(1).toFloat() } ?: 0f
    val color = LocalContentColor.current

    Row(Modifier.width(260.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton({ VoicePlayer.toggle(context, attachment, sender) }) {
            PlayIcon(current?.playing == true)
        }
        Column(Modifier.weight(1f)) {
            ScrubBar(progress, color) { if (current != null) VoicePlayer.seek(it) }
            Text(
                clock(if (current != null) current.position else duration),
                style = MaterialTheme.typography.labelSmall
            )
        }
        if (current != null) {
            Text(
                speedLabel(current.speed),
                Modifier.padding(start = 8.dp)
                    .clip(CircleShape)
                    .background(color.copy(alpha = 0.15f))
                    .clickable { VoicePlayer.cycleSpeed() }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun PlayIcon(playing: Boolean) {
    val icon = if (playing) R.drawable.ic_pause else R.drawable.ic_play
    Icon(painterResource(icon), if (playing) "Pause" else "Play")
}

@Composable
private fun ScrubBar(progress: Float, color: Color, seek: (Float) -> Unit) {
    fun fraction(x: Float, width: Int) = (x / width).coerceIn(0f, 1f)
    Canvas(
        Modifier.fillMaxWidth()
            .height(24.dp)
            .pointerInput(Unit) { detectTapGestures { seek(fraction(it.x, size.width)) } }
            .pointerInput(Unit) {
                detectHorizontalDragGestures { change, _ ->
                    seek(fraction(change.position.x, size.width))
                }
            }
    ) {
        val middle = size.height / 2
        val stroke = 3.dp.toPx()
        val end = size.width * progress
        drawLine(
            color.copy(alpha = 0.3f),
            Offset(0f, middle),
            Offset(size.width, middle),
            stroke
        )
        drawLine(color, Offset(0f, middle), Offset(end, middle), stroke)
        drawCircle(color, 6.dp.toPx(), Offset(end.coerceAtLeast(6.dp.toPx()), middle))
    }
}

@Composable
fun VoiceBar(modifier: Modifier = Modifier) {
    val playback by VoicePlayer.state.collectAsState()
    val current = playback ?: return
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = modifier) {
        Column {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(VoicePlayer::playPause) { PlayIcon(current.playing) }
                Column(Modifier.weight(1f)) {
                    Text(
                        current.sender,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1
                    )
                    Text(
                        "Voice message · ${clock(
                            current.position
                        )} / ${clock(current.duration)}",
                        style = MaterialTheme.typography.labelSmall
                    )
                }
                IconButton(VoicePlayer::close) {
                    Icon(painterResource(R.drawable.ic_close), "Close")
                }
            }
            LinearProgressIndicator(
                { current.position / current.duration.coerceAtLeast(1).toFloat() },
                Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
fun RecordingBar(
    started: Long,
    locked: Boolean,
    onDelete: () -> Unit,
    modifier: Modifier
) {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = SystemClock.elapsedRealtime()
            delay(200)
        }
    }
    val pulse by rememberInfiniteTransition().animateFloat(
        1f,
        0.2f,
        infiniteRepeatable(tween(600), RepeatMode.Reverse)
    )
    Row(
        modifier.clip(RoundedCornerShape(28.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (locked) {
            Icon(
                painterResource(R.drawable.ic_delete),
                "Delete recording",
                Modifier.clickable(onClick = onDelete).padding(end = 12.dp),
                tint = MaterialTheme.colorScheme.error
            )
        }
        Box(
            Modifier.size(10.dp)
                .alpha(pulse)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.error)
        )
        Text(clock((now - started).toInt()), Modifier.padding(start = 8.dp).weight(1f))
        if (!locked) {
            Text(
                "‹ Slide to cancel",
                color = MaterialTheme.colorScheme.outline,
                style = MaterialTheme.typography.bodyMedium
            )
        }
    }
}
