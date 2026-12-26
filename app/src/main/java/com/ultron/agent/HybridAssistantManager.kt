package com.ultron.agent
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class HybridAssistantManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val apiKeyProvider: () -> String,
    private val voiceNameProvider: () -> String = { UltronConfig.DEFAULT_VOICE },
    private val onTranscript: (role: String, text: String) -> Unit
) {
    val memory = SharedConversationMemory(maxMessages = 10)
    private val _mode = MutableStateFlow(AssistantMode.OFFLINE_LOCAL); val mode = _mode.asStateFlow()
    private val _status = MutableStateFlow("STANDBY"); val status = _status.asStateFlow()
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private var activeWanted = false

    private val liveEngine = GeminiLiveWsEngine(scope, memory, { _status.value = it }, onTranscript) { reason ->
        _status.value = "Fallback Offline ($reason)"; if (activeWanted) switchToOffline()
    }
    private val offlineEngine = OfflineAiEngine(context, scope, memory) { _status.value = it }

    private val cb = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { if (activeWanted && hasInternet()) switchToOnline() }
        override fun onLost(network: Network) { if (activeWanted) switchToOffline() }
    }

    fun registerNetworkWatcher() {
        try { cm?.registerNetworkCallback(NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb) } catch (_: Exception) {}
        _mode.value = if (hasInternet()) AssistantMode.ONLINE_LIVE else AssistantMode.OFFLINE_LOCAL
    }
    fun unregisterNetworkWatcher() { try { cm?.unregisterNetworkCallback(cb) } catch (_: Exception) {} }
    private fun hasInternet(): Boolean { val c = cm?.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false; return c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) }
    fun startSession() { activeWanted = true; if (hasInternet() && apiKeyProvider().isNotBlank()) switchToOnline() else switchToOffline() }
    fun stopSession() { activeWanted = false; liveEngine.disconnect(); offlineEngine.stopSpeech(); _status.value = "STANDBY" }

    private fun switchToOnline() {
        if (_mode.value == AssistantMode.ONLINE_LIVE && liveEngine.isConnected()) return
        offlineEngine.stopSpeech(); _mode.value = AssistantMode.ONLINE_LIVE; _status.value = "Switching -> LIVE"
        liveEngine.connect(apiKeyProvider(), voiceNameProvider())
    }
    private fun switchToOffline() {
        liveEngine.disconnect(); _mode.value = AssistantMode.OFFLINE_LOCAL; _status.value = "Switching -> OFFLINE"
        scope.launch(Dispatchers.IO) { offlineEngine.loadModelsIfPresent() }
    }
    fun sendText(text: String) {
        if (_mode.value == AssistantMode.ONLINE_LIVE && liveEngine.isConnected()) { liveEngine.sendText(text); onTranscript("user", text) }
        else scope.launch {
            onTranscript("user", text); val r = offlineEngine.generateReply(text)
            if (r.isNotBlank()) { onTranscript("assistant", r); offlineEngine.speakPiper(r) }
        }
    }
    fun processOfflineAudio(pcm16: ShortArray) {
        scope.launch {
            _status.value = "Offline STT..."; val t = offlineEngine.transcribePcm16(pcm16); if (t.isBlank()) return@launch
            onTranscript("user", t); _status.value = "Offline Thinking..."; val r = offlineEngine.generateReply(t)
            if (r.isNotBlank()) { onTranscript("assistant", r); _status.value = "Offline Speaking..."; offlineEngine.speakPiper(r) }
            _status.value = "OFFLINE READY"
        }
    }
    fun bargeInInterrupt() { if (_mode.value == AssistantMode.ONLINE_LIVE) liveEngine.flushOutputAudio() else offlineEngine.stopSpeech() }
    fun destroy() { stopSession(); unregisterNetworkWatcher(); offlineEngine.release() }
}