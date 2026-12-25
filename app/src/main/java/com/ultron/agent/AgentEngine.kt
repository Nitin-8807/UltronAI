package com.ultron.agent
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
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
    fun launchByNameOrPkg(ctx: Context, query: String): Pair<Boolean, String> {
        val pm = ctx.packageManager; val q = query.trim().lowercase()
        pm.getLaunchIntentForPackage(query.trim())?.let { it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); ctx.startActivity(it); return true to "OK: launched $query" }
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        var exact: String? = null; var partial: Pair<String, String>? = null
        for (ri in apps) {
            val pkg = ri.activityInfo.packageName; val lbl = ri.loadLabel(pm).toString().trim()
            if (lbl.lowercase() == q) { exact = pkg; break }
            if (partial == null && (lbl.lowercase().contains(q) || pkg.lowercase().contains(q))) partial = pkg to lbl
        }
        val pkg = exact ?: partial?.first ?: return false to "FAILED: '$query' not found"
        val intent = pm.getLaunchIntentForPackage(pkg) ?: return false to "FAILED: cannot open $pkg"
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); ctx.startActivity(intent)
        return true to "OK: launched ${partial?.second ?: query}"
    }
}

class ActionExecutor(private val ctx: Context) {
    suspend fun execute(act: AgentAction, useRoot: Boolean, onConfirmRoot: suspend (String) -> Boolean): String {
        val a = PhoneAccessibilityService.instance; val (w, h) = a?.screenSize() ?: (1080 to 2400)
        return when (act.action) {
            "launch_app" -> { val n = act.appName ?: act.text ?: return "ERR: missing appName"; val (ok, m) = AppLauncher.launchByNameOrPkg(ctx, n); if (!ok && useRoot) RootController.launchPackage(n).fold({ "OK (root): launched $n" }, { m }) else m }
            "click_node" -> { val id = act.nodeId ?: return "ERR"; if (a?.clickNode(id) == true) "OK: clicked [$id]" else "FAILED: click [$id]" }
            "tap" -> { val x = act.x ?: return "ERR"; val y = act.y ?: return "ERR"; if (useRoot) RootController.tap(x, y).fold({ "OK (root): tap" }, { "ERR" }) else if (a?.tap(x.toFloat(), y.toFloat()) == true) "OK: tap" else "FAILED: a11y off" }
            "type" -> {
                val t = act.text ?: return "ERR"
                var ok = a?.typeInNode(act.nodeId, t, act.pressEnter) == true
                if (!ok && act.nodeId != null && a != null) { a.clickNode(act.nodeId); delay(320); ok = a.typeInNode(null, t, act.pressEnter) }
                if (ok) "OK: typed '$t'" else if (useRoot) RootController.typeText(t).fold({ if (act.pressEnter) RootController.keyEvent(66); "OK (root): typed" }, { "ERR" }) else "FAILED: no input"
            }
            "scroll_down" -> if (useRoot) RootController.swipe(w/2, (h*0.78).toInt(), w/2, (h*0.28).toInt(), 320).fold({ "OK: scroll down" }, { "ERR" }) else if (a?.swipe(w*0.5f, h*0.78f, w*0.5f, h*0.28f, 320) == true) "OK: scroll down" else "FAILED"
            "scroll_up" -> if (useRoot) RootController.swipe(w/2, (h*0.30).toInt(), w/2, (h*0.78).toInt(), 320).fold({ "OK: scroll up" }, { "ERR" }) else if (a?.swipe(w*0.5f, h*0.30f, w*0.5f, h*0.78f, 320) == true) "OK: scroll up" else "FAILED"
            "swipe" -> { val x1 = act.x ?: w/2; val y1 = act.y ?: h*3/4; val x2 = act.endX ?: w/2; val y2 = act.endY ?: h/4; if (useRoot) RootController.swipe(x1, y1, x2, y2, 320).fold({ "OK: swipe" }, { "ERR" }) else if (a?.swipe(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), 320) == true) "OK: swipe" else "FAILED" }
            "back" -> if (useRoot) RootController.keyEvent(4).fold({ "OK: back" }, { "ERR" }) else if (a?.goBack() == true) "OK: back" else "FAILED"
            "home" -> if (useRoot) RootController.keyEvent(3).fold({ "OK: home" }, { "ERR" }) else if (a?.goHome() == true) "OK: home" else "FAILED"
            "recents" -> if (useRoot) RootController.keyEvent(187).fold({ "OK: recents" }, { "ERR" }) else if (a?.openRecents() == true) "OK: recents" else "FAILED"
            "notifications" -> if (a?.openNotifications() == true) "OK: notifications" else "FAILED"
            "wifi_on" -> if (useRoot) RootController.setWifi(true).fold({ "OK: WiFi ON" }, { "ERR" }) else "FAILED: Root needed"
            "wifi_off" -> if (useRoot) RootController.setWifi(false).fold({ "OK: WiFi OFF" }, { "ERR" }) else "FAILED: Root needed"
            "data_on" -> if (useRoot) RootController.setData(true).fold({ "OK: Data ON" }, { "ERR" }) else "FAILED: Root needed"
            "data_off" -> if (useRoot) RootController.setData(false).fold({ "OK: Data OFF" }, { "ERR" }) else "FAILED: Root needed"
            "bluetooth_on" -> if (useRoot) RootController.setBluetooth(true).fold({ "OK: BT ON" }, { "ERR" }) else "FAILED: Root needed"
            "bluetooth_off" -> if (useRoot) RootController.setBluetooth(false).fold({ "OK: BT OFF" }, { "ERR" }) else "FAILED: Root needed"
            "root_shell" -> {
                if (!useRoot) return "FAILED: Root off"
                val cmd = act.command ?: return "ERR"
                if (SafetyGuard.isDangerous(cmd)) return "BLOCKED: dangerous cmd"
                if (!onConfirmRoot(cmd)) return "CANCELLED"
                RootController.exec(cmd).fold({ "OK (root): ${it.take(300)}" }, { "ERR: ${it.message}" })
            }
            "wait" -> { delay(1100); "OK: waited" }
            else -> "UNKNOWN: ${act.action}"
        }
    }
}

