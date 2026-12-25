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
    private const val MODEL_ROOT = "vosk_en_in"

    fun findModelDir(context: Context): File? {
        val base = File(context.filesDir, MODEL_ROOT)
        if (!base.exists()) return null
        if (File(base, "am").exists() && File(base, "conf").exists()) return base
        return base.listFiles()?.firstOrNull { f ->
            f.isDirectory && File(f, "am").exists() && File(f, "conf").exists()
        }
    }

    fun isReady(context: Context): Boolean = findModelDir(context) != null

    suspend fun downloadAndExtract(
        context: Context,
        onProgress: (String) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        val zipFile = File(context.cacheDir, "vosk_model_tmp.zip")
        val destDir = File(context.filesDir, MODEL_ROOT)
        try {
            onProgress("Downloading silent voice engine (36 MB)...")
            val conn = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 45_000
                instanceFollowRedirects = true
            }
            val total = conn.contentLengthLong
            var downloaded = 0L
            var lastPct = -1

            conn.inputStream.use { input ->
                FileOutputStream(zipFile).use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        if (total > 0) {
                            val pct = ((downloaded * 100) / total).toInt()
                            if (pct >= lastPct + 20) {
                                lastPct = pct
                                onProgress("Voice model download: $pct%")
                            }
                        }
                    }
                }
            }
            conn.disconnect()

            onProgress("Extracting voice model...")
            if (destDir.exists()) destDir.deleteRecursively()
            destDir.mkdirs()
            val destCanonical = destDir.canonicalPath + File.separator

            ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val outFile = File(destDir, entry.name)
                    if (!outFile.canonicalPath.startsWith(destCanonical)) {
                        throw SecurityException("Invalid zip entry path")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            zipFile.delete()

            val readyDir = findModelDir(context)
                ?: return@withContext Result.failure(IllegalStateException("Extracted model invalid"))
            onProgress("Voice engine READY! (0% beep, offline!)")
            Result.success(readyDir)
        } catch (e: Exception) {
            zipFile.delete()
            Result.failure(e)
        }
    }
}

class VoskWakeEngine(
    private val context: Context,
    private val onWakeDetected: () -> Unit,
    private val onFinalText: (String) -> Unit,
    private val onError: (String) -> Unit
) : RecognitionListener {

    private var model: Model? = null
    private var speechService: SpeechService? = null
    private var running = false

    fun isRunning(): Boolean = running

    suspend fun start(): Boolean = withContext(Dispatchers.IO) {
        if (running) return@withContext true
        val modelDir = VoskModelManager.findModelDir(context) ?: return@withContext false
        try {
            if (model == null) {
                model = Model(modelDir.absolutePath)
            }
            val rec = Recognizer(model, 16000.0f)
            val svc = SpeechService(rec, 16000.0f)
            svc.startListening(this@VoskWakeEngine)
            speechService = svc
            running = true
            true
        } catch (e: Exception) {
            onError("Vosk start error: ${e.message}")
            false
        }
    }

    fun setPaused(paused: Boolean) {
        try {
            speechService?.setPause(paused)
        } catch (_: Exception) {}
    }

    fun stop() {
        running = false
        try {
            speechService?.stop()
            speechService?.shutdown()
        } catch (_: Exception) {}
        speechService = null
    }

    fun destroy() {
        stop()
        try { model?.close() } catch (_: Exception) {}
        model = null
    }

    private fun extractField(json: String?, key: String): String {
        if (json.isNullOrBlank()) return ""
        return try {
            JSONObject(json).optString(key, "").trim()
        } catch (_: Exception) {
            ""
        }
    }

    override fun onPartialResult(hypothesis: String?) {
        val text = extractField(hypothesis, "partial").lowercase()
        if (text.contains("ultron") || text.contains("altron") || text.contains("oltron") ||
            text.contains("all tron") || text.contains("ultra on") || text.contains("jarvis")
        ) {
            onWakeDetected()
        }
    }

    override fun onResult(hypothesis: String?) {
        val text = extractField(hypothesis, "text")
        if (text.isNotBlank()) onFinalText(text)
    }

    override fun onFinalResult(hypothesis: String?) {
        val text = extractField(hypothesis, "text")
        if (text.isNotBlank()) onFinalText(text)
    }

    override fun onError(exception: Exception?) {
        onError(exception?.message ?: "Offline mic error")
    }

    override fun onTimeout() = Unit
}