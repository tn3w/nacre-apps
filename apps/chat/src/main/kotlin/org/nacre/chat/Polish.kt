package org.nacre.chat

import android.text.format.DateFormat
import android.text.format.DateUtils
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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.nacre.core.Palette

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
    val label = when {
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