class AgentLoop(private val ctx: Context, private val maxSteps: Int = 12) {
    private val exec = ActionExecutor(ctx)
    @Volatile private var cancelled = false
    fun stop() { cancelled = true }

    suspend fun run(
        config: BrainConfig, initialGoal: String, initialAudioWav: ByteArray?, attachment: UltronAttachment?,
        recentChat: List<ChatTurn>, onHeard: (String) -> Unit, onLog: (String) -> Unit,
        onConfirmRoot: suspend (String) -> Boolean, onFinishSpeak: (String) -> Unit
    ): String {
        cancelled = false
        val history = mutableListOf<String>()
        val rootAvail = RootController.isGranted()
        val locked = ctx.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        var goal = initialGoal; var wav = initialAudioWav; var att = attachment

        for (step in 1..maxSteps) {
            if (cancelled) { onLog("STOPPED."); return "Stopped." }
            val screen = PhoneAccessibilityService.instance?.dumpScreen() ?: "ACCESSIBILITY_OFF"
            val raw = try {
                BrainClient.decideAction(config, goal, wav, att, screen, history, recentChat, UltronMemory.formatForPrompt(ctx), MessageInbox.formatForPrompt(), rootAvail, locked)
            } catch (e: Exception) {
                onLog("ERROR: ${e.message}"); onFinishSpeak("Net ya API thoda slow hai, dubara bol bhai."); return ""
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
                "reply" -> {
                    val m = act.message.orEmpty()
                    if (m.isBlank()) return "" // Pure silence/noise ignored cleanly!
                    onLog("ULTRON: $m"); onFinishSpeak(m); return m
                }
                "reply_message" -> {
                    val res = MessageInbox.sendReply(ctx, act.sender, act.text ?: act.message ?: return "")
                    onLog("  ↳ $res")
                    val sp = if (res.startsWith("OK")) (act.message ?: "Bhej diya bhai.") else "Reply fail hua, MSG check kar."
                    onFinishSpeak(sp); return sp
                }
                "dismiss_message" -> { MessageInbox.dismissLatest(); val sp = act.message ?: "Chhod diya."; onLog("ULTRON: $sp"); onFinishSpeak(sp); return sp }
                "done" -> { val m = act.message ?: "Ho gaya bhai."; onLog("DONE: $m"); onFinishSpeak(m); return m }
                "ask_user" -> { val m = act.message ?: "Confirm kar bhai."; onLog("ASK: $m"); onFinishSpeak(m); return m }
                else -> {
                    onLog("[$step] ${act.thought} -> ${act.action}")
                    val res = exec.execute(act, rootAvail, onConfirmRoot)
                    onLog("  ↳ $res")
                    history.add("Step $step: ${act.action}(${act.appName ?: act.nodeId}) => $res")
                    delay(if (act.action == "launch_app") 1300 else 650)
                }
            }
        }
        onLog("Max steps reached."); onFinishSpeak("Max steps ho gaye, bol kya karein."); return "Max steps"
    }
}