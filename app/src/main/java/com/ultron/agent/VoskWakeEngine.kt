package com.ultron.agent
import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService

object VoskModelManager {
    private const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip"
    private const val ROOT = "vosk_en_in"
    fun findModelDir(ctx: Context): File? {
        val base = File(ctx.filesDir, ROOT); if (!base.exists()) return null
        if (File(base, "am").exists() && File(base, "conf").exists()) return base
        return base.listFiles()?.firstOrNull { it.isDirectory && File(it, "am").exists() && File(it, "conf").exists() }
    }
    fun isReady(ctx: Context) = findModelDir(ctx) != null
    suspend fun downloadAndExtract(ctx: Context, onProgress: (String) -> Unit): Result<File> = withContext(Dispatchers.IO) {
        val zip = File(ctx.cacheDir, "vosk_tmp.zip"); val dest = File(ctx.filesDir, ROOT)
        try {
            onProgress("Downloading offline wake engine (36 MB)...")
            val c = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply { connectTimeout = 20000; readTimeout = 45000; instanceFollowRedirects = true }
            val total = c.contentLengthLong; var got = 0L; var last = -1
            c.inputStream.use { inp -> FileOutputStream(zip).use { out -> val buf = ByteArray(16384); while (true) { val n = inp.read(buf); if (n <= 0) break; out.write(buf, 0, n); got += n; if (total > 0) { val pct = ((got * 100) / total).toInt(); if (pct >= last + 20) { last = pct; onProgress("Wake model: $pct%") } } } } }; c.disconnect()
            if (dest.exists()) dest.deleteRecursively(); dest.mkdirs(); val canon = dest.canonicalPath + File.separator
            ZipInputStream(zip.inputStream().buffered()).use { z -> var e = z.nextEntry; while (e != null) { val f = File(dest, e.name); if (!f.canonicalPath.startsWith(canon)) throw SecurityException("Bad zip"); if (e.isDirectory) f.mkdirs() else { f.parentFile?.mkdirs(); FileOutputStream(f).use { z.copyTo(it) } }; z.closeEntry(); e = z.nextEntry } }
            zip.delete(); Result.success(findModelDir(ctx) ?: error("Model invalid"))
        } catch (e: Exception) { zip.delete(); Result.failure(e) }
    }
}

class VoskWakeEngine(private val ctx: Context, private val onWake: () -> Unit, private val onText: (String) -> Unit, private val onErr: (String) -> Unit) : RecognitionListener {
    private var model: Model? = null; private var svc: SpeechService? = null; private var running = false
    fun isRunning() = running
    suspend fun start(): Boolean = withContext(Dispatchers.IO) {
        if (running) return@withContext true; val dir = VoskModelManager.findModelDir(ctx) ?: return@withContext false
        try { if (model == null) model = Model(dir.absolutePath); val s = SpeechService(Recognizer(model, 16000f), 16000f); s.startListening(this@VoskWakeEngine); svc = s; running = true; true }
        catch (e: Exception) { onErr(e.message ?: "Vosk error"); false }
    }
    fun stop() { running = false; try { svc?.stop(); svc?.shutdown() } catch (_: Exception) {}; svc = null }
    fun destroy() { stop(); try { model?.close() } catch (_: Exception) {}; model = null }
    private fun f(j: String?, k: String) = try { if (j.isNullOrBlank()) "" else JSONObject(j).optString(k, "").trim() } catch (_: Exception) { "" }
    override fun onPartialResult(h: String?) { val t = f(h, "partial").lowercase(); if (t.contains("ultron") || t.contains("altron") || t.contains("oltron") || t.contains("jarvis")) onWake() }
    override fun onResult(h: String?) { f(h, "text").takeIf { it.isNotBlank() }?.let(onText) }
    override fun onFinalResult(h: String?) { f(h, "text").takeIf { it.isNotBlank() }?.let(onText) }
    override fun onError(e: Exception?) { onErr(e?.message ?: "Mic error") }
    override fun onTimeout() = Unit
}