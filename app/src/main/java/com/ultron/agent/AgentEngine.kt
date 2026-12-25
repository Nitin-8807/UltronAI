package com.ultron.agent
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONObject

data class AgentStep(val action: String, val appName: String? = null, val nodeId: Int? = null, val x: Int? = null, val y: Int? = null, val endX: Int? = null, val endY: Int? = null, val text: String? = null, val sender: String? = null, val pressEnter: Boolean = false, val ms: Long = 900L, val command: String? = null)
data class AgentPlan(val heard: String? = null, val thought: String, val status: String, val steps: List<AgentStep>, val learn: String? = null, val message: String? = null)

private fun JSONObject.ns(k: String): String? = if (!has(k) || isNull(k)) null else optString(k).trim().takeIf { it.isNotEmpty() && !it.equals("null", true) }
private fun JSONObject.ni(k: String): Int? = if (!has(k) || isNull(k)) null else optInt(k, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
private fun JSONObject.toStep() = AgentStep(ns("action")?.lowercase() ?: "wait", ns("appName"), ni("nodeId"), ni("x"), ni("y"), ni("endX"), ni("endY"), ns("text"), ns("sender"), optBoolean("pressEnter", false), optLong("ms", 900L).coerceIn(200L, 4000L), ns("command"))

fun parseAgentPlan(raw: String): AgentPlan {
    val clean = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
    val s = clean.indexOf('{'); val e = clean.lastIndexOf('}')
    val o = JSONObject(if (s >= 0 && e > s) clean.substring(s, e + 1) else clean)
    val list = mutableListOf<AgentStep>(); val arr = o.optJSONArray("steps")
    if (arr != null) { for (i in 0 until arr.length().coerceAtMost(4)) arr.optJSONObject(i)?.let { list.add(it.toStep()) } }
    else if (o.has("action") && !o.isNull("action")) {
        val leg = o.ns("action")?.lowercase() ?: "reply"
        if (leg in setOf("reply", "done", "ask_user")) return AgentPlan(o.ns("heard"), o.ns("thought") ?: "...", leg, emptyList(), o.ns("learn"), o.ns("message"))
        list.add(o.toStep()); return AgentPlan(o.ns("heard"), o.ns("thought") ?: "...", "continue", list, o.ns("learn"), o.ns("message"))
    }
    return AgentPlan(o.ns("heard"), o.ns("thought") ?: "...", o.ns("status")?.lowercase() ?: "done", list, o.ns("learn"), o.ns("message"))
}

object AppLauncher {
    fun findPackage(ctx: Context, query: String): Pair<String, String>? {
        val pm = ctx.packageManager; val q = query.trim().lowercase()
        pm.getLaunchIntentForPackage(query.trim())?.let { return query.trim() to query.trim() }
        var partial: Pair<String, String>? = null
        for (ri in pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)) {
            val pkg = ri.activityInfo.packageName; val lbl = ri.loadLabel(pm).toString().trim()
            if (lbl.lowercase() == q) return pkg to lbl
            if (partial == null && (lbl.lowercase().contains(q) || pkg.lowercase().contains(q))) partial = pkg to lbl
        }; return partial
    }
    fun launchByNameOrPkg(ctx: Context, query: String): Pair<Boolean, String> {
        val found = findPackage(ctx, query) ?: return false to "FAILED: '$query' not found"
        val intent = ctx.packageManager.getLaunchIntentForPackage(found.first) ?: return false to "FAILED"
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); ctx.startActivity(intent); return true to "OK: launched ${found.second}"
    }
}

