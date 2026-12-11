package org.nacre.chat

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import org.nacre.core.NacreTheme
import java.util.concurrent.Executors

const val HANGUP = "org.nacre.chat.HANGUP"
const val ONGOING_CHANNEL = "ongoing"

fun openCall(context: Context) =
    context.startActivity(
        Intent(context, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )

class CallActivity : ComponentActivity() {
    private var answering = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val debuggable = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (Store.settings.value.effective.secureScreen && !debuggable) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        val missing =
            permissions().filter {
                checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
            }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
        handle(intent)
        setContent { NacreTheme { Surface { CallScreen(this, ::finish) } } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun permissions() =
        listOfNotNull(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA.takeIf { Calls.state.value?.video == true },
        )

    private val microphone
        get() =
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

    private fun handle(intent: Intent) {
        if (intent.action != ANSWER) return
        intent.action = null
        answer()
    }

    fun answer() {
        if (microphone) return Calls.accept(this)
        answering = true
        requestPermissions(permissions().toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (!microphone) return Calls.state.value?.let { Calls.hangup(this) } ?: Unit
        if (answering) Calls.accept(this)
        answering = false
    }
}

class CallService : Service() {
    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val current = Calls.state.value ?: return START_NOT_STICKY.also { stopSelf() }
        val hangup =
            PendingIntent.getBroadcast(
                this,
                4,
                Intent(this, CallReceiver::class.java).setAction(HANGUP),
                PendingIntent.FLAG_IMMUTABLE,
            )
        val screen =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, CallActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            )
        val reveal = Store.settings.value.effective.reveal != Reveal.Nothing
        val person =
            Person
                .Builder()
                .setName(
                    if (reveal) current.name else "Chat",
                ).build()
        val notification =
            Notification
                .Builder(this, ONGOING_CHANNEL)
                .setSmallIcon(R.drawable.ic_call)
                .setStyle(Notification.CallStyle.forOngoingCall(person, hangup))
                .setContentIntent(screen)
                .setOngoing(true)
                .build()
        val camera =
            checkSelfPermission(Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        val types =
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                if (current.video &&
                    camera
                ) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                } else {
                    0
                }
        runCatching { startForeground(CALL_NOTIFICATION, notification, types) }
            .onFailure { stopSelf() }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?) = null
}

class CallReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val current = Calls.state.value ?: return
        if (current.phase ==
            Phase.Incoming
        ) {
            Calls.decline(context)
        } else {
            Calls.hangup(context)
        }
    }
}

@Composable
private fun CallScreen(
    activity: ComponentActivity,
    done: () -> Unit,
) {
    val state by Calls.state.collectAsState()
    val settings by Store.settings.collectAsState()
    val call = state
    LaunchedEffect(call == null) { if (call == null) done() }
    call ?: return
    val keyguard = activity.getSystemService(KeyguardManager::class.java)
    val hidden = settings.effective.reveal == Reveal.Nothing
    val name = if (hidden && keyguard.isKeyguardLocked) "Chat" else call.name
    val live = call.phase != Phase.Ended
    val remote = call.remoteCamera && call.phase == Phase.Active
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        if (remote) RemoteVideo()
        if (call.video && call.camera && live) {
            LocalVideo(
                call.front,
                Modifier
                    .align(Alignment.TopEnd)
                    .safeDrawingPadding()
                    .padding(16.dp)
                    .size(108.dp, 144.dp)
                    .clip(RoundedCornerShape(16.dp)),
            )
        }
        Column(
            Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (!remote) {
                Spacer(Modifier.height(48.dp))
                Avatar(name, 112.dp)
                Spacer(Modifier.height(16.dp))
            }
            Text(name, style = MaterialTheme.typography.headlineMedium, maxLines = 1)
            CallStatus(call)
            Text(
                "End-to-end encrypted over Tor",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline,
            )
            Spacer(Modifier.weight(1f))
            when {
                !live -> Unit
                call.phase == Phase.Incoming -> Incoming(activity)
                else -> Controls(activity, call)
            }
        }
    }
}

