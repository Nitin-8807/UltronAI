package com.ultron.agent
import android.app.Notification
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

data class IncomingMsg(val id: String, val pkg: String, val appLabel: String, val sender: String, val text: String, val replyAction: Notification.Action?, val timestamp: Long)

object MessageInbox {
    private val msgs = ArrayList<IncomingMsg>()
    private val seen = HashMap<String, Long>(); private val lastSender = HashMap<String, Long>(); private var lastGlobal = 0L

    @Synchronized fun recordAndShouldAnnounce(m: IncomingMsg): Boolean {
        val now = System.currentTimeMillis(); seen.entries.removeIf { now - it.value > 120_000L }
        val sig = "${m.pkg}|${m.sender}|${m.text}"; if (seen.containsKey(sig)) return false; seen[sig] = now
        msgs.removeAll { it.sender.equals(m.sender, true) && it.pkg == m.pkg }; msgs.add(0, m); while (msgs.size > 8) msgs.removeAt(msgs.lastIndex)
        val sk = "${m.pkg}|${m.sender.lowercase()}"
        if (now - (lastSender[sk] ?: 0L) < 25_000L || now - lastGlobal < 18_000L) return false
        lastSender[sk] = now; lastGlobal = now; return true
    }
    @Synchronized fun dismissLatest() { if (msgs.isNotEmpty()) msgs.removeAt(0) }
    @Synchronized fun formatForPrompt(): String = if (msgs.isEmpty()) "(none)" else msgs.take(4).joinToString("\n") { "- [${it.appLabel}] ${it.sender}: \"${it.text.take(120)}\"" }
    fun sendReply(ctx: Context, target: String?, replyText: String): String {
        val m = synchronized(this) {
            if (!target.isNullOrBlank()) msgs.firstOrNull { it.sender.contains(target, true) && it.replyAction?.remoteInputs?.isNotEmpty() == true }
                ?: msgs.firstOrNull { it.replyAction?.remoteInputs?.isNotEmpty() == true }
            else msgs.firstOrNull { it.replyAction?.remoteInputs?.isNotEmpty() == true }
        } ?: return "FAILED: no replyable message"
        val act = m.replyAction ?: return "FAILED"; val inputs = act.remoteInputs ?: return "FAILED"
        return try {
            val fill = Intent(); val b = Bundle(); inputs.forEach { b.putCharSequence(it.resultKey, replyText) }
            RemoteInput.addResultsToIntent(inputs, fill, b); act.actionIntent.send(ctx, 0, fill)
            synchronized(this) { msgs.remove(m) }; "OK: Replied to ${m.sender}"
        } catch (e: Exception) { "ERR: ${e.message}" }
    }
}

class NotificationBrainService : NotificationListenerService() {
    private val watched = mapOf("com.whatsapp" to "WhatsApp", "com.whatsapp.w4b" to "WhatsApp Business", "org.telegram.messenger" to "Telegram", "com.google.android.apps.messaging" to "Messages", "com.android.mms" to "SMS", "com.instagram.android" to "Instagram")
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return; val app = watched[pkg] ?: return; val n = sbn.notification ?: return
        if ((n.flags and Notification.FLAG_ONGOING_EVENT) != 0 || (n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        val ex = n.extras ?: return; val snd = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val body = ex.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().takeUnless { it.isNullOrBlank() } ?: ex.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        if (snd.isBlank() || body.isBlank()) return
        val lo = body.lowercase()
        if (lo.contains("checking for new messages") || lo.contains("whatsapp web") || lo.contains("ongoing call") || lo.contains("incoming voice call") || lo.contains("incoming video call") || lo.contains("ringing") || lo.matches(Regex("""\d+\s+new messages?"""))) return
        val m = IncomingMsg(sbn.key ?: "${pkg}_${System.currentTimeMillis()}", pkg, app, snd, body.take(200), n.actions?.firstOrNull { it.remoteInputs?.isNotEmpty() == true }, System.currentTimeMillis())
        if (MessageInbox.recordAndShouldAnnounce(m)) AgentForegroundService.announceIncomingMessage(applicationContext, app, snd, body.take(120))
    }
}