class ActionExecutor(private val ctx: Context) {
    private fun openSafe(vararg intents: Intent): String { for (i in intents) try { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); ctx.startActivity(i); return "OK: settings" } catch (_: Exception) {}; return "FAILED" }
    suspend fun execute(act: AgentStep, useRoot: Boolean, onConfirmRoot: suspend (String) -> Boolean): String {
        val a = PhoneAccessibilityService.instance; val (w, h) = a?.screenSize() ?: (1080 to 2400); val am = ctx.getSystemService(AudioManager::class.java)
        return when (act.action) {
            "launch_app" -> { val n = act.appName ?: act.text ?: return "ERR"; val (ok, m) = AppLauncher.launchByNameOrPkg(ctx, n); if (!ok && useRoot) RootController.launchPackage(n).fold({ "OK: $n" }, { m }) else m }
            "open_camera" -> { ctx.startActivity(Intent(ctx, CameraCaptureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "OK: camera" }
            "torch_on" -> OfflineBrain.setTorch(ctx, true); "torch_off" -> OfflineBrain.setTorch(ctx, false)
            "volume_up" -> { am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI); "OK: vol+" }
            "volume_down" -> { am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI); "OK: vol-" }
            "auto_reels" -> { AgentForegroundService.startAutoReels(ctx); "OK: auto reels" }
            "reply_message" -> MessageInbox.sendReply(ctx, act.sender, act.text ?: return "ERR")
            "dismiss_message" -> { MessageInbox.dismissLatest(); "OK: dismissed" }
            "uninstall_app" -> { val f = AppLauncher.findPackage(ctx, act.appName ?: act.text ?: return "ERR") ?: return "FAILED"; if (useRoot) { if (!onConfirmRoot("pm uninstall ${f.first}")) return "CANCELLED"; RootController.exec("pm uninstall ${f.first}").fold({ "OK: uninstalled" }, { "ERR" }) } else { ctx.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:${f.first}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "OK: popup" } }
            "wifi_on", "wifi_off" -> if (useRoot) RootController.setWifi(act.action == "wifi_on").fold({ "OK: WiFi" }, { "ERR" }) else openSafe(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY) else Intent(Settings.ACTION_WIFI_SETTINGS), Intent(Settings.ACTION_WIFI_SETTINGS))
            "data_on", "data_off" -> if (useRoot) RootController.setData(act.action == "data_on").fold({ "OK: Data" }, { "ERR" }) else openSafe(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY) else Intent(Settings.ACTION_DATA_USAGE_SETTINGS), Intent(Settings.ACTION_DATA_USAGE_SETTINGS))
            "bluetooth_on", "bluetooth_off" -> if (useRoot) RootController.setBluetooth(act.action == "bluetooth_on").fold({ "OK: BT" }, { "ERR" }) else openSafe(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            "hotspot_on", "hotspot_off" -> openSafe(Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"), Intent("android.settings.TETHER_SETTINGS"), Intent(Settings.ACTION_WIRELESS_SETTINGS), Intent(Settings.ACTION_SETTINGS))
            "quick_settings" -> if (a?.openQuickSettings() == true) "OK" else "FAILED"
            "click_text" -> { val t = act.text ?: return "ERR"; val hit = a?.findNodeByLabel(t) ?: return "FAILED: '$t'"; CursorController.moveAndPulse(hit.second.first, hit.second.second, "CLICK"); delay(240); if (a.clickNode(hit.first)) "OK: '$t'" else "FAILED" }
            "click_node" -> { val id = act.nodeId ?: return "ERR"; a?.nodeCenter(id)?.let { (cx, cy) -> CursorController.moveAndPulse(cx, cy, "TAP"); delay(240) }; if (a?.clickNode(id) == true) "OK: [$id]" else "FAILED" }
            "tap" -> { val x = act.x ?: return "ERR"; val y = act.y ?: return "ERR"; CursorController.moveAndPulse(x, y, "TAP"); delay(240); if (useRoot) RootController.tap(x, y).fold({ "OK: tap" }, { "ERR" }) else if (a?.tap(x.toFloat(), y.toFloat()) == true) "OK: tap" else "FAILED" }
            "type" -> { val t = act.text ?: return "ERR"; act.nodeId?.let { a?.nodeCenter(it)?.let { (cx, cy) -> CursorController.moveAndPulse(cx, cy, "TYPE"); delay(200) } }; var ok = a?.typeInNode(act.nodeId, t, act.pressEnter) == true; if (!ok && act.nodeId != null && a != null) { a.clickNode(act.nodeId); delay(280); ok = a.typeInNode(null, t, act.pressEnter) }; if (ok) "OK: typed" else if (useRoot) RootController.typeText(t).fold({ if (act.pressEnter) RootController.keyEvent(66); "OK: typed" }, { "ERR" }) else "FAILED" }
            "scroll_down" -> { CursorController.moveAndPulse(w/2, (h*0.74).toInt(), "SCROLL"); delay(130); CursorController.moveAndPulse(w/2, (h*0.25).toInt(), "SCROLL"); if (useRoot) RootController.swipe(w/2, (h*0.78).toInt(), w/2, (h*0.26).toInt(), 280).fold({ "OK" }, { "ERR" }) else if (a?.swipe(w*0.5f, h*0.78f, w*0.5f, h*0.26f, 280) == true) "OK" else "FAILED" }
            "scroll_up" -> { CursorController.moveAndPulse(w/2, (h*0.28).toInt(), "SCROLL"); delay(130); CursorController.moveAndPulse(w/2, (h*0.75).toInt(), "SCROLL"); if (useRoot) RootController.swipe(w/2, (h*0.30).toInt(), w/2, (h*0.78).toInt(), 280).fold({ "OK" }, { "ERR" }) else if (a?.swipe(w*0.5f, h*0.30f, w*0.5f, h*0.78f, 280) == true) "OK" else "FAILED" }
            "swipe" -> { val x1 = act.x ?: w/2; val y1 = act.y ?: h*3/4; val x2 = act.endX ?: w/2; val y2 = act.endY ?: h/4; CursorController.moveAndPulse(x1, y1, "SWIPE"); delay(130); CursorController.moveAndPulse(x2, y2, "SWIPE"); if (useRoot) RootController.swipe(x1, y1, x2, y2, 280).fold({ "OK" }, { "ERR" }) else if (a?.swipe(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), 280) == true) "OK" else "FAILED" }
            "back" -> if (useRoot) RootController.keyEvent(4).fold({ "OK" }, { "ERR" }) else if (a?.goBack() == true) "OK" else "FAILED"
            "home" -> if (useRoot) RootController.keyEvent(3).fold({ "OK" }, { "ERR" }) else if (a?.goHome() == true) "OK" else "FAILED"
            "recents" -> if (useRoot) RootController.keyEvent(187).fold({ "OK" }, { "ERR" }) else if (a?.openRecents() == true) "OK" else "FAILED"
            "notifications" -> if (a?.openNotifications() == true) "OK" else "FAILED"
            "root_shell" -> { if (!useRoot) return "INFO: non-root"; val c = act.command ?: return "ERR"; if (SafetyGuard.isDangerous(c)) return "BLOCKED"; if (!onConfirmRoot(c)) return "CANCELLED"; RootController.exec(c).fold({ "OK: ${it.take(250)}" }, { "ERR" }) }
            "wait" -> { delay(act.ms); "OK: waited" }
            else -> "UNKNOWN"
        }
    }
}

