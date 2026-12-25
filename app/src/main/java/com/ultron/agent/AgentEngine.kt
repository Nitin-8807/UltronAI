package com.ultron.agent

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.delay
import org.json.JSONObject

data class AgentAction(
    val thought: String,
    val action: String,
    val appName: String? = null,
    val nodeId: Int? = null,
    val x: Int? = null,
    val y: Int? = null,
    val endX: Int? = null,
    val endY: Int? = null,
    val text: String? = null,
    val pressEnter: Boolean = false,
    val message: String? = null
)

private fun JSONObject.nullableString(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return optString(key).trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
}

private fun JSONObject.nullableInt(key: String): Int? {
    if (!has(key) || isNull(key)) return null
    return optInt(key, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
}

fun parseAgentAction(raw: String): AgentAction {
    val clean = raw.trim()
        .removePrefix("```json")
        .removePrefix("```")
        .removeSuffix("```")
        .trim()
    val start = clean.indexOf('{')
    val end = clean.lastIndexOf('}')
    val slice = if (start >= 0 && end > start) clean.substring(start, end + 1) else clean
    val obj = JSONObject(slice)
    return AgentAction(
        thought = obj.nullableString("thought") ?: "...",
        action = obj.nullableString("action")?.lowercase() ?: "done",
        appName = obj.nullableString("appName"),
        nodeId = obj.nullableInt("nodeId"),
        x = obj.nullableInt("x"),
        y = obj.nullableInt("y"),
        endX = obj.nullableInt("endX"),
        endY = obj.nullableInt("endY"),
        text = obj.nullableString("text"),
        pressEnter = obj.optBoolean("pressEnter", false),
        message = obj.nullableString("message")
    )
}

object AppLauncher {
    fun launchByNameOrPkg(context: Context, query: String): String {
        val pm = context.packageManager
        val q = query.trim().lowercase()

        // Try direct package name first
        pm.getLaunchIntentForPackage(query.trim())?.let { intent ->
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            return "OK: launched package ${query.trim()}"
        }

        // Search all installed launcher apps by display name
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, 0)
        var exactMatch: String? = null
        var partialMatch: Pair<String, String>? = null

        for (ri in apps) {
            val pkg = ri.activityInfo.packageName
            val label = ri.loadLabel(pm).toString().trim()
            val labelLower = label.lowercase()
            if (labelLower == q) {
                exactMatch = pkg
                break
            }
            if (partialMatch == null && (labelLower.contains(q) || pkg.lowercase().contains(q))) {
                partialMatch = pkg to label
            }
        }

        val chosenPkg = exactMatch ?: partialMatch?.first
            ?: return "FAILED: app '$query' not found on device"
        val launch = pm.getLaunchIntentForPackage(chosenPkg)
            ?: return "FAILED: cannot open $chosenPkg"
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launch)
        return "OK: launched ${partialMatch?.second ?: query} ($chosenPkg)"
    }
}