@Composable
private fun CallStatus(call: CallState) {
    val now by produceState(SystemClock.elapsedRealtime(), call.phase) {
        while (true) {
            value = SystemClock.elapsedRealtime()
            delay(1_000)
        }
    }
    val text =
        when (call.phase) {
            Phase.Calling -> "Calling…"
            Phase.Ringing -> "Ringing…"
            Phase.Incoming -> if (call.video) "Incoming video call" else "Incoming call"
            Phase.Connecting -> "Connecting…"
            Phase.Active -> clock((now - call.connected) / 1000)
            Phase.Ended -> call.reason
        }
    Text(text, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun Incoming(context: Context) {
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly) {
        RoundButton(R.drawable.ic_call_end, "Decline", MaterialTheme.colorScheme.error) {
            Calls.decline(context)
        }
        RoundButton(R.drawable.ic_call, "Accept", MaterialTheme.colorScheme.primary) {
            (context as CallActivity).answer()
        }
    }
}

@Composable
private fun Controls(
    context: Context,
    call: CallState,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Toggle(R.drawable.ic_mic_off, "Mute", call.muted, Calls::mute)
            Toggle(R.drawable.ic_speaker, "Speaker", call.speaker, Calls::speaker)
            if (call.video) {
                Toggle(R.drawable.ic_video, "Camera", call.camera, Calls::camera)
                Toggle(R.drawable.ic_flip, "Switch camera", false, Calls::flip)
            }
        }
        Spacer(Modifier.height(24.dp))
        RoundButton(R.drawable.ic_call_end, "End call", MaterialTheme.colorScheme.error) {
            Calls.hangup(context)
        }
    }
}

@Composable
private fun Toggle(
    icon: Int,
    label: String,
    checked: Boolean,
    onClick: () -> Unit,
) {
    FilledIconToggleButton(
        checked,
        { onClick() },
        Modifier.size(56.dp),
        colors =
            IconButtonDefaults.filledIconToggleButtonColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ),
    ) { Icon(painterResource(icon), label) }
}

@Composable
private fun RoundButton(
    icon: Int,
    label: String,
    color: Color,
    onClick: () -> Unit,
) {
    FilledIconButton(
        onClick,
        Modifier.size(72.dp),
        colors =
            IconButtonDefaults.filledIconButtonColors(
                containerColor = color,
                contentColor = MaterialTheme.colorScheme.surface,
            ),
    ) { Icon(painterResource(icon), label, Modifier.size(32.dp)) }
}

@Composable
private fun RemoteVideo() {
    val rotation by Calls.video.rotation.collectAsState()
    val size by Calls.video.size.collectAsState()
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val (width, height) = size
        val aspect = if (width > 0 && height > 0) width.toFloat() / height else 4f / 3
        val turned = rotation % 180 != 0
        val shown = if (turned) 1 / aspect else aspect
        val fitWidth = min(maxWidth, maxHeight * shown)
        val fitHeight = fitWidth / shown
        AndroidView(
            factory = { context ->
                TextureView(context).apply { surfaceTextureListener = Sink }
            },
            modifier =
                Modifier
                    .requiredSize(
                        if (turned) fitHeight else fitWidth,
                        if (turned) fitWidth else fitHeight,
                    ).graphicsLayer { rotationZ = rotation.toFloat() },
        )
    }
}

private object Sink : TextureView.SurfaceTextureListener {
    override fun onSurfaceTextureAvailable(
        texture: SurfaceTexture,
        width: Int,
        height: Int,
    ) = Calls.video.show(Surface(texture))

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        Calls.video.show(null)
        return true
    }

    override fun onSurfaceTextureSizeChanged(
        texture: SurfaceTexture,
        width: Int,
        height: Int,
    ) = Unit

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
}

@Composable
private fun LocalVideo(
    front: Boolean,
    modifier: Modifier,
) {
    val owner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val view = remember { PreviewView(context) }
    DisposableEffect(front) {
        val future = ProcessCameraProvider.getInstance(context)
        val executor = Executors.newSingleThreadExecutor()
        future.addListener({
            val provider = future.get()
            val preview = Preview.Builder().build()
            preview.surfaceProvider = view.surfaceProvider
            val strategy =
                ResolutionStrategy(
                    Size(480, 360),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
                )
            val analysis =
                ImageAnalysis
                    .Builder()
                    .setResolutionSelector(
                        ResolutionSelector
                            .Builder()
                            .setResolutionStrategy(
                                strategy,
                            ).build(),
                    ).setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
            analysis.setAnalyzer(executor, Calls.video)
            val selector =
                if (front) {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                } else {
                    CameraSelector.DEFAULT_BACK_CAMERA
                }
            provider.unbindAll()
            runCatching { provider.bindToLifecycle(owner, selector, preview, analysis) }
        }, context.mainExecutor)
        onDispose {
            runCatching { future.get().unbindAll() }
            executor.shutdown()
        }
    }
    AndroidView({ view }, modifier)
}