class AgentLoop(private val ctx: Context, private val maxTurns: Int = 6) {
    private val exec = ActionExecutor(ctx); @Volatile private var cancelled = false; fun stop() { cancelled = true }
    suspend fun run(config: BrainConfig, initialGoal: String, initialAudioWav: ByteArray?, forceVision: Boolean, attachment: UltronAttachment?, recentChat: List<ChatTurn>, onHeard: (String) -> Unit, onLog: (String) -> Unit, onConfirmRoot: suspend (String) -> Boolean, onFinishSpeak: (String) -> Unit): String {
        cancelled = false
        if (initialAudioWav == null && attachment == null && !forceVision && initialGoal.isNotBlank()) {
            Regex("""^(?:click|tap|press|dabao)\s+(.+)$""").find(initialGoal.trim().lowercase())?.let { m ->
                val target = m.groupValues[1].trim(); val a = PhoneAccessibilityService.instance; val hit = a?.findNodeByLabel(target)
                if (hit != null) { CursorController.moveAndPulse(hit.second.first, hit.second.second, "REFLEX"); delay(220); if (a.clickNode(hit.first)) { val r = "$target click kar diya."; onLog("REFLEX (42ms): $r"); onFinishSpeak(r); return r } }
            }
            OfflineBrain.tryHandleOffline(ctx, initialGoal, !OfflineBrain.isOnline(ctx))?.let { q -> onLog("LOCAL: $q"); onFinishSpeak(q); return q }
        }
        val history = mutableListOf<String>(); val rootAvail = RootController.isGranted(); val locked = ctx.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        var goal = initialGoal; var wav = initialAudioWav; var att = attachment; var lastSig = ""
        for (turn in 1..maxTurns) {
            if (cancelled) { onLog("STOPPED."); return "Stopped." }
            val a11y = PhoneAccessibilityService.instance; val screen = a11y?.dumpScreen() ?: "ACCESSIBILITY_OFF"
            val needShot = forceVision || (turn == 1 && (screen.contains("(No readable UI nodes)") || goal.contains("screen", true) || goal.contains("dekh", true) || goal.contains("what", true) || goal.contains("kya hai", true)))
            val shotB64 = if (needShot && config.provider == "GEMINI" && !locked) a11y?.captureScreenshotBase64() else null
            if (shotB64 != null && turn == 1) onLog("EYE: Live screen observed.")
            val raw = try { BrainClient.planNext(config, goal, wav, shotB64, att, screen, history, recentChat, UltronMemory.formatForPrompt(ctx), MessageInbox.formatForPrompt(), rootAvail, locked) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { OfflineBrain.tryHandleOffline(ctx, goal, true)?.let { fb -> onLog("OFFLINE: $fb"); onFinishSpeak(fb); return fb }; onLog("ERROR: ${e.message}"); onFinishSpeak("Net off ya API error hai."); return "" }
            wav = null; att = null
            val plan = try { parseAgentPlan(raw) } catch (_: Exception) { val fb = raw.trim().take(220); onLog("ULTRON: $fb"); onFinishSpeak(fb); return fb }
            if (turn == 1 && !plan.heard.isNullOrBlank()) { goal = plan.heard; onHeard(plan.heard) }
            if (!plan.learn.isNullOrBlank() && UltronMemory.add(ctx, plan.learn)) onLog("LEARNED: ${plan.learn}")
            if (plan.steps.isEmpty()) { val m = plan.message.orEmpty(); if (m.isBlank()) return ""; onLog(if (plan.status == "done") "DONE: $m" else "ULTRON: $m"); onFinishSpeak(m); return m }
            onLog("PLAN[$turn]: ${plan.thought} (${plan.steps.size} steps)")
            for (step in plan.steps) {
                if (cancelled) return "Stopped."
                val sig = "${step.action}|${step.nodeId}|${step.text}|${step.appName}|${screen.hashCode()}"
                if (sig == lastSig && step.action != "wait") { onLog("  ↳ SKIP duplicate"); continue }
                val res = exec.execute(step, rootAvail, onConfirmRoot); lastSig = sig; onLog("  ↳ ${step.action}: $res"); history.add("${step.action} => $res")
                if (step.action == "open_camera") return "Camera ready."
                if (step.action == "auto_reels") { onFinishSpeak(plan.message ?: "Auto reels on."); return "Reels" }
                if (plan.steps.size > 1 && step.action != "wait") delay(550)
            }
            if (plan.status in setOf("done", "reply", "ask_user")) { val m = plan.message ?: "Ho gaya bhai."; onLog("DONE: $m"); onFinishSpeak(m); return m }
            delay(850)
        }
        onFinishSpeak("Ho gaya itna."); return "Done"
    }
}