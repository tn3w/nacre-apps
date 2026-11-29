package org.nacre.chat

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.nacre.core.Palette

private const val POSTER_SIDE = 480
private const val MAX_VIDEO_SIDE = 4096

private class Poster(val uri: Uri, val frame: Bitmap, val duration: Long)

private fun poster(context: Context, attachment: Attachment): Poster? = runCatching {
    val uri = Store.openable(context, attachment) ?: return null
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(context, uri)
        fun number(key: Int) = retriever.extractMetadata(key)?.toLongOrNull() ?: 0
        val width = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
        val height = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
        if (width !in 1..MAX_VIDEO_SIDE || height !in 1..MAX_VIDEO_SIDE) return null
        val scale = minOf(1f, POSTER_SIDE.toFloat() / maxOf(width, height))
        val frame = retriever.getScaledFrameAtTime(
            0,
            MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
            (width * scale).toInt(),
            (height * scale).toInt()
        ) ?: return null
        Poster(uri, frame, number(MediaMetadataRetriever.METADATA_KEY_DURATION))
    } finally {
        retriever.release()
    }
}.getOrNull()

@Composable
fun VideoBubble(attachment: Attachment, fallback: @Composable () -> Unit) {
    val context = LocalContext.current
    var playing by remember { mutableStateOf(false) }
    val poster by produceState<Poster?>(null, attachment.id) {
        value = withContext(Dispatchers.IO) { poster(context, attachment) }
    }
    val current = poster ?: return fallback()

    Box(
        Modifier.widthIn(max = 260.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable { playing = true },
        contentAlignment = Alignment.Center
    ) {
        Image(current.frame.asImageBitmap(), attachment.name)
        Box(
            Modifier.size(52.dp)
                .clip(CircleShape)
                .background(Palette.Ink.copy(alpha = 0.5f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painterResource(R.drawable.ic_play),
                "Play",
                tint = Palette.Paper
            )
        }
        val seconds = current.duration / 1000
        Text(
            "%d:%02d".format(seconds / 60, seconds % 60),
            Modifier.align(Alignment.BottomStart)
                .padding(8.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Palette.Ink.copy(alpha = 0.5f))
                .padding(horizontal = 6.dp, vertical = 2.dp),
            color = Palette.Paper,
            style = MaterialTheme.typography.labelSmall
        )
    }
    if (playing) Player(current.uri) { playing = false }
}

@Composable
private fun Player(uri: Uri, close: () -> Unit) {
    Dialog(close, DialogProperties(usePlatformDefaultWidth = false)) {
        Box(
            Modifier.fillMaxSize().background(Palette.Ink),
            contentAlignment = Alignment.Center
        ) {
            AndroidView({ context ->
                VideoView(context).apply {
                    setMediaController(
                        MediaController(context).also {
                            it.setAnchorView(this)
                        }
                    )
                    setVideoURI(uri)
                    setOnCompletionListener { close() }
                    start()
                }
            }, Modifier.fillMaxSize())
        }
    }
}
