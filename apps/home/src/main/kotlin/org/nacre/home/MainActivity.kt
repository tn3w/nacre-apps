package org.nacre.home

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay

private val CHROME_ICONS = mapOf(
    "org.mozilla.fennec_fdroid" to R.drawable.icon_fennec,
    "com.android.documentsui" to R.drawable.icon_files,
    "dev.imranr.obtainium.fdroid" to R.drawable.icon_obtainium,
    "ch.protonmail.android" to R.drawable.icon_protonmail,
    "ch.protonvpn.android.reproducible" to R.drawable.icon_protonvpn,
    "com.android.settings" to R.drawable.icon_settings,
    "com.whatsapp" to R.drawable.icon_whatsapp,
    "de.fiduciagad.banking.vr" to R.drawable.icon_vrbanking,
    "de.fiduciagad.securego.vr" to R.drawable.icon_securego,
)

private val SHORT_LABELS = mapOf(
    "de.fiduciagad.banking.vr" to "VR Banking",
    "de.fiduciagad.securego.vr" to "SecureGo",
)

private val ORDER = listOf(
    "org.nacre.phone",
    "org.nacre.messages",
    "com.whatsapp",
    "ch.protonmail.android",
    "org.mozilla.fennec_fdroid",
    "org.nacre.camera",
    "org.nacre.gallery",
    "org.nacre.clock",
    "com.android.documentsui",
    "dev.imranr.obtainium.fdroid",
    "de.fiduciagad.banking.vr",
    "de.fiduciagad.securego.vr",
    "org.nacre.authenticator",
    "ch.protonvpn.android.reproducible",
    "com.android.settings",
)

private const val WATERLINE = 0.3f

data class App(val label: String, val component: ComponentName, val icon: ImageBitmap)

class MainActivity : ComponentActivity() {
    private var apps by mutableStateOf(emptyList<App>())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        onBackPressedDispatcher.addCallback(this) {}
        setContent { Home(apps, ::open, ::showInfo) }
    }

    override fun onResume() {
        super.onResume()
        apps = loadApps()
    }

    private fun loadApps(): List<App> {
        val launchable = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packageManager.queryIntentActivities(launchable, 0).map { info ->
            val activity = info.activityInfo
            val chrome = CHROME_ICONS[activity.packageName]?.let(::getDrawable)
            val icon = chrome ?: info.loadIcon(packageManager)
            val label = SHORT_LABELS[activity.packageName]
                ?: info.loadLabel(packageManager)
            App(
                label.toString(),
                ComponentName(activity.packageName, activity.name),
                icon.toBitmap(144, 144).asImageBitmap(),
            )
        }.sortedWith(compareBy({ rank(it) }, { it.label.lowercase() }))
    }

    private fun rank(app: App): Int {
        val index = ORDER.indexOf(app.component.packageName)
        return if (index == -1) ORDER.size else index
    }

    private fun open(app: App) {
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(app.component)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        startActivity(intent)
    }

    private fun showInfo(app: App) {
        val uri = Uri.fromParts("package", app.component.packageName, null)
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
    }
}

@Composable
fun Home(apps: List<App>, onOpen: (App) -> Unit, onInfo: (App) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        Clock(Modifier.align(Alignment.TopCenter).padding(top = maxHeight * 0.26f))
        AppGrid(
            apps,
            onOpen,
            onInfo,
            Modifier
                .align(Alignment.BottomCenter)
                .heightIn(max = maxHeight * WATERLINE)
                .navigationBarsPadding(),
        )
    }
}

@Composable
fun Clock(modifier: Modifier) {
    var now by remember { mutableStateOf(LocalDateTime.now()) }

    LaunchedEffect(Unit) {
        while (true) {
            delay(1000 - System.currentTimeMillis() % 1000)
            now = LocalDateTime.now()
        }
    }

    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(now.format(pattern("HH:mm")), color = Color.White, fontSize = 92.sp,
            fontWeight = FontWeight.Light)
        Text(now.format(pattern("EEEE · MMMM")), color = Color.White, fontSize = 20.sp)
        Text(now.format(pattern("dd.MM.yyyy")), color = Color.White.copy(alpha = 0.7f),
            fontSize = 16.sp, modifier = Modifier.padding(top = 4.dp))
    }
}

private fun pattern(text: String) = DateTimeFormatter.ofPattern(text)

@Composable
fun AppGrid(
    apps: List<App>,
    onOpen: (App) -> Unit,
    onInfo: (App) -> Unit,
    modifier: Modifier,
) {
    LazyVerticalGrid(
        GridCells.Fixed(5),
        modifier.fillMaxWidth().padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.Bottom),
    ) {
        items(apps, key = { it.component.flattenToString() }) { app ->
            AppIcon(app, { onOpen(app) }, { onInfo(app) })
        }
    }
}

@Composable
fun AppIcon(app: App, onClick: () -> Unit, onLongClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .combinedClickable(onLongClick = onLongClick, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(app.icon, app.label, Modifier.size(52.dp).clip(CircleShape))
        Text(
            app.label,
            color = Color.White.copy(alpha = 0.8f),
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp, start = 2.dp, end = 2.dp),
        )
    }
}
