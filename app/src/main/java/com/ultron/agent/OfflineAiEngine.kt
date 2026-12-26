package com.ultron.agent
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.nehuatl.llamacpp.LlamaHelper

class OfflineAiEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val memory: SharedConversationMemory,
    private val onStatus: (String) -> Unit
) {
    private val ggufFile get() = File(context.filesDir, "models/ultron.gguf")
    private val piperDir get() = File(context.filesDir, "models/piper")
    private val whisperDir get() = File(context.filesDir, "models/whisper")

    private val llmEvents = MutableSharedFlow<LlamaHelper.LLMEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val llama by lazy { LlamaHelper(context.contentResolver, scope, llmEvents) }
    private var llmLoaded = false
    private var tts: OfflineTts? = null
    private var stt: OfflineRecognizer? = null
    @Volatile private var activeTrack: AudioTrack? = null

    suspend fun loadModelsIfPresent() = withContext(Dispatchers.IO) {
        if (!llmLoaded && ggufFile.exists()) {
            onStatus("Loading offline brain...")
            val ready = CompletableDeferred<Boolean>()
            llama.load(
                path = Uri.fromFile(ggufFile).toString(),
                contextLength = UltronConfig.OFFLINE_CTX_SIZE,
                useMmap = true,
                loaded = { ready.complete(true) },
                failed = { r -> onStatus("LLM error: $r"); ready.complete(false) }
            )
            llmLoaded = withTimeoutOrNull(30_000L) { ready.await() } == true
        }
        if (tts == null && File(piperDir, "model.onnx").exists()) {
            onStatus("Loading Piper voice...")
            try {
                tts = OfflineTts(config = OfflineTtsConfig(model = OfflineTtsModelConfig(
                    vits = OfflineTtsVitsModelConfig(
                        model = File(piperDir, "model.onnx").absolutePath,
                        tokens = File(piperDir, "tokens.txt").absolutePath,
                        dataDir = File(piperDir, "espeak-ng-data").absolutePath,
                        noiseScale = 0.667f, noiseScaleW = 0.8f, lengthScale = 0.95f
                    ), numThreads = 2, provider = "cpu", debug = false
                )))
            } catch (e: Exception) { onStatus("Piper err: ${e.message}") }
        }
        if (stt == null && File(whisperDir, "encoder.onnx").exists()) {
            onStatus("Loading Whisper STT...")
            try {
                stt = OfflineRecognizer(config = OfflineRecognizerConfig(modelConfig = OfflineModelConfig(
                    whisper = OfflineWhisperModelConfig(
                        encoder = File(whisperDir, "encoder.onnx").absolutePath,
                        decoder = File(whisperDir, "decoder.onnx").absolutePath,
                        language = "hi", task = "transcribe"
                    ), tokens = File(whisperDir, "tokens.txt").absolutePath,
                    numThreads = UltronConfig.OFFLINE_THREADS, provider = "cpu", debug = false
                )))
            } catch (e: Exception) { onStatus("Whisper err: ${e.message}") }
        }
        onStatus(if (llmLoaded) "OFFLINE AI READY" else "OFFLINE (Add GGUF model)")
    }

    suspend fun transcribePcm16(pcm16: ShortArray): String = withContext(Dispatchers.Default) {
        val r = stt ?: return@withContext ""
        val stream = r.createStream()
        try { stream.acceptWaveform(FloatArray(pcm16.size) { pcm16[it] / 32768f }, UltronConfig.MIC_SAMPLE_RATE); r.decode(stream); r.getResult(stream).text.trim() }
        finally { stream.release() }
    }

    suspend fun generateReply(userText: String, isLlama3: Boolean = true): String = withContext(Dispatchers.IO) {
        if (!llmLoaded) return@withContext "Offline model missing hai Nitin. GGUF file files/models/ultron.gguf mein daal do."
        val prompt = memory.buildOfflineChatPrompt(userText, isLlama3); memory.addUser(userText)
        val done = CompletableDeferred<String>(); val out = StringBuilder()
        val collector = scope.launch(Dispatchers.Default) {
            llmEvents.collect { ev ->
                when (ev) {
                    is LlamaHelper.LLMEvent.Ongoing -> { out.append(ev.word); if (out.length > 260) done.complete(out.toString().trim()) }
                    is LlamaHelper.LLMEvent.Done -> done.complete(out.toString().trim())
                    is LlamaHelper.LLMEvent.Error -> done.complete(out.toString().trim().ifEmpty { "Offline brain error." })
                    else -> Unit
                }
            }
        }
        try {
            llama.predict(prompt)
            val reply = (withTimeoutOrNull(25_000L) { done.await() } ?: out.toString()).replace("<|eot_id|>", "").replace("<|im_end|>", "").trim()
            if (reply.isNotEmpty()) memory.addAssistant(reply); reply
        } finally { collector.cancel() }
    }

    suspend fun speakPiper(text: String, speed: Float = 1.05f) = withContext(Dispatchers.IO) {
        val engine = tts ?: return@withContext; stopSpeech()
        val audio = engine.generate(text = text.take(280), sid = 0, speed = speed)
        val sr = audio.sampleRate; if (audio.samples.isEmpty() || sr <= 0) return@withContext
        val pcm = ShortArray(audio.samples.size) { (audio.samples[it] * 32767f).toInt().coerceIn(-32768, 32767).toShort() }
        val tr = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(sr).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(pcm.size * 2).setTransferMode(AudioTrack.MODE_STATIC).build()
        activeTrack = tr
        try { tr.write(pcm, 0, pcm.size); tr.play(); delay((pcm.size * 1000L) / sr + 100L) }
        finally { try { tr.stop(); tr.release() } catch (_: Exception) {}; if (activeTrack === tr) activeTrack = null }
    }

    fun stopSpeech() { try { activeTrack?.stop(); activeTrack?.release() } catch (_: Exception) {}; activeTrack = null }
    fun release() { stopSpeech(); try { tts?.release() } catch (_: Exception) {}; try { stt?.release() } catch (_: Exception) {}; tts = null; stt = null }
}