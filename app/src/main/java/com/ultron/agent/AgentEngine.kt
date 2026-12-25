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

data class AgentAction(
    val heard: String? = null, val thought: String, val action: String,
    val appName: String? = null, val nodeId: Int? = null,
    val x: Int? = null, val y: Int? = null, val endX: Int? = null, val endY: Int? = null,
    val text: String? = null, val sender: String? = null, val pressEnter: Boolean = false,
    val command: String? = null, val learn: String? = null, val message: String? = null
)

private fun JSONObject.ns(k: String): String? = if (!has(k) || isNull(k)) null else optString(k).trim().takeIf { it.isNotEmpty() && !it.equals("null", true) }
private fun JSONObject.ni(k: String): Int? = if (!has(k) || isNull(k)) null else optInt(k, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }

fun parseAgentAction(raw: String): AgentAction {
    val clean = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
    val s = clean.indexOf('{'); val e = clean.lastIndexOf('}')
    val o = JSONObject(if (s >= 0 && e > s) clean.substring(s, e + 1) else clean)
    return AgentAction(o.ns("heard"), o.ns("thought") ?: "...", o.ns("action")?.lowercase() ?: "reply",
        o.ns("appName"), o.ni("nodeId"), o.ni("x"), o.ni("y"), o.ni("endX"), o.ni("endY"),
        o.ns("text"), o.ns("sender"), o.optBoolean("pressEnter", false), o.ns("command"), o.ns("learn"), o.ns("message"))
}

object AppLauncher {
    fun findPackage(ctx: Context, query: String): Pair<String, String>? {
        val pm = ctx.packageManager; val q = query.trim().lowercase()
        pm.getLaunchIntentForPackage(query.trim())?.let { return query.trim() to query.trim() }
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        var partial: Pair<String, String>? = null
        for (ri in apps) {
            val pkg = ri.activityInfo.packageName; val lbl = ri.loadLabel(pm).toString().trim()
            if (lbl.lowercase() == q) return pkg to lbl
            if (partial == null && (lbl.lowercase().contains(q) || pkg.lowercase().contains(q))) partial = pkg to lbl
        }
        return partial
    }
    fun launchByNameOrPkg(ctx: Context, query: String): Pair<Boolean, String> {
        val found = findPackage(ctx, query) ?: return false to "FAILED: '$query' not found"
        val intent = ctx.packageManager.getLaunchIntentForPackage(found.first) ?: return false to "FAILED: cannot open"
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); ctx.startActivity(intent)
        return true to "OK: launched ${found.second}"
    }
}

