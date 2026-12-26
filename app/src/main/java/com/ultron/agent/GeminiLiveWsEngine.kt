package com.ultron.agent
import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject

class GeminiLiveWsEngine(
    private val scope: CoroutineScope,
    private val memory: SharedConversationMemory,
    private val onStatus: (String) -> Unit,
    private val onTranscript: (role: String, text: String) -> Unit,
    private val onConnectionLost: (reason: String) -> Unit
) {
    private val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(25, TimeUnit.SECONDS).build()
    @Volatile private var ws: WebSocket? = null
    @Volatile private var isReady = false
    @Volatile private var micStreaming = false
    private var micJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private val userBuf = StringBuilder()
    private val aiBuf = StringBuilder()

    fun isConnected(): Boolean = ws != null && isReady

    fun connect(apiKey: String, voiceName: String = UltronConfig.DEFAULT_VOICE) {
        disconnect()
        if (apiKey.isBlank()) { onConnectionLost("API key missing"); return }
        initOutputTrack()
        val req = Request.Builder().url("${UltronConfig.GEMINI_LIVE_WS_BASE}?key=$apiKey").build()
        onStatus("Connecting Live...")
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { sendSetup(webSocket, voiceName) }
            override fun onMessage(webSocket: WebSocket, text: String) { handleMsg(text) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                isReady = false; stopMicStream(); onConnectionLost(t.message ?: "WS failed")
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                isReady = false; stopMicStream(); if (code != 1000) onConnectionLost("Closed ($code)")
            }
        })
    }

    private fun sendSetup(socket: WebSocket, voiceName: String) {
        val setup = JSONObject().put("setup", JSONObject()
            .put("model", UltronConfig.GEMINI_LIVE_MODEL)
            .put("generationConfig", JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put("speechConfig", JSONObject().put("voiceConfig", JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voiceName)))))
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", UltronConfig.SYSTEM_INSTRUCTION))))
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject()))
        socket.send(setup.toString())
    }

    private fun seedMemory(socket: WebSocket) {
        val recent = memory.snapshot(); if (recent.isEmpty()) return
        val turns = JSONArray()
        for (m in recent) turns.put(JSONObject().put("role", if (m.role == "user") "user" else "model").put("parts", JSONArray().put(JSONObject().put("text", m.text))))
        socket.send(JSONObject().put("clientContent", JSONObject().put("turns", turns).put("turnComplete", false)).toString())
    }

    private fun handleMsg(raw: String) {
        try {
            val json = JSONObject(raw)
            if (json.has("setupComplete")) { isReady = true; ws?.let { seedMemory(it) }; onStatus("LIVE ONLINE"); startMicStream(); return }
            val sc = json.optJSONObject("serverContent") ?: return
            if (sc.optBoolean("interrupted", false)) { flushOutputAudio(); aiBuf.clear(); onStatus("LISTENING"); return }
            sc.optJSONObject("inputTranscription")?.optString("text", "")?.takeIf { it.isNotEmpty() }?.let { userBuf.append(it) }
            sc.optJSONObject("outputTranscription")?.optString("text", "")?.takeIf { it.isNotEmpty() }?.let { aiBuf.append(it) }
            val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val inline = parts.getJSONObject(i).optJSONObject("inlineData") ?: continue
                    if (inline.optString("mimeType", "").startsWith("audio/pcm")) {
                        val b64 = inline.optString("data", "")
                        if (b64.isNotEmpty()) { val pcm = Base64.decode(b64, Base64.DEFAULT); try { audioTrack?.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING) } catch (_: Exception) {} }
                    }
                }
            }
            if (sc.optBoolean("turnComplete", false)) {
                val u = userBuf.toString().trim(); val a = aiBuf.toString().trim()
                if (u.isNotEmpty()) { memory.addUser(u); onTranscript("user", u); userBuf.clear() }
                if (a.isNotEmpty()) { memory.addAssistant(a); onTranscript("assistant", a); aiBuf.clear() }
                onStatus("LIVE LISTENING")
            }
        } catch (_: Exception) {}
    }

    fun sendText(text: String) {
        val socket = ws ?: return; if (!isReady || text.isBlank()) return
        memory.addUser(text)
        socket.send(JSONObject().put("clientContent", JSONObject()
            .put("turns", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", text)))))
            .put("turnComplete", true)).toString())
    }

    @SuppressLint("MissingPermission")
    fun startMicStream() {
        if (micStreaming || !isReady) return
        val sr = UltronConfig.MIC_SAMPLE_RATE
        val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2)
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return }
        audioRecord = rec; micStreaming = true
        micJob = scope.launch(Dispatchers.IO) {
            val chunk = ByteArray(2048)
            try {
                rec.startRecording()
                while (micStreaming && isReady) {
                    val n = rec.read(chunk, 0, chunk.size)
                    if (n > 0) {
                        val b64 = Base64.encodeToString(chunk, 0, n, Base64.NO_WRAP)
                        ws?.send(JSONObject().put("realtimeInput", JSONObject().put("audio", JSONObject().put("mimeType", "audio/pcm;rate=16000").put("data", b64))).toString())
                    }
                }
            } finally { try { rec.stop() } catch (_: Exception) {}; try { rec.release() } catch (_: Exception) {} }
        }
    }

    fun stopMicStream() { micStreaming = false; micJob?.cancel(); micJob = null; audioRecord = null }
    private fun initOutputTrack() {
        releaseTrack()
        val sr = UltronConfig.LIVE_OUT_SAMPLE_RATE
        val minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val tr = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(sr).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes((minBuf * 3) / 2).setTransferMode(AudioTrack.MODE_STREAM).build()
        tr.play(); audioTrack = tr
    }
    fun flushOutputAudio() { try { audioTrack?.pause(); audioTrack?.flush(); audioTrack?.play() } catch (_: Exception) {} }
    private fun releaseTrack() { try { audioTrack?.stop(); audioTrack?.release() } catch (_: Exception) {} ; audioTrack = null }
    fun disconnect() { isReady = false; stopMicStream(); try { ws?.close(1000, "Done") } catch (_: Exception) {}; ws = null; releaseTrack() }
}