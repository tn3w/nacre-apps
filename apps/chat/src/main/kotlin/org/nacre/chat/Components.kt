package org.nacre.chat

import androidx.core.graphics.set
import androidx.core.graphics.createBitmap
import android.app.Activity
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.CancellationSignal
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.nacre.core.Palette

fun copy(context: Context, text: String) {
    context.getSystemService(ClipboardManager::class.java)
        .setPrimaryClip(
            ClipData.newPlainText("Chat", text).apply {
                description.extras = android.os.PersistableBundle().apply {
                    putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
        )
}

fun ago(time: Long): String {
    val now = System.currentTimeMillis()
    return when {
        now - time < DateUtils.MINUTE_IN_MILLIS -> "now"
        now - time < DateUtils.HOUR_IN_MILLIS -> "${(now - time) / 60_000}m"
        DateUtils.isToday(time) -> DateFormat.format("HH:mm", time).toString()
        now - time < DateUtils.WEEK_IN_MILLIS -> DateFormat.format("EEE", time).toString()
        else -> DateFormat.format("d MMM", time).toString()
    }
}

@Composable
fun QrCode(text: String, description: String, modifier: Modifier = Modifier) {
    Image(
        remember(text) { qr(text).asImageBitmap() },
        description,
        modifier.size(240.dp)
            .background(Color.White, RoundedCornerShape(16.dp))
            .padding(12.dp)
    )
}

@Composable
fun ScanDialog(dismiss: () -> Unit, found: (String) -> Unit) {
    Dialog(dismiss) {
        Box(Modifier.fillMaxWidth().height(360.dp)) {
            QrScanner { text ->
                dismiss()
                found(text)
            }
        }
    }
}

private fun qr(text: String): Bitmap {
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0)
    val scale = 8
    val size = matrix.width * scale
    val bitmap = createBitmap(size, size, Bitmap.Config.RGB_565)
    for (x in 0 until size) {
        for (y in 0 until size) {
            val dark = matrix[x / scale, y / scale]
            bitmap[x, y] = if (dark) android.graphics.Color.BLACK else -1
        }
    }
    return bitmap
}

@Composable
fun Avatar(title: String, size: Dp = 48.dp) {
    Box(
        Modifier.size(size)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center
    ) {
        val style = if (size > 60.dp) {
            MaterialTheme.typography.headlineMedium
        } else {
            MaterialTheme.typography.titleMedium
        }
        Text(
            initials(title),
            style = style,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

fun initials(title: String) = title.split(" ")
    .filter { it.firstOrNull()?.isLetterOrDigit() == true }
    .take(2)
    .joinToString("") { it.take(1).uppercase() }
    .ifEmpty { "?" }

@Composable
fun TopBar(
    title: String,
    back: (() -> Unit)? = null,
    actions: @Composable () -> Unit = {}
) {
    Row(
        Modifier.fillMaxWidth()
            .statusBarsPadding()
            .height(64.dp)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (back != null) {
            IconButton(back) { Icon(painterResource(R.drawable.ic_back), "Back") }
        } else {
            Spacer(Modifier.size(12.dp))
        }
        Text(
            title,
            Modifier.weight(1f).padding(start = 8.dp),
            style = MaterialTheme.typography.titleLarge,
            maxLines = 1
        )
        actions()
    }
}

@Composable
fun Toggle(
    title: String,
    summary: String?,
    checked: Boolean,
    locked: Boolean = false,
    change: (Boolean) -> Unit
) {
    val shown = if (locked) LOCKED else summary
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = shown?.let { { Text(it) } },
        trailingContent = { Switch(checked, change, enabled = !locked) },
        modifier = Modifier.clickable(enabled = !locked) { change(!checked) }
            .alpha(if (locked) 0.5f else 1f)
    )
}

const val LOCKED = "Turned on by Lockdown Mode"

@Composable
fun Section(title: String) {
    Text(
        title,
        Modifier.padding(start = 16.dp, top = 20.dp, bottom = 4.dp),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold
    )
}

fun connection(online: Boolean) = if (online) "Connected over Tor" else "Connecting…"

fun security(contact: Contact) = when {
    contact.changedIdentity != null -> "Safety number changed"
    contact.verified -> "Verified"
    else -> "Not verified"
}

fun preview(message: Message?, group: Boolean): String {
    message ?: return ""
    if (message.call) return message.text
    val body = when {
        message.deleted -> "This message was deleted"
        message.attachment?.voice == true -> "Voice message"
        message.attachment?.image == true && message.text.isEmpty() -> "Photo"
        message.text.isEmpty() -> message.attachment?.name.orEmpty()
        else -> message.text
    }
    val author = Store.name(message.from).substringBefore(" ")
    return if (group || message.mine) "$author: $body" else body
}

fun previewIcon(message: Message?): Int? {
    if (message?.call == true) return R.drawable.ic_call
    val attachment = message?.attachment?.takeUnless { message.deleted } ?: return null
    return when {
        attachment.voice -> R.drawable.ic_mic
        attachment.image -> R.drawable.ic_photo
        else -> R.drawable.ic_document
    }
}

fun secure(context: Context) =
    context.getSystemService(KeyguardManager::class.java).isDeviceSecure

fun authenticate(activity: Activity, title: String, success: () -> Unit) {
    if (secure(activity)) prompt(activity, title, success) else success()
}

fun prompt(activity: Activity, title: String, success: () -> Unit) {
    val callback = object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(
            result: BiometricPrompt.AuthenticationResult
        ) = success()
    }
    BiometricPrompt.Builder(activity)
        .setTitle(title)
        .setAllowedAuthenticators(
            Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL
        )
        .build()
        .authenticate(CancellationSignal(), activity.mainExecutor, callback)
}

fun chime() = runCatching {
    ToneGenerator(AudioManager.STREAM_NOTIFICATION, 40)
        .startTone(ToneGenerator.TONE_PROP_ACK, 120)
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun Preferences(content: @Composable () -> Unit) {
    val settings by Store.settings.collectAsState()
    val density = LocalDensity.current
    val scaled = Density(density.density, density.fontScale * settings.fontScale)
    CompositionLocalProvider(LocalDensity provides scaled) {
        InterceptPlatformTextInput(
            { request, next -> next.startInputMethod(Incognito(request)) },
            content = content
        )
    }
}

private class Incognito(val request: PlatformTextInputMethodRequest) :
    PlatformTextInputMethodRequest {
    override fun createInputConnection(outAttributes: EditorInfo): InputConnection {
        val connection = request.createInputConnection(outAttributes)
        if (Store.settings.value.effective.incognitoKeyboard) {
            outAttributes.imeOptions =
                outAttributes.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        return connection
    }
}

@Composable
fun <T> Choice(
    title: String,
    options: List<Pair<T, String>>,
    selected: T,
    locked: Boolean = false,
    choose: (T) -> Unit
) {
    val label = options.find { it.first == selected }?.second ?: "Custom"
    var open by remember { mutableStateOf(false) }
    Box {
        ListItem(
            headlineContent = { Text(title) },
            supportingContent = { Text(if (locked) "$label · $LOCKED" else label) },
            modifier = Modifier.clickable(enabled = !locked) { open = true }
                .alpha(if (locked) 0.5f else 1f)
        )
        DropdownMenu(open, { open = false }) {
            options.forEach { (value, label) ->
                DropdownMenuItem({ Text(label) }, {
                    open = false
                    choose(value)
                })
            }
        }
    }
}

@Composable
fun Note(text: String) {
    Text(
        text,
        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.outline
    )
}

@Composable
fun Confirm(
    title: String,
    text: String,
    action: String,
    dismiss: () -> Unit,
    confirm: () -> Unit
) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            TextButton({
                dismiss()
                confirm()
            }) { Text(action, color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } }
    )
}

fun restart(activity: Activity) {
    activity.stopService(Intent(activity, SyncService::class.java))
    val launch = activity.packageManager.getLaunchIntentForPackage(activity.packageName)
    activity.startActivity(Intent.makeRestartActivityTask(launch?.component))
    Runtime.getRuntime().exit(0)
}

private const val BOOTSTRAP_TIMEOUT = 90_000L

@Composable
fun TorBanner() {
    var progress by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(Unit) {
        while (true) {
            progress = withContext(Dispatchers.IO) { Tor.progress }
            delay(500)
        }
    }
    val percent = progress
    var stuck by remember { mutableStateOf(false) }
    var renewing by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        var since = System.currentTimeMillis()
        while (true) {
            if (!Tor.bootstrapping) since = System.currentTimeMillis()
            val waited = System.currentTimeMillis() - since > BOOTSTRAP_TIMEOUT
            stuck = waited && Store.settings.value.bridgeLine.isBlank()
            delay(5_000)
        }
    }
    if (renewing) BridgeDialog { renewing = false }
    val label = when {
        stuck -> "Your bridges aren't responding"
        percent == null -> "Starting Tor…"
        percent < 100 -> "Connecting through Tor · $percent%"
        else -> "Reaching the server…"
    }
    Column(
        Modifier.fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge)
        if (stuck) TextButton({ renewing = true }) { Text("Get new bridges") }
        TorProgress(percent?.takeIf { it < 100 }?.div(100f))
    }
}

