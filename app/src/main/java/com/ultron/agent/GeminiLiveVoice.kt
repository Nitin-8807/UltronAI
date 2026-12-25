package com.ultron.agent
import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.util.Base64
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

object GeminiLiveVoice {
    val AVAILABLE_VOICES = listOf("Algenib", "Orus", "Charon", "Gacrux", "Achird", "Sulafat", "Puck", "Kore")
    @Volatile private var player: MediaPlayer? = null
    @Volatile private var waiter: CompletableDeferred<Boolean>? = null
    fun stop() { try { player?.stop(); player?.release() } catch (_: Exception) {}; player = null; waiter?.complete(false); waiter = null }

    suspend fun speakHuman(ctx: Context, cfg: BrainConfig, text: String, useMovieFx: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (cfg.provider != "GEMINI" || cfg.apiKey.isBlank() || text.isBlank() || !OfflineBrain.isOnline(ctx)) return@withContext false
        val wav = synth(cfg, text.take(420)) ?: return@withContext false
        val f = File(ctx.cacheDir, "ultron_live_voice.wav")
        try { f.writeBytes(wav); if (useMovieFx) UltronVoiceFX.playWithUltronFx(f) else playWav(f) }
        catch (e: CancellationException) { throw e } catch (_: Exception) { false } finally { try { f.delete() } catch (_: Exception) {} }
    }

    private suspend fun synth(cfg: BrainConfig, text: String): ByteArray? {
        val voice = BrainStorage.loadVoiceName(cfg.contextRef); val style = BrainStorage.loadVoiceStyle(cfg.contextRef).take(60)
        for (m in listOf("gemini-3.8-flash-lite-tts", "gemini-3.8-flash-tts")) {
            try {
                val part = JSONObject().put("text", text).put("speechMetadata", JSONObject().put("style", style))
                val body = JSONObject().put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(part))))
                    .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("AUDIO")).put("speechConfig", JSONObject().put("voiceConfig", JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice)))))
                val c = (URL("https://generativelanguage.googleapis.com/v1beta/models/$m:generateContent").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"; connectTimeout = 10000; readTimeout = 18000; doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8"); setRequestProperty("x-goog-api-key", cfg.apiKey)
                }
                val resp = try { c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }; if (c.responseCode !in 200..299) null else c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() } } finally { c.disconnect() } ?: continue
                val parts = JSONObject(resp).getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
                for (i in 0 until parts.length()) { val b64 = parts.getJSONObject(i).optJSONObject("inlineData")?.optString("data", "").orEmpty(); if (b64.isNotBlank()) return Base64.decode(b64, Base64.DEFAULT) }
            } catch (e: CancellationException) { throw e } catch (_: Exception) {}
        }; return null
    }

    private suspend fun playWav(file: File): Boolean = withContext(Dispatchers.Main) {
        stop(); val done = CompletableDeferred<Boolean>(); waiter = done; val mp = MediaPlayer(); player = mp
        try {
            mp.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            mp.setDataSource(file.absolutePath); mp.setOnCompletionListener { done.complete(true) }; mp.setOnErrorListener { _, _, _ -> done.complete(false); true }
            mp.prepare(); mp.start(); withTimeoutOrNull(25_000L) { done.await() } == true
        } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
        finally { if (player === mp) { try { mp.release() } catch (_: Exception) {}; player = null }; if (waiter === done) waiter = null }
    }
}