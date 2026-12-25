package com.ultron.agent

import android.app.Notification
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

data class IncomingMsg(
    val id: String,
    val pkg: String,
    val appLabel: String,
    val sender: String,
    val text: String,
    val replyAction: Notification.Action?,
    val timestamp: Long
)

object MessageInbox {
    private val messages = ArrayList<IncomingMsg>()
    private var lastSignature = ""
    private var lastTimestamp = 0L

    @Synchronized
    fun record(msg: IncomingMsg): Boolean {
        val sig = "${msg.pkg}|${msg.sender}|${msg.text}"
        val now = System.currentTimeMillis()
        if (sig == lastSignature && now - lastTimestamp < 15_000L) return false
        lastSignature = sig
        lastTimestamp = now

        messages.removeAll { it.sender.equals(msg.sender, ignoreCase = true) && it.pkg == msg.pkg }
        messages.add(0, msg)
        while (messages.size > 8) messages.removeAt(messages.lastIndex)
        return true
    }

    @Synchronized
    fun latest(): IncomingMsg? = messages.firstOrNull()

    @Synchronized
    fun all(): List<IncomingMsg> = messages.toList()

    @Synchronized
    fun dismissLatest() {
        if (messages.isNotEmpty()) messages.removeAt(0)
    }

    @Synchronized
    fun formatForPrompt(): String {
        if (messages.isEmpty()) return "(no recent incoming messages)"
        return messages.take(4).joinToString("\n") { m ->
            val canReply = if (m.replyAction?.remoteInputs?.isNotEmpty() == true) "REPLYABLE" else "READ_ONLY"
            "- [${m.appLabel}] ${m.sender}: \"${m.text.take(120)}\" ($canReply)"
        }
    }

    fun sendReply(context: Context, targetSender: String?, replyText: String): String {
        val msg = synchronized(this) {
            if (!targetSender.isNullOrBlank()) {
                messages.firstOrNull {
                    it.sender.contains(targetSender, ignoreCase = true) &&
                        it.replyAction?.remoteInputs?.isNotEmpty() == true
                } ?: messages.firstOrNull { it.replyAction?.remoteInputs?.isNotEmpty() == true }
            } else {
                messages.firstOrNull { it.replyAction?.remoteInputs?.isNotEmpty() == true }
            }
        } ?: return "FAILED: koi replyable message nahi mila"

        val action = msg.replyAction ?: return "FAILED: reply action unavailable"
        val inputs = action.remoteInputs ?: return "FAILED: no RemoteInput"
        return try {
            val fillIntent = Intent()
            val bundle = Bundle()
            for (ri in inputs) {
                bundle.putCharSequence(ri.resultKey, replyText)
            }
            RemoteInput.addResultsToIntent(inputs, fillIntent, bundle)
            action.actionIntent.send(context, 0, fillIntent)
            synchronized(this) { messages.remove(msg) }
            "OK: Replied to ${msg.sender} on ${msg.appLabel}"
        } catch (e: Exception) {
            "ERROR: Reply send fail (${e.message})"
        }
    }
}

class NotificationBrainService : NotificationListenerService() {

    private val watchedApps = mapOf(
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
        val appLabel = watchedApps[pkg] ?: return
        val notif = sbn.notification ?: return

        // Ignore ongoing or summary notifications
        if ((notif.flags and Notification.FLAG_ONGOING_EVENT) != 0) return
        if ((notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val extras = notif.extras ?: return
        val sender = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        val normalText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val body = bigText.ifBlank { normalText }

        if (sender.isBlank() || body.isBlank()) return
        val lower = body.lowercase()
        if (lower.contains("checking for new messages") ||
            lower.contains("whatsapp web is currently active") ||
            lower.matches(Regex("""\d+\s+new messages?"""))
        ) return

        val replyAction = notif.actions?.firstOrNull { act ->
            act.remoteInputs?.isNotEmpty() == true
        }

        val incoming = IncomingMsg(
            id = sbn.key ?: "${pkg}_${System.currentTimeMillis()}",
            pkg = pkg,
            appLabel = appLabel,
            sender = sender,
            text = body.take(220),
            replyAction = replyAction,
            timestamp = System.currentTimeMillis()
        )

        if (MessageInbox.record(incoming)) {
            AgentForegroundService.announceIncomingMessage(applicationContext, appLabel, sender, body.take(160))
        }
    }
}