@Composable
private fun TorProgress(fraction: Float?) {
    val shimmer = rememberInfiniteTransition()
    val shift by shimmer.animateFloat(
        0f,
        1f,
        infiniteRepeatable(tween(1400, easing = LinearEasing))
    )
    val shown by animateFloatAsState(
        fraction ?: 1f,
        tween(600, easing = FastOutSlowInEasing)
    )
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
    val colors = listOf(Palette.Ash, Palette.Silver, MaterialTheme.colorScheme.primary)
    Canvas(Modifier.fillMaxWidth().height(6.dp)) {
        val radius = CornerRadius(size.height / 2)
        drawRoundRect(track, cornerRadius = radius)
        val width = size.width * shown
        val start = size.width * (shift * 2 - 1)
        val brush = Brush.linearGradient(
            colors + colors.reversed(),
            Offset(start, 0f),
            Offset(start + size.width, 0f),
            TileMode.Repeated
        )
        drawRoundRect(brush, size = Size(width, size.height), cornerRadius = radius)
    }
}

@Composable
fun StatusIcon(status: Status, modifier: Modifier = Modifier) {
    AnimatedContent(
        status,
        modifier,
        transitionSpec = {
            scaleIn(initialScale = 0.6f) + fadeIn() togetherWith fadeOut()
        }
    ) { current ->
        val color = LocalContentColor.current
        val faded = color.copy(alpha = 0.6f)
        val error = MaterialTheme.colorScheme.error
        val (icon, label, tint) = when (current) {
            Status.Queued -> Triple(R.drawable.ic_clock, "Sending", faded)
            Status.Sent -> Triple(R.drawable.ic_sent, "Sent", faded)
            Status.Delivered -> Triple(R.drawable.ic_delivered, "Delivered", faded)
            Status.Read -> Triple(R.drawable.ic_delivered, "Read", color)
            Status.Failed -> Triple(R.drawable.ic_failed, "Not sent", error)
            Status.Received -> return@AnimatedContent
        }
        Icon(painterResource(icon), label, Modifier.size(16.dp), tint = tint)
    }
}

