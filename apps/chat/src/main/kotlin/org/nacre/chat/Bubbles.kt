package org.nacre.chat

import androidx.core.net.toUri
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.text.format.DateFormat
import android.text.format.Formatter
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.nacre.core.Palette

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Bubble(
    message: Message,
    showAuthor: Boolean,
    tail: Boolean,
    now: Long,
    select: () -> Unit
) {
    if (message.call) return CallEntry(message, select)
    val colors = MaterialTheme.colorScheme
    val mine = message.mine
    val corner = if (tail) 4.dp else 18.dp
    val shape =
        if (mine) {
            RoundedCornerShape(18.dp, 18.dp, corner, 18.dp)
        } else {
            RoundedCornerShape(18.dp, 18.dp, 18.dp, corner)
        }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = if (tail) 6.dp else 1.dp)
            .padding(start = if (mine) 48.dp else 0.dp, end = if (mine) 0.dp else 48.dp),
        horizontalAlignment = if (mine) Alignment.End else Alignment.Start
    ) {
        Surface(
            color = if (mine) ownBubble() else colors.surfaceContainer,
            contentColor = colors.onSurface,
            shape = shape,
            modifier =
                Modifier
                    .widthIn(max = 300.dp)
                    .combinedClickable(onLongClick = select, onClick = {})
        ) {
            Column(
                Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (showAuthor && !mine) {
                    Text(
                        Store.name(message.from),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
                if (message.forwarded) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val size = Modifier.size(14.dp)
                        Icon(painterResource(R.drawable.ic_forward), null, size)
                        Text(
                            "Forwarded",
                            style = MaterialTheme.typography.labelSmall,
                            fontStyle = FontStyle.Italic
                        )
                    }
                }
                message.reply?.let { Store.message(message.chat, it) }?.let { quoted ->
                    Column(
                        Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(LocalContentColor.current.copy(alpha = 0.12f))
                            .padding(8.dp)
                    ) {
                        Text(
                            Store.name(quoted.from),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            preview(quoted, false).substringAfter(": "),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2
                        )
                    }
                }
                if (message.deleted) {
                    Text("This message was deleted", fontStyle = FontStyle.Italic)
                }
                message.attachment?.let { AttachmentView(it, message.from) }
                if (message.text.isNotEmpty()) MessageText(message.text)
                Row(
                    Modifier.align(Alignment.End),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (message.expireAt > 0) {
                        Icon(
                            painterResource(R.drawable.ic_timer),
                            "Disappears in",
                            Modifier.size(12.dp),
                            tint = faded()
                        )
                    }
                    Text(
                        footer(message, now),
                        style = MaterialTheme.typography.labelSmall,
                        color = faded()
                    )
                    if (mine && !message.deleted) StatusIcon(message.status)
                }
            }
        }
        val summary =
            message.reactions.values
                .groupingBy { it }
                .eachCount()
                .entries
                .joinToString(" ") { (emoji, count) ->
                    if (count > 1) "$emoji $count" else emoji
                }
        Pop(summary.isNotEmpty()) {
            Surface(
                shape = CircleShape,
                color = colors.surfaceVariant,
                border = BorderStroke(2.dp, colors.surface),
                modifier = Modifier.offset(y = (-6).dp).padding(horizontal = 8.dp)
            ) {
                AnimatedContent(summary, Modifier.animateContentSize()) {
                    Text(it, Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
                }
            }
        }
    }
}

@Composable
private fun faded() = LocalContentColor.current.copy(alpha = 0.7f)

private fun footer(message: Message, now: Long) = buildList {
    val left = (message.expireAt - now) / 1000
    if (message.expireAt > 0) add(duration(left.coerceAtLeast(0)))
    if (message.edited) add("edited")
    add(DateFormat.format("HH:mm", message.at).toString())
}.joinToString(" · ")

@Composable
private fun MessageText(text: String) {
    val context = LocalContext.current
    var confirming by remember { mutableStateOf(false) }
    val lockdown = Store.settings.collectAsState().value.lockdown
    val geo = Regex("geo:-?[0-9.]+,-?[0-9.]+").find(text)?.value?.takeUnless { lockdown }
    val modifier = if (geo == null) Modifier else Modifier.clickable { confirming = true }
    Text(text, modifier, style = MaterialTheme.typography.bodyLarge)
    if (!confirming || geo == null) return
    AlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text("Open in another app?") },
        text = { Text("This location opens in an external maps app, which can see it.") },
        confirmButton = {
            TextButton({
                confirming = false
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, geo.toUri()))
                }
            }) { Text("Open") }
        },
        dismissButton = { TextButton({ confirming = false }) { Text("Cancel") } }
    )
}

