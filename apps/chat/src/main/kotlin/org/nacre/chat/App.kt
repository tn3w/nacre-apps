package org.nacre.chat

import androidx.core.net.toUri
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.PowerManager
import android.provider.Settings
import java.io.File

const val MESSAGES_CHANNEL = "messages"
private const val CONNECTION_CHANNEL = "connection"

class ChatApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        Sync.context = this
        Tor.start(this)
        Sync.housekeeping()
        val importance = NotificationManager.IMPORTANCE_HIGH
        val quiet = NotificationManager.IMPORTANCE_MIN
        val ringtone = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .build()
        val calls = NotificationChannel(
            CALLS_CHANNEL,
            "Incoming calls",
            importance
        ).apply {
            setSound(
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                ringtone
            )
            enableVibration(true)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannels(
            listOf(
                NotificationChannel(MESSAGES_CHANNEL, "Messages", importance),
                NotificationChannel(CONNECTION_CHANNEL, "Background connection", quiet),
                calls,
                NotificationChannel(ONGOING_CHANNEL, "Ongoing calls", quiet)
            )
        )
    }
}

class SyncService : Service() {
    override fun onCreate() {
        super.onCreate()
        val notification = Notification.Builder(this, CONNECTION_CHANNEL)
            .setSmallIcon(R.drawable.ic_chat)
            .setContentTitle("Connected over Tor")
            .setContentIntent(openApp(this, null))
            .build()
        startForeground(2, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        Sync.start(this)
    }

    override fun onDestroy() {
        Sync.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!Store.settings.value.background) return
        context.startForegroundService(Intent(context, SyncService::class.java))
    }
}

fun openApp(context: Context, chat: String?): PendingIntent = PendingIntent.getActivity(
    context,
    chat.hashCode(),
    ownIntent(context).putExtra("chat", chat),
    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
)

fun notifyMessage(context: Context, chat: String) {
    val settings = Store.settings.value.effective
    if (chat in settings.muted) return
    val last = Store.messages.value.lastOrNull { it.chat == chat }
    val title = if (settings.reveal == Reveal.Nothing) "Chat" else Store.title(chat)
    val text = when (settings.reveal) {
        Reveal.Everything -> preview(last, Store.group(chat) != null)
        else -> ""
    }.ifEmpty { "New message" }
    val hidden = Notification.Builder(context, MESSAGES_CHANNEL)
        .setSmallIcon(R.drawable.ic_chat)
        .setContentTitle("Chat")
        .setContentText("New message")
        .build()
    val notification = Notification.Builder(context, MESSAGES_CHANNEL)
        .setSmallIcon(R.drawable.ic_chat)
        .setContentTitle(title)
        .setContentText(text)
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .setPublicVersion(hidden)
        .setContentIntent(openApp(context, chat))
        .setAutoCancel(true)
        .build()
    context.getSystemService(
        NotificationManager::class.java
    ).notify(chat, 1, notification)
}

@SuppressLint("BatteryLife")
fun exemptFromDoze(activity: Activity, force: Boolean = false) {
    val power = activity.getSystemService(PowerManager::class.java)
    if (power.isIgnoringBatteryOptimizations(activity.packageName)) return
    val asked = File(activity.filesDir, "doze-asked")
    if (asked.exists() && !force) return
    asked.writeText("")
    val uri = "package:${activity.packageName}".toUri()
    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, uri)
    runCatching { activity.startActivity(intent) }
}
