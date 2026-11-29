package org.nacre.chat

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlin.concurrent.thread

private const val MAX_SIDE = 1600
private const val QUALITY = 80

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