class ActionExecutor(private val ctx: Context) {
    private fun openSafe(vararg intents: Intent): String {
        for (i in intents) { try { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); ctx.startActivity(i); return "OK: opened settings — toggle switch via click_node!" } catch (_: Exception) {} }
        return "FAILED: settings"
    }

    suspend fun execute(act: AgentAction, useRoot: Boolean, onConfirmRoot: suspend (String) -> Boolean): String {
        val a = PhoneAccessibilityService.instance; val (w, h) = a?.screenSize() ?: (1080 to 2400)
        val am = ctx.getSystemService(AudioManager::class.java)
        return when (act.action) {
            "launch_app" -> { val n = act.appName ?: act.text ?: return "ERR"; val (ok, m) = AppLauncher.launchByNameOrPkg(ctx, n); if (!ok && useRoot) RootController.launchPackage(n).fold({ "OK: $n" }, { m }) else m }
            "open_camera" -> { ctx.startActivity(Intent(ctx, CameraCaptureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "OK: camera opened" }
            "torch_on" -> OfflineBrain.setTorch(ctx, true)
            "torch_off" -> OfflineBrain.setTorch(ctx, false)
            "volume_up" -> { am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI); "OK: volume up" }
            "volume_down" -> { am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI); "OK: volume down" }
            "auto_reels" -> { AgentForegroundService.startAutoReels(ctx); "OK: auto reels started" }
            "uninstall_app" -> {
                val n = act.appName ?: act.text ?: return "ERR"
                val found = AppLauncher.findPackage(ctx, n) ?: return "FAILED: '$n' not found"
                if (useRoot) {
                    if (!onConfirmRoot("pm uninstall ${found.first}")) return "CANCELLED"
                    RootController.exec("pm uninstall ${found.first}").fold({ "OK: uninstalled ${found.second}" }, { "ERR" })
                } else {
                    ctx.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:${found.first}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    "OK: opened uninstall popup for ${found.second}"
                }
            }
            "wifi_on", "wifi_off" -> if (useRoot) RootController.setWifi(act.action == "wifi_on").fold({ "OK: WiFi" }, { "ERR" }) else openSafe(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY) else Intent(Settings.ACTION_WIFI_SETTINGS), Intent(Settings.ACTION_WIFI_SETTINGS))
            "data_on", "data_off" -> if (useRoot) RootController.setData(act.action == "data_on").fold({ "OK: Data" }, { "ERR" }) else openSafe(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY) else Intent(Settings.ACTION_DATA_USAGE_SETTINGS), Intent(Settings.ACTION_DATA_USAGE_SETTINGS))
            "bluetooth_on", "bluetooth_off" -> if (useRoot) RootController.setBluetooth(act.action == "bluetooth_on").fold({ "OK: BT" }, { "ERR" }) else openSafe(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            "hotspot_on", "hotspot_off" -> openSafe(Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"), Intent("android.settings.TETHER_SETTINGS"), Intent(Settings.ACTION_WIRELESS_SETTINGS), Intent(Settings.ACTION_SETTINGS))
            "quick_settings" -> if (a?.openQuickSettings() == true) "OK: quick settings" else "FAILED"
            "click_node" -> {
                val id = act.nodeId ?: return "ERR"
                a?.nodeCenter(id)?.let { (cx, cy) -> CursorController.moveAndPulse(cx, cy); delay(280) }
                if (a?.clickNode(id) == true) "OK: clicked [$id]" else "FAILED: click [$id]"
            }
            "tap" -> {
                val x = act.x ?: return "ERR"; val y = act.y ?: return "ERR"
                CursorController.moveAndPulse(x, y); delay(280)
                if (useRoot) RootController.tap(x, y).fold({ "OK: tap" }, { "ERR" }) else if (a?.tap(x.toFloat(), y.toFloat()) == true) "OK: tap" else "FAILED"
            }
            "type" -> {
                val t = act.text ?: return "ERR"
                act.nodeId?.let { a?.nodeCenter(it)?.let { (cx, cy) -> CursorController.moveAndPulse(cx, cy); delay(220) } }
                var ok = a?.typeInNode(act.nodeId, t, act.pressEnter) == true
                if (!ok && act.nodeId != null && a != null) { a.clickNode(act.nodeId); delay(300); ok = a.typeInNode(null, t, act.pressEnter) }
                if (ok) "OK: typed '$t'" else if (useRoot) RootController.typeText(t).fold({ if (act.pressEnter) RootController.keyEvent(66); "OK: typed" }, { "ERR" }) else "FAILED"
            }
            "scroll_down" -> {
                CursorController.moveAndPulse(w / 2, (h * 0.72).toInt()); delay(160)
                CursorController.moveAndPulse(w / 2, (h * 0.25).toInt())
                if (useRoot) RootController.swipe(w/2, (h*0.78).toInt(), w/2, (h*0.26).toInt(), 300).fold({ "OK: scroll down" }, { "ERR" })
                else if (a?.swipe(w*0.5f, h*0.78f, w*0.5f, h*0.26f, 300) == true) "OK: scroll down" else "FAILED"
            }
            "scroll_up" -> {
                CursorController.moveAndPulse(w / 2, (h * 0.30).toInt()); delay(160)
                CursorController.moveAndPulse(w / 2, (h * 0.75).toInt())
                if (useRoot) RootController.swipe(w/2, (h*0.30).toInt(), w/2, (h*0.78).toInt(), 300).fold({ "OK: scroll up" }, { "ERR" })
                else if (a?.swipe(w*0.5f, h*0.30f, w*0.5f, h*0.78f, 300) == true) "OK: scroll up" else "FAILED"
            }
            "swipe" -> {
                val x1 = act.x ?: w/2; val y1 = act.y ?: h*3/4; val x2 = act.endX ?: w/2; val y2 = act.endY ?: h/4
                CursorController.moveAndPulse(x1, y1); delay(150); CursorController.moveAndPulse(x2, y2)
                if (useRoot) RootController.swipe(x1, y1, x2, y2, 300).fold({ "OK: swipe" }, { "ERR" })
                else if (a?.swipe(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), 300) == true) "OK: swipe" else "FAILED"
            }
            "back" -> if (useRoot) RootController.keyEvent(4).fold({ "OK: back" }, { "ERR" }) else if (a?.goBack() == true) "OK: back" else "FAILED"
            "home" -> if (useRoot) RootController.keyEvent(3).fold({ "OK: home" }, { "ERR" }) else if (a?.goHome() == true) "OK: home" else "FAILED"
            "recents" -> if (useRoot) RootController.keyEvent(187).fold({ "OK: recents" }, { "ERR" }) else if (a?.openRecents() == true) "OK: recents" else "FAILED"
            "notifications" -> if (a?.openNotifications() == true) "OK: notifications" else "FAILED"
            "root_shell" -> {
                if (!useRoot) return "INFO: non-root device"
                val cmd = act.command ?: return "ERR"
                if (SafetyGuard.isDangerous(cmd)) return "BLOCKED"
                if (!onConfirmRoot(cmd)) return "CANCELLED"
                RootController.exec(cmd).fold({ "OK: ${it.take(300)}" }, { "ERR" })
            }
            "wait" -> { delay(1000); "OK: waited" }
            else -> "UNKNOWN: ${act.action}"
        }
    }
}

class AgentLoop(private val ctx: Context, private val maxSteps: Int = 10) {
    private val exec = ActionExecutor(ctx)
    @Volatile private var cancelled = false
    fun stop() { cancelled = true }