@Composable
private fun AttachmentView(attachment: Attachment, from: String) {
    val context = LocalContext.current
    val settings = Store.settings.collectAsState().value
    val file = @Composable { FileRow(attachment) { view(context, attachment) } }
    if (settings.lockdown) return file()
    val trusted = from.isEmpty() || Store.contact(from) != null || settings.strangerMedia
    if (attachment.image && trusted) return ImageBubble(attachment, file)
    if (attachment.voice) return VoiceBubble(attachment, Store.name(from))
    var revealed by remember { mutableStateOf(false) }
    val video = attachment.mime.startsWith("video/")
    if (video && (trusted || revealed)) {
        return VideoBubble(attachment, file)
    }
    FileRow(attachment) { if (video) revealed = true else view(context, attachment) }
}

private class Decoded(val bitmap: ImageBitmap?)

@Composable
private fun ImageBubble(attachment: Attachment, fallback: @Composable () -> Unit) {
    val context = LocalContext.current
    val decoded by produceState<Decoded?>(null, attachment.id) {
        value =
            withContext(Dispatchers.IO) {
                Decoded(
                    Store.attachment(attachment.id)?.let(::decodeImage)?.asImageBitmap()
                )
            }
    }
    val current =
        decoded ?: return Box(
            Modifier
                .size(260.dp, 200.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(LocalContentColor.current.copy(alpha = 0.08f))
        )
    val bitmap = current.bitmap ?: return fallback()
    Image(
        bitmap,
        attachment.name,
        Modifier
            .widthIn(max = 260.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable { view(context, attachment) }
    )
}

@Composable
private fun FileRow(attachment: Attachment, open: () -> Unit) {
    val context = LocalContext.current
    Row(
        Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(LocalContentColor.current.copy(alpha = 0.12f))
            .clickable(onClick = open)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(painterResource(R.drawable.ic_document), null)
        Column(Modifier.padding(start = 8.dp)) {
            Text(attachment.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                Formatter.formatShortFileSize(context, attachment.size.toLong()),
                style = MaterialTheme.typography.labelSmall
            )
        }
    }
}

private fun view(context: Context, attachment: Attachment) {
    val uri = Store.openable(context, attachment) ?: return
    val intent =
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, attachment.mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    runCatching { context.startActivity(Intent.createChooser(intent, attachment.name)) }
}

private fun decodeImage(bytes: ByteArray): android.graphics.Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val pixels = bounds.outWidth.toLong() * bounds.outHeight
    if (bounds.outWidth <= 0 || pixels > 100_000_000) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1080) sample *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}.getOrNull()

@Composable
private fun ownBubble(): Color {
    val dark = MaterialTheme.colorScheme.background == Palette.Ink
    return if (dark) Palette.Slate else Palette.Frost
}

private const val POSTER_SIDE = 480

private class Poster(val uri: Uri, val frame: Bitmap, val duration: Long)

private fun poster(context: Context, attachment: Attachment): Poster? = runCatching {
    val uri = Store.openable(context, attachment) ?: return null
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(context, uri)

        fun number(key: Int) = retriever.extractMetadata(key)?.toLongOrNull() ?: 0
        val width = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
        val height = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
        if (width !in 1..MAX_SOURCE_SIDE || height !in 1..MAX_SOURCE_SIDE) return null
        val scale = minOf(1f, POSTER_SIDE.toFloat() / maxOf(width, height))
        val frame =
            retriever.getScaledFrameAtTime(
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
        Modifier
            .widthIn(max = 260.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable { playing = true },
        contentAlignment = Alignment.Center
    ) {
        Image(current.frame.asImageBitmap(), attachment.name)
        Box(
            Modifier
                .size(52.dp)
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
            Modifier
                .align(Alignment.BottomStart)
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

@Composable
private fun CallEntry(message: Message, select: () -> Unit) {
    val missed = !message.mine && message.text.startsWith("Missed")
    val colors = MaterialTheme.colorScheme
    val color = if (missed) colors.error else colors.onSurface
    Box(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            Modifier.clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .clickable(onClick = select)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(painterResource(R.drawable.ic_call), null, Modifier.size(16.dp), color)
            Text(message.text, style = MaterialTheme.typography.labelLarge, color = color)
            Text(
                DateFormat.format("HH:mm", message.at).toString(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline
            )
        }
    }
}
