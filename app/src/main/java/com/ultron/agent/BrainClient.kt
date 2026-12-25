package com.ultron.agent
import android.content.Context
import android.util.Base64
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class BrainConfig(val provider: String = "GEMINI", val apiKey: String = "", val model: String = "gemini-3.5-flash-lite", val openAiEndpoint: String = "https://api.groq.com/openai/v1/chat/completions", val contextRef: Context? = null)
data class ChatTurn(val isUser: Boolean, val text: String)
data class UltronAttachment(val name: String, val mimeType: String, val base64Data: String?, val textContent: String?)

object BrainStorage {
    private const val PREFS = "ultron_prefs"
    fun load(c: Context): BrainConfig {
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); val prov = p.getString("provider", "GEMINI") ?: "GEMINI"
        val def = if (prov == "GEMINI") "gemini-3.5-flash-lite" else "llama-3.3-70b-versatile"
        return BrainConfig(prov, p.getString("api_key", "") ?: "", p.getString("model", def) ?: def, p.getString("endpoint", "https://api.groq.com/openai/v1/chat/completions") ?: "https://api.groq.com/openai/v1/chat/completions", c.applicationContext)
    }
    fun save(c: Context, cfg: BrainConfig) { c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("provider", cfg.provider).putString("api_key", cfg.apiKey.trim()).putString("model", cfg.model.trim()).putString("endpoint", cfg.openAiEndpoint.trim()).apply() }
    fun loadKeep24x7(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("keep_24_7", true)
    fun saveKeep24x7(c: Context, v: Boolean) { c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("keep_24_7", v).apply() }
    fun loadVoiceFx(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("voice_fx", false)
    fun saveVoiceFx(c: Context, v: Boolean) { c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("voice_fx", v).apply() }
    fun loadNeuralVoice(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("neural_voice", true)
    fun saveNeuralVoice(c: Context, v: Boolean) { c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("neural_voice", v).apply() }
    fun loadVoiceName(c: Context?) = c?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.getString("voice_name", "Algenib") ?: "Algenib"
    fun saveVoiceName(c: Context, v: String) { c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("voice_name", v).apply() }
    fun loadVoiceStyle(c: Context?) = c?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.getString("voice_style", "deep, calm, witty male Hindi/Hinglish voice") ?: "deep, calm, witty male voice"
    fun saveVoiceStyle(c: Context, v: String) { c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("voice_style", v.trim()).apply() }
    fun loadReadMsgs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("read_msgs", true)
    fun saveReadMsgs(c: Context, v: Boolean) { c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("read_msgs", v).apply() }
}

object BrainClient {
    private const val SYS =
        "You are ULTRON — a Skydive-level live Android OS brain and loyal human-like AI friend (ChatGPT-Live natural Hinglish/Hindi/English, short crisp spoken lines, zero markdown).\n" +
        "Return ONLY ONE raw JSON object:\n" +
        "{\"heard\":null,\"thought\":\"short plan\",\"steps\":[{\"action\":\"click_node|click_text|tap|type|launch_app|uninstall_app|open_camera|torch_on|torch_off|volume_up|volume_down|hotspot_on|hotspot_off|wifi_on|wifi_off|data_on|data_off|bluetooth_on|bluetooth_off|quick_settings|auto_reels|scroll_down|scroll_up|swipe|back|home|recents|notifications|reply_message|dismiss_message|root_shell|wait\",\"appName\":null,\"nodeId\":null,\"text\":null,\"sender\":null,\"x\":null,\"y\":null,\"endX\":null,\"endY\":null,\"pressEnter\":false,\"ms\":900,\"command\":null}],\"status\":\"continue|done|reply|ask_user\",\"learn\":null,\"message\":null}\n" +
        "RULES: Plan 1-4 safe steps in ONE turn when predictable. Chat/Q&A -> steps=[], status=\"reply\". Audio attached -> transcribe exact speech in \"heard\"; ignore music/reels/noise (empty message). Hotspot/WiFi/Data/BT/Uninstall work WITH & WITHOUT root. Continuous Reels -> auto_reels, status=\"done\". Save user facts in \"learn\". Never send money/UPI/passwords without ask_user."

    suspend fun transcribeGroqWhisper(cfg: BrainConfig, wav: ByteArray): String = withContext(Dispatchers.IO) {
        val b = "----Ultron${System.currentTimeMillis()}"
        val c = (URL("https://api.groq.com/openai/v1/audio/transcriptions").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 12000; readTimeout = 20000; doOutput = true
            setRequestProperty("Authorization", "Bearer ${cfg.apiKey}"); setRequestProperty("Content-Type", "multipart/form-data; boundary=$b")
        }
        try {
            DataOutputStream(c.outputStream).use { d ->
                d.writeBytes("--$b\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\nwhisper-large-v3-turbo\r\n")
                d.writeBytes("--$b\r\nContent-Disposition: form-data; name=\"response_format\"\r\n\r\njson\r\n")
                d.writeBytes("--$b\r\nContent-Disposition: form-data; name=\"file\"; filename=\"cmd.wav\"\r\nContent-Type: audio/wav\r\n\r\n")
                d.write(wav); d.writeBytes("\r\n--$b--\r\n")
            }
            val code = c.responseCode; val s = if (code in 200..299) c.inputStream else c.errorStream
            val r = s?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) error("Whisper HTTP $code"); JSONObject(r).optString("text", "").trim()
        } finally { c.disconnect() }
    }

    suspend fun planNext(cfg: BrainConfig, goal: String, wav: ByteArray?, shotB64: String?, att: UltronAttachment?, screen: String, history: List<String>, chat: List<ChatTurn>, mem: String, msgs: String, rootAvail: Boolean, locked: Boolean): String = withContext(Dispatchers.IO) {
        if (cfg.apiKey.isBlank()) return@withContext "{\"steps\":[],\"status\":\"reply\",\"message\":\"Settings kholke API key daalo bhai.\"}"
        val p = buildString {
            appendLine("MEMORY:\n$mem"); appendLine("MSGS:\n$msgs")
            if (chat.isNotEmpty()) { appendLine("CHAT:"); chat.takeLast(5).forEach { appendLine("${if (it.isUser) "U" else "A"}: ${it.text}") } }
            if (att?.textContent != null) appendLine("FILE(${att.name}):\n${att.textContent.take(10000)}") else if (att != null) appendLine("FILE: ${att.name}")
            appendLine(if (wav != null) "GOAL: (Listen to audio, put exact speech in \"heard\". Ignore music/reels!)" else "GOAL: $goal")
            appendLine("LOCKED:$locked ROOT:$rootAvail")
            if (history.isNotEmpty()) { appendLine("DONE_SO_FAR:"); history.takeLast(6).forEach { appendLine(it) } }
            appendLine("SCREEN:\n$screen\nJSON:")
        }
        if (cfg.provider == "GEMINI") callGeminiRetry(cfg, p, wav, shotB64, att) else callOpenAiRetry(cfg, p)
    }

    private class ApiHttpException(val code: Int, m: String) : RuntimeException(m)
    private suspend fun callGeminiRetry(cfg: BrainConfig, msg: String, wav: ByteArray?, img: String?, att: UltronAttachment?): String {
        var last: Exception? = null
        for (m in listOf(cfg.model.trim(), "gemini-3.1-flash-lite", "gemini-3.8-flash").distinct()) {
            for (w in listOf(0L, 800L, 1800L)) {
                if (w > 0) delay(w)
                try { return callGeminiOnce(cfg, m, msg, wav, img, att) }
                catch (e: CancellationException) { throw e }
                catch (e: ApiHttpException) { last = e; if (e.code == 404) break; if (e.code !in setOf(429, 500, 502, 503, 504)) throw e }
                catch (e: SocketTimeoutException) { last = e } catch (e: Exception) { last = e }
            }
        }
        throw last ?: IllegalStateException("Gemini unavailable")
    }
    private fun callGeminiOnce(cfg: BrainConfig, modelId: String, msg: String, wav: ByteArray?, img: String?, att: UltronAttachment?): String {
        val parts = JSONArray().put(JSONObject().put("text", msg))
        if (wav != null) parts.put(JSONObject().put("inlineData", JSONObject().put("mimeType", "audio/wav").put("data", Base64.encodeToString(wav, Base64.NO_WRAP))))
        if (img != null) parts.put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", img)))
        if (att?.base64Data != null) parts.put(JSONObject().put("inlineData", JSONObject().put("mimeType", att.mimeType).put("data", att.base64Data)))
        val body = JSONObject().put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYS))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", JSONObject().put("responseMimeType", "application/json"))
        val (code, resp) = post("https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent", mapOf("x-goog-api-key" to cfg.apiKey), body.toString())
        if (code !in 200..299) throw ApiHttpException(code, "Gemini HTTP $code ($modelId)")
        val arr = JSONObject(resp).getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
        return buildString { for (i in 0 until arr.length()) { val o = arr.getJSONObject(i); if (!o.optBoolean("thought", false)) append(o.optString("text", "")) } }.trim()
    }
    private suspend fun callOpenAiRetry(cfg: BrainConfig, msg: String): String {
        var last: Exception? = null
        for (w in listOf(0L, 900L, 2000L)) {
            if (w > 0) delay(w)
            try {
                val body = JSONObject().put("model", cfg.model).put("messages", JSONArray().put(JSONObject().put("role", "system").put("content", SYS)).put(JSONObject().put("role", "user").put("content", msg)))
                val (code, resp) = post(cfg.openAiEndpoint, mapOf("Authorization" to "Bearer ${cfg.apiKey}"), body.toString())
                if (code !in 200..299) throw ApiHttpException(code, "API HTTP $code")
                return JSONObject(resp).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim()
            } catch (e: CancellationException) { throw e }
            catch (e: ApiHttpException) { last = e; if (e.code !in setOf(429, 500, 502, 503, 504)) throw e } catch (e: Exception) { last = e }
        }
        throw last ?: IllegalStateException("API unavailable")
    }
    private fun post(url: String, headers: Map<String, String>, body: String): Pair<Int, String> {
        val c = (URL(url).openConnection() as HttpURLConnection).apply { requestMethod = "POST"; connectTimeout = 12000; readTimeout = 30000; doOutput = true; setRequestProperty("Content-Type", "application/json; charset=UTF-8"); headers.forEach { (k, v) -> setRequestProperty(k, v) } }
        return try { c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }; val code = c.responseCode; code to (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty() } finally { c.disconnect() }
    }
}