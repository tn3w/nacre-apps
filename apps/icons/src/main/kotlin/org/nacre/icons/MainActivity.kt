package org.nacre.icons

import android.app.Activity
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.os.Bundle

private data class Target(val packageName: String, val label: String, val icon: Int)

private val TARGETS = mapOf(
    "fennec" to Target("org.mozilla.fennec_fdroid", "Fennec", R.drawable.icon_fennec),
    "files" to Target("com.android.documentsui", "Files", R.drawable.icon_files),
    "obtainium" to Target("dev.imranr.obtainium.fdroid", "Obtainium", R.drawable.icon_obtainium),
    "protonmail" to Target("ch.protonmail.android", "Proton Mail", R.drawable.icon_protonmail),
    "protonvpn" to Target(
        "ch.protonvpn.android.reproducible",
        "Proton VPN",
        R.drawable.icon_protonvpn,
    ),
)

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TARGETS[intent.getStringExtra("app")]?.let(::pin)
        finish()
    }

    private fun pin(target: Target) {
        val launch = packageManager.getLaunchIntentForPackage(target.packageName) ?: return
        val bitmap = BitmapFactory.decodeResource(resources, target.icon)
        val shortcut = ShortcutInfo.Builder(this, target.packageName)
            .setShortLabel(target.label)
            .setIcon(Icon.createWithAdaptiveBitmap(bitmap))
            .setIntent(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            .build()
        getSystemService(ShortcutManager::class.java).requestPinShortcut(shortcut, null)
    }
}
