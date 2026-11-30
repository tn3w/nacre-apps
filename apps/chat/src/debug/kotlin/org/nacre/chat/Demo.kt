package org.nacre.chat

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.UUID
import org.signal.libsignal.protocol.IdentityKeyPair

private const val MINUTE = 60_000L
private const val DEMO_BRIDGE =
    "webtunnel [2001:db8::1]:443 0123456789ABCDEF0123456789ABCDEF01234567 " +
        "url=https://example.com/demo"

class Demo : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Store.init(context)
        val maya = contact("Maya", verified = true)
        val jonas = contact("Jonas")
        val lea = contact("Lea")
        val crew = Group(
            randomBytes(16).hex(),
            "Climbing crew",
            listOf(Store.account.mailbox),
            listOf(Sync.self(), maya, jonas, lea)
        )
        val now = System.currentTimeMillis()
        fun message(chat: String, from: String, text: String, minutes: Long) = Message(
            UUID.randomUUID().toString(),
            chat,
            from,
            text,
            now - minutes * MINUTE,
            if (from.isEmpty()) Status.Read else Status.Received
        )
        val question =
            message(maya.mailbox, maya.mailbox, "Are we still on for Saturday?", 42)
        Store.contacts.value = listOf(maya, jonas, lea)
        Store.groups.value = listOf(crew)
        Store.messages.value = listOf(
            question,
            message(maya.mailbox, "", "Yes! Meet at the station at 9?", 40)
                .copy(reply = question.id),
            message(maya.mailbox, maya.mailbox, "Perfect, I'll bring the rope", 38)
                .reacted(Store.account.mailbox, "👍"),
            message(maya.mailbox, "", "Great, see you then", 3),
            message(crew.key, jonas.mailbox, "Weather looks good for the weekend", 90),
            message(crew.key, lea.mailbox, "I'm in, who's driving?", 75),
            message(jonas.mailbox, jonas.mailbox, "Thanks for the photos!", 300)
                .copy(status = Status.Read),
            message(
                lea.mailbox,
                "",
                "Call you tonight",
                1500
            ).copy(status = Status.Delivered)
        )
        Store.settings { it.copy(name = "Alex", bridgeLine = DEMO_BRIDGE) }
        Store.save()
        Store.online.value = true
        java.io.File(context.filesDir, "doze-asked").writeText("")
        java.io.File(context.filesDir, "demo").writeText("")
        Sync.stop()
        Store.online.value = true
    }

    private fun contact(name: String, verified: Boolean = false) = Contact(
        randomBytes(16).hex(),
        IdentityKeyPair.generate().publicKey.serialize().base64(),
        name,
        verified = verified
    )
}
