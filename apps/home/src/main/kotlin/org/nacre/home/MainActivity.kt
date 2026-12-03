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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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

private const val SHORT_LABEL = 12
private val FILLER_WORDS = setOf("app", "plus", "mobile", "for", "android", "the")
private val SEPARATORS = Regex("\\s+[-:|&(].*$")
private val NON_ALPHANUMERIC = Regex("[^a-z0-9]")

private const val WATERLINE = 0.3f

data class App(
    val label: String,
    val component: ComponentName,
    val icon: ImageBitmap,
    val category: Int,
) {
    val key: String get() = component.flattenToString()
}

fun shortLabel(label: String): String {
    var words = label.replace(SEPARATORS, "").split(" ").filter(String::isNotBlank)
    while (words.joinToString(" ").length > SHORT_LABEL && words.size > 1) {
        val filler = words.lastOrNull { it.lowercase() in FILLER_WORDS }
        val acronym = words.first().takeIf { it.length <= 3 && it == it.uppercase() }
        words = words - (filler ?: acronym ?: words.last())
    }
    return words.joinToString(" ").ifEmpty { label }
}

class MainActivity : ComponentActivity() {
    private var apps by mutableStateOf(emptyList<App>())
    private val preferences by lazy { getSharedPreferences("home", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        onBackPressedDispatcher.addCallback(this) {}
        setContent { Home(apps, ::open, ::showInfo, ::move) }
    }

    override fun onResume() {
        super.onResume()
        apps = loadApps()
    }

    private fun loadApps(): List<App> {
        val launchable = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val found = packageManager.queryIntentActivities(launchable, 0).map { info ->
            val activity = info.activityInfo
            val label = shortLabel(info.loadLabel(packageManager).toString())
            val icon = chromeIcon(label, activity.packageName)?.let(::getDrawable)
                ?: info.loadIcon(packageManager)
            App(
                label,
                ComponentName(activity.packageName, activity.name),
                icon.toBitmap(144, 144).asImageBitmap(),
                activity.applicationInfo.category,
            )
        }
        val saved = savedOrder()
        val byPurpose = compareBy<App>({ purpose(it) }, { it.label.lowercase() })
        val unsorted = found.sortedWith(byPurpose)
        return unsorted.sortedBy { app ->
            saved.indexOf(app.key).takeIf { it >= 0 } ?: Int.MAX_VALUE
        }
    }

    private fun chromeIcon(label: String, packageName: String): Int? {
        val candidates = listOf(label.lowercase().replace(NON_ALPHANUMERIC, "")) +
            packageName.split('.', '_').reversed()
        return candidates.firstNotNullOfOrNull { name ->
            resources.getIdentifier("icon_$name", "drawable", this.packageName)
                .takeIf { it != 0 }
        }
    }

    private fun purpose(app: App) =
        if (app.category < 0) Int.MAX_VALUE else app.category

    private fun savedOrder() =
        preferences.getString("order", "").orEmpty().split(",").filter(String::isNotBlank)

    private fun move(app: App, offset: Int) {
        val keys = apps.map(App::key).toMutableList()
        val from = keys.indexOf(app.key)
        val to = (from + offset).coerceIn(0, keys.lastIndex)
        keys.add(to, keys.removeAt(from))
        preferences.edit().putString("order", keys.joinToString(",")).apply()
        apps = loadApps()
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
fun Home(
    apps: List<App>,
    onOpen: (App) -> Unit,
    onInfo: (App) -> Unit,
    onMove: (App, Int) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        Clock(Modifier.align(Alignment.TopCenter).padding(top = maxHeight * 0.26f))
        AppGrid(
            apps,
            onOpen,
            onInfo,
            onMove,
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
    onMove: (App, Int) -> Unit,
    modifier: Modifier,
) {
    LazyVerticalGrid(
        GridCells.Fixed(5),
        modifier.fillMaxWidth().padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.Bottom),
    ) {
        items(apps, key = App::key) { app ->
            AppIcon(app, { onOpen(app) }) { AppMenu(app, it, onInfo, onMove) }
        }
    }
}

@Composable
fun AppIcon(
    app: App,
    onClick: () -> Unit,
    menu: @Composable (onDismiss: () -> Unit) -> Unit,
) {
    var showMenu by remember { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxWidth()
            .combinedClickable(onLongClick = { showMenu = true }, onClick = onClick),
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
        if (showMenu) menu { showMenu = false }
    }
}

@Composable
fun AppMenu(
    app: App,
    onDismiss: () -> Unit,
    onInfo: (App) -> Unit,
    onMove: (App, Int) -> Unit,
) {
    val actions = listOf(
        "Move earlier" to { onMove(app, -1) },
        "Move later" to { onMove(app, 1) },
        "App info" to { onInfo(app) },
    )
    DropdownMenu(expanded = true, onDismissRequest = onDismiss) {
        actions.forEach { (title, action) ->
            DropdownMenuItem(
                text = { Text(title) },
                onClick = {
                    onDismiss()
                    action()
                },
            )
        }
    }
}