class ActionExecutor(private val context: Context) {
    suspend fun execute(act: AgentAction): String {
        val a11y = PhoneAccessibilityService.instance
        val (w, h) = a11y?.screenSize() ?: (1080 to 2400)

        return when (act.action) {
            "launch_app" -> {
                val name = act.appName ?: act.text ?: return "ERROR: missing appName"
                AppLauncher.launchByNameOrPkg(context, name)
            }
            "click_node" -> {
                val id = act.nodeId ?: return "ERROR: missing nodeId"
                if (a11y?.clickNode(id) == true) "OK: clicked [$id]"
                else "FAILED: could not click [$id]"
            }
            "tap" -> {
                val x = act.x ?: return "ERROR: missing x"
                val y = act.y ?: return "ERROR: missing y"
                if (a11y?.tap(x.toFloat(), y.toFloat()) == true) "OK: tapped ($x,$y)"
                else "FAILED: accessibility off"
            }
            "type" -> {
                val txt = act.text ?: return "ERROR: missing text"
                if (a11y == null) return "FAILED: accessibility off"
                var ok = a11y.typeInNode(act.nodeId, txt, act.pressEnter)
                if (!ok && act.nodeId != null) {
                    // Click wrapper first to focus inner EditText, then type
                    a11y.clickNode(act.nodeId)
                    delay(400)
                    ok = a11y.typeInNode(null, txt, act.pressEnter)
                }
                if (ok) "OK: typed '$txt'" else "FAILED: no editable field found"
            }
            "scroll_down" -> {
                if (a11y?.swipe(w * 0.5f, h * 0.78f, w * 0.5f, h * 0.28f, 380) == true) "OK: scrolled down"
                else "FAILED: accessibility off"
            }
            "scroll_up" -> {
                if (a11y?.swipe(w * 0.5f, h * 0.30f, w * 0.5f, h * 0.78f, 380) == true) "OK: scrolled up"
                else "FAILED: accessibility off"
            }
            "swipe" -> {
                val x1 = (act.x ?: (w / 2)).toFloat()
                val y1 = (act.y ?: (h * 3 / 4)).toFloat()
                val x2 = (act.endX ?: (w / 2)).toFloat()
                val y2 = (act.endY ?: (h / 4)).toFloat()
                if (a11y?.swipe(x1, y1, x2, y2, 350) == true) "OK: swiped"
                else "FAILED: accessibility off"
            }
            "back" -> if (a11y?.goBack() == true) "OK: back" else "FAILED: accessibility off"
            "home" -> if (a11y?.goHome() == true) "OK: home" else "FAILED: accessibility off"
            "recents" -> if (a11y?.openRecents() == true) "OK: recents" else "FAILED: accessibility off"
            "notifications" -> if (a11y?.openNotifications() == true) "OK: notifications" else "FAILED: accessibility off"
            "wait" -> {
                delay(1500)
                "OK: waited 1.5s"
            }
            else -> "UNKNOWN: ${act.action}"
        }
    }
}

class AgentLoop(
    private val context: Context,
    private val maxSteps: Int = 12
) {
    private val executor = ActionExecutor(context)

    @Volatile
    private var cancelled = false

    fun stop() {
        cancelled = true
    }

    suspend fun run(
        config: BrainConfig,
        goal: String,
        onLog: (String) -> Unit,
        onFinishSpeak: (String) -> Unit
    ) {
        cancelled = false
        val history = mutableListOf<String>()

        for (step in 1..maxSteps) {
            if (cancelled) {
                onLog("STOPPED by user.")
                return
            }

            val screen = PhoneAccessibilityService.instance?.dumpScreen()
                ?: "ACCESSIBILITY_OFF (User can still use launch_app, tell them to enable ULTRON Screen Control for taps/typing)"

            val raw = try {
                BrainClient.decideAction(config, goal, screen, history)
            } catch (e: Exception) {
                val msg = "ERROR: ${e.message}"
                onLog(msg)
                onFinishSpeak("Network ya API error aa gaya.")
                return
            }

            val act = try {
                parseAgentAction(raw)
            } catch (_: Exception) {
                onLog("[$step] Bad JSON from AI: ${raw.take(120)}")
                history.add("Step $step: ERROR invalid JSON, return strict JSON only.")
                continue
            }

            onLog("[$step] ${act.thought} -> ${act.action}")

            when (act.action) {
                "done" -> {
                    val msg = act.message ?: "Task complete!"
                    onLog("DONE: $msg")
                    onFinishSpeak(msg)
                    return
                }
                "ask_user" -> {
                    val msg = act.message ?: "Confirmation needed."
                    onLog("ASK USER: $msg")
                    onFinishSpeak(msg)
                    return
                }
                else -> {
                    val res = executor.execute(act)
                    onLog("  ↳ $res")
                    history.add("Step $step: ${act.action}(app=${act.appName}, node=${act.nodeId}, text=${act.text}) => $res")
                    delay(if (act.action == "launch_app") 1600 else 1000)
                }
            }
        }
        onLog("Stopped after $maxSteps steps.")
        onFinishSpeak("Max steps ho gaye, task yahin rok diya.")
    }
}