@Composable
fun TypingDots(color: Color = LocalContentColor.current) {
    val transition = rememberInfiniteTransition()
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        repeat(3) { index ->
            val lift by transition.animateFloat(
                0f,
                1f,
                infiniteRepeatable(
                    tween(450, delayMillis = index * 150, easing = FastOutSlowInEasing),
                    RepeatMode.Reverse
                )
            )
            Box(
                Modifier.size(6.dp)
                    .graphicsLayer { translationY = -lift * 4.dp.toPx() }
                    .alpha(0.4f + lift * 0.6f)
                    .background(color, CircleShape)
            )
        }
    }
}

@Composable
fun Illustration(image: Int, title: String, body: String, size: Dp = 160.dp) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            painterResource(image),
            null,
            Modifier.size(size),
            tint = MaterialTheme.colorScheme.onSurface
        )
        Text(
            title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center
        )
        Text(
            body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.outline,
            textAlign = TextAlign.Center
        )
    }
}

fun day(time: Long): String = when {
    DateUtils.isToday(time) -> "Today"

    DateUtils.isToday(time + DateUtils.DAY_IN_MILLIS) -> "Yesterday"

    System.currentTimeMillis() - time < DateUtils.WEEK_IN_MILLIS ->
        DateFormat.format("EEEE", time).toString()

    else -> DateFormat.format("d MMMM yyyy", time).toString()
}

@Composable
fun DayChip(time: Long) {
    Box(
        Modifier.fillMaxWidth().padding(vertical = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            day(time),
            Modifier.clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(horizontal = 12.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
fun Pop(visible: Boolean, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visible,
        enter = scaleIn(tween(220)) + fadeIn(),
        exit = scaleOut(tween(160)) + fadeOut()
    ) { content() }
}

private class QrAnalyzer(private val found: (String) -> Unit) : ImageAnalysis.Analyzer {
    private val reader = MultiFormatReader().apply {
        setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
    }

    override fun analyze(image: ImageProxy): Unit = image.use {
        val plane = it.planes[0]
        val bytes = ByteArray(plane.buffer.remaining()).also(plane.buffer::get)
        val source = PlanarYUVLuminanceSource(
            bytes,
            plane.rowStride,
            it.height,
            0,
            0,
            it.width,
            it.height,
            false
        )
        runCatching { reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text }
            .also { reader.reset() }
            .getOrNull()
            ?.takeIf { text -> text.startsWith("nacre-") }
            ?.let(found)
        Unit
    }
}

@Composable
fun QrScanner(found: (String) -> Unit) {
    val owner = LocalLifecycleOwner.current
    var done by remember { mutableStateOf(false) }
    AndroidView(
        factory = { context ->
            PreviewView(context).also { view ->
                val future = ProcessCameraProvider.getInstance(context)
                future.addListener({
                    val provider = future.get()
                    val preview = Preview.Builder().build()
                    preview.surfaceProvider = view.surfaceProvider
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    analysis.setAnalyzer(
                        Executors.newSingleThreadExecutor(),
                        QrAnalyzer { text ->
                            view.post {
                                if (done) return@post
                                done = true
                                provider.unbindAll()
                                found(text)
                            }
                        }
                    )
                    provider.unbindAll()
                    provider.bindToLifecycle(
                        owner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        analysis
                    )
                }, context.mainExecutor)
            }
        },
        modifier = Modifier.fillMaxSize()
    )
}

val timers = listOf(
    0 to "Off",
    300 to "5 minutes",
    3600 to "1 hour",
    86_400 to "1 day",
    604_800 to "1 week"
)

fun duration(seconds: Long) = when {
    seconds >= 86_400 -> "${seconds / 86_400}d"
    seconds >= 3600 -> "${seconds / 3600}h"
    seconds >= 60 -> "${seconds / 60}m"
    else -> "${seconds}s"
}