    suspend fun run(
        config: BrainConfig, initialGoal: String, initialAudioWav: ByteArray?, forceVision: Boolean,
        attachment: UltronAttachment?, recentChat: List<ChatTurn>,
        onHeard: (String) -> Unit, onLog: (String) -> Unit,
        onConfirmRoot: suspend (String) -> Boolean, onFinishSpeak: (String) -> Unit
    ): String {
        cancelled = false
        if (initialAudioWav == null && attachment == null && !forceVision && initialGoal.isNotBlank()) {
            val quick = OfflineBrain.tryHandleOffline(ctx, initialGoal, forceOffline = !OfflineBrain.isOnline(ctx))
            if (quick != null) { onLog("LOCAL: $quick"); onFinishSpeak(quick); return quick }
        }

        val history = mutableListOf<String>()
        val rootAvail = RootController.isGranted()
        val locked = ctx.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        var goal = initialGoal; var wav = initialAudioWav; var att = attachment

        for (step in 1..maxSteps) {
            if (cancelled) { onLog("STOPPED."); return "Stopped." }
            val a11y = PhoneAccessibilityService.instance
            val screen = a11y?.dumpScreen() ?: "ACCESSIBILITY_OFF"
            val needShot = forceVision || (step == 1 && (screen.contains("(No readable UI nodes)") || goal.contains("screen", true) || goal.contains("dekh", true) || goal.contains("what", true) || goal.contains("kya hai", true)))
            val shotB64 = if (needShot && config.provider == "GEMINI" && !locked) a11y?.captureScreenshotBase64() else null
            if (shotB64 != null && step == 1) onLog("EYE: Live screen captured.")

            val raw = try {
                BrainClient.decideAction(config, goal, wav, shotB64, att, screen, history, recentChat, UltronMemory.formatForPrompt(ctx), MessageInbox.formatForPrompt(), rootAvail, locked)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val fb = OfflineBrain.tryHandleOffline(ctx, goal, forceOffline = true)
                if (fb != null) { onLog("OFFLINE: $fb"); onFinishSpeak(fb); return fb }
                onLog("ERROR: ${e.message}"); onFinishSpeak("Net off ya API error hai. Offline commands chalenge."); return ""
            }
            wav = null; att = null
            val act = try { parseAgentAction(raw) } catch (_: Exception) {
                val fb = raw.trim().take(200)
                if (step == 1 && !fb.startsWith("{")) { onLog("ULTRON: $fb"); onFinishSpeak(fb); return fb }
                history.add("Step $step: bad JSON"); continue
            }
            if (step == 1 && !act.heard.isNullOrBlank()) { goal = act.heard; onHeard(act.heard) }
            if (!act.learn.isNullOrBlank() && UltronMemory.add(ctx, act.learn)) onLog("LEARNED: ${act.learn}")

            when (act.action) {
                "reply" -> { val m = act.message.orEmpty(); if (m.isBlank()) return ""; onLog("ULTRON: $m"); onFinishSpeak(m); return m }
                "reply_message" -> {
                    val res = MessageInbox.sendReply(ctx, act.sender, act.text ?: act.message ?: return "")
                    onLog("  ↳ $res"); val sp = if (res.startsWith("OK")) (act.message ?: "Bhej diya.") else "Reply fail, MSG check kar."
                    onFinishSpeak(sp); return sp
                }
                "dismiss_message" -> { MessageInbox.dismissLatest(); val sp = act.message ?: "Chhod diya."; onLog("ULTRON: $sp"); onFinishSpeak(sp); return sp }
                "auto_reels" -> { AgentForegroundService.startAutoReels(ctx); val m = act.message ?: "Auto reels on. Stop bol dena rukne ke liye."; onLog("REELS: ON"); onFinishSpeak(m); return m }
                "done" -> { val m = act.message ?: "Ho gaya."; onLog("DONE: $m"); onFinishSpeak(m); return m }
                "ask_user" -> { val m = act.message ?: "Confirm kar."; onLog("ASK: $m"); onFinishSpeak(m); return m }
                else -> {
                    onLog("[$step] ${act.thought} -> ${act.action}")
                    val res = exec.execute(act, rootAvail, onConfirmRoot)
                    onLog("  ↳ $res")
                    history.add("Step $step: ${act.action}(${act.appName ?: act.nodeId}) => $res")
                    if (act.action == "open_camera") return "Camera ready."
                    if (act.action in setOf("scroll_down", "scroll_up", "swipe") && goal.lowercase().let { it.contains("next") || it.contains("scroll") || it.contains("agla") }) {
                        onFinishSpeak("Done."); return "Done."
                    }
                    delay(if (act.action in setOf("launch_app", "hotspot_on", "hotspot_off", "wifi_on", "wifi_off", "data_on", "data_off", "bluetooth_on", "bluetooth_off", "uninstall_app")) 1250 else 600)
                }
            }
        }
        onLog("Done max steps."); onFinishSpeak("Ho gaya itna."); return "Max steps"
    }
}