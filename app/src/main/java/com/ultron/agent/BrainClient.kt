package com.ultron.agent

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class BrainConfig(
    val provider: String = "GEMINI", // GEMINI or GROQ
    val apiKey: String = "",
    val model: String = "gemini-3.5-flash-lite",
    val openAiEndpoint: String = "https://api.groq.com/openai/v1/chat/completions"
)

data class ChatTurn(val isUser: Boolean, val text: String)

object BrainStorage {
    private const val PREFS = "ultron_prefs"

    fun load(context: Context): BrainConfig {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val provider = p.getString("provider", "GEMINI") ?: "GEMINI"
        val defaultModel = if (provider == "GEMINI") "gemini-3.5-flash-lite" else "llama-3.3-70b-versatile"
        return BrainConfig(
            provider = provider,
            apiKey = p.getString("api_key", "") ?: "",
            model = p.getString("model", defaultModel) ?: defaultModel,
            openAiEndpoint = p.getString("endpoint", "https://api.groq.com/openai/v1/chat/completions")
                ?: "https://api.groq.com/openai/v1/chat/completions"
        )
    }

    fun save(context: Context, config: BrainConfig) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("provider", config.provider)
            .putString("api_key", config.apiKey.trim())
            .putString("model", config.model.trim())
            .putString("endpoint", config.openAiEndpoint.trim())
            .apply()
    }
}

object BrainClient {
    private const val SYSTEM_PROMPT =
        "You are ULTRON, a sharp, loyal, futuristic AI phone assistant running on the user's Android device. " +
        "Match the user's language (Hinglish, Hindi, or English). Keep replies concise, smart, and easy to speak aloud " +
        "(no markdown stars or long lists unless asked). Note: you are currently at Level 2 (brain + voice online); " +
        "direct app tapping and root control unlock in Levels 3 and 4."

    suspend fun ask(config: BrainConfig, history: List<ChatTurn>, userMessage: String): String =
        withContext(Dispatchers.IO) {
            if (config.apiKey.isBlank()) {
                return@withContext "API key missing. Upar SET KEY dabake apni free Gemini ya Groq key daalo."
            }
            val recent = history.takeLast(10)
            if (config.provider == "GEMINI") {
                callGemini(config, recent, userMessage)
            } else {
                callOpenAiCompat(config, recent, userMessage)
            }
        }

    private fun callGemini(config: BrainConfig, history: List<ChatTurn>, userMessage: String): String {
        val urlStr = "https://generativelanguage.googleapis.com/v1beta/models/${config.model}:generateContent"
        val contents = JSONArray()
        history.forEach { turn ->
            contents.put(
                JSONObject()
                    .put("role", if (turn.isUser) "user" else "model")
                    .put("parts", JSONArray().put(JSONObject().put("text", turn.text)))
            )
        }
        contents.put(
            JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", userMessage)))
        )

        val body = JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT)))
            )
            .put("contents", contents)

        val (code, resp) = postJson(
            urlStr = urlStr,
            headers = mapOf("x-goog-api-key" to config.apiKey),
            body = body.toString()
        )
        if (code !in 200..299) {
            error("Gemini HTTP $code: ${resp.take(260)}")
        }

        val json = JSONObject(resp)
        val parts = json.getJSONArray("candidates")
            .getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")

        val out = StringBuilder()
        for (i in 0 until parts.length()) {
            val part = parts.getJSONObject(i)
            if (!part.optBoolean("thought", false)) {
                out.append(part.optString("text", ""))
            }
        }
        return out.toString().trim().ifBlank { "Empty reply from Gemini." }
    }

    private fun callOpenAiCompat(config: BrainConfig, history: List<ChatTurn>, userMessage: String): String {
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
        history.forEach { turn ->
            messages.put(
                JSONObject()
                    .put("role", if (turn.isUser) "user" else "assistant")
                    .put("content", turn.text)
            )
        }
        messages.put(JSONObject().put("role", "user").put("content", userMessage))

        val body = JSONObject()
            .put("model", config.model)
            .put("messages", messages)

        val (code, resp) = postJson(
            urlStr = config.openAiEndpoint,
            headers = mapOf("Authorization" to "Bearer ${config.apiKey}"),
            body = body.toString()
        )
        if (code !in 200..299) {
            error("API HTTP $code: ${resp.take(260)}")
        }

        val json = JSONObject(resp)
        return json.getJSONArray("choices")
            .getJSONObject(0)
            .getJSONObject("message")
            .getString("content")
            .trim()
    }

    private fun postJson(urlStr: String, headers: Map<String, String>, body: String): Pair<Int, String> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15000
            readTimeout = 30000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            return code to text
        } finally {
            conn.disconnect()
        }
    }
}