package com.ultron.agent
import android.app.Notification
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

data class IncomingMsg(
    val id: String, val pkg: String, val appLabel: String,
    val sender: String, val text: String, val replyAction: Notification.Action?, val timestamp: Long
)

object MessageInbox {
    private val messages = ArrayList<IncomingMsg>()
    private val seenSignatures = HashMap<String, Long>()
    private val senderLastAnnounced = HashMap<String, Long>()
    private var globalLastAnnounced = 0L

    private const val DUP_COOLDOWN_MS = 120_000L      // Same message ignored for 2 min
    private const val SENDER_COOLDOWN_MS = 25_000L    // Same sender max once / 25s
    private const val GLOBAL_COOLDOWN_MS = 18_000L    // Any announcement max once / 18s

    @Synchronized
    fun recordAndShouldAnnounce(msg: IncomingMsg): Boolean {
        val now = System.currentTimeMillis()
        // Prune old cache
        seenSignatures.entries.removeIf { now - it.value > DUP_COOLDOWN_MS }

        val sig = "${msg.pkg}|${msg.sender}|${msg.text}"
        if (seenSignatures.containsKey(sig)) return false
        seenSignatures[sig] = now

        messages.removeAll { it.sender.equals(msg.sender, true) && it.pkg == msg.pkg }
        messages.add(0, msg)
        while (messages.size > 8) messages.removeAt(messages.lastIndex)

        val senderKey = "${msg.pkg}|${msg.sender.lowercase()}"
        val lastSender = senderLastAnnounced[senderKey] ?: 0L
        if (now - lastSender < SENDER_COOLDOWN_MS) return false
        if (now - globalLastAnnounced < GLOBAL_COOLDOWN_MS) return false

        senderLastAnnounced[senderKey] = now
        globalLastAnnounced = now
        return true
    }

    @Synchronized fun dismissLatest() { if (messages.isNotEmpty()) messages.removeAt(0) }

    @Synchronized
    fun formatForPrompt(): String {
        if (messages.isEmpty()) return "(no recent incoming messages)"
        return messages.take(4).joinToString("\n") { m ->
            val r = if (m.replyAction?.remoteInputs?.isNotEmpty() == true) "REPLYABLE" else "READ_ONLY"
            "- [${m.appLabel}] ${m.sender}: \"${m.text.take(120)}\" ($r)"
        }
    }

    fun sendReply(context: Context, targetSender: String?, replyText: String): String {
        val msg = synchronized(this) {
            if (!targetSender.isNullOrBlank()) {
                messages.firstOrNull { it.sender.contains(targetSender, true) && it.replyAction?.remoteInputs?.isNotEmpty() == true }
                    ?: messages.firstOrNull { it.replyAction?.remoteInputs?.isNotEmpty() == true }
            } else messages.firstOrNull { it.replyAction?.remoteInputs?.isNotEmpty() == true }
        } ?: return "FAILED: koi replyable message nahi mila"
        val action = msg.replyAction ?: return "FAILED: reply unavailable"
        val inputs = action.remoteInputs ?: return "FAILED: no RemoteInput"
        return try {
            val fill = Intent(); val b = Bundle()
            for (ri in inputs) b.putCharSequence(ri.resultKey, replyText)
            RemoteInput.addResultsToIntent(inputs, fill, b)
            action.actionIntent.send(context, 0, fill)
            synchronized(this) { messages.remove(msg) }
            "OK: Replied to ${msg.sender} on ${msg.appLabel}"
        } catch (e: Exception) { "ERROR: ${e.message}" }
    }
}

class NotificationBrainService : NotificationListenerService() {
    private val watched = mapOf(
        "com.whatsapp" to "WhatsApp",
        "com.whatsapp.w4b" to "WhatsApp Business",
        "org.telegram.messenger" to "Telegram",
        "com.google.android.apps.messaging" to "Messages",
        "com.android.mms" to "SMS",
        "com.instagram.android" to "Instagram"
    )

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        val app = watched[pkg] ?: return
        val n = sbn.notification ?: return
        if ((n.flags and Notification.FLAG_ONGOING_EVENT) != 0) return
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        val ex = n.extras ?: return
        val sender = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val body = ex.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
            .takeUnless { it.isNullOrBlank() }
            ?: ex.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        if (sender.isBlank() || body.isBlank()) return
        val lo = body.lowercase()
        if (lo.contains("checking for new messages") || lo.contains("whatsapp web") ||
            lo.contains("ongoing call") || lo.contains("incoming voice call") ||
            lo.contains("incoming video call") || lo.contains("ringing") ||
            lo.matches(Regex("""\d+\s+new messages?"""))
        ) return

        val replyAct = n.actions?.firstOrNull { it.remoteInputs?.isNotEmpty() == true }
        val msg = IncomingMsg(sbn.key ?: "${pkg}_${System.currentTimeMillis()}", pkg, app, sender, body.take(200), replyAct, System.currentTimeMillis())
        if (MessageInbox.recordAndShouldAnnounce(msg)) {
            AgentForegroundService.announceIncomingMessage(applicationContext, app, sender, body.take(120))
        }
    }
}