package com.ultron.agent

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Toast
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

object AgentState {
    val logs = mutableStateListOf<String>()
    val recentChat = mutableStateListOf<ChatTurn>()
    val busy = mutableStateOf(false)
    val serviceActive = mutableStateOf(false)
    val liveMicEnabled = mutableStateOf(false)
    val inLiveConversation = mutableStateOf(false)
    val orbState = mutableStateOf(OrbState.STANDBY)
    val voiceEnabled = mutableStateOf(true)
    val readMessages = mutableStateOf(true)
    val rootGranted = mutableStateOf(false)
    val status = mutableStateOf("STANDBY")
    val pendingConfirm = mutableStateOf<Pair<String, CompletableDeferred<Boolean>>?>(null)
}

class AgentForegroundService : Service(), TextToSpeech.OnInitListener {

    companion object {
        private const val CHANNEL_ID = "ultron_live_channel"
        private const val NOTIF_ID = 707
        private const val ACTION_STANDBY = "com.ultron.agent.STANDBY"
        private const val ACTION_START_GOAL = "com.ultron.agent.START_GOAL"
        private const val ACTION_TOGGLE_LIVE = "com.ultron.agent.TOGGLE_LIVE"
        private const val ACTION_INCOMING_MSG = "com.ultron.agent.INCOMING_MSG"
        private const val ACTION_STOP_TASK = "com.ultron.agent.STOP_TASK"
        private const val ACTION_REFRESH_ORB = "com.ultron.agent.REFRESH_ORB"
        private const val ACTION_EXIT = "com.ultron.agent.EXIT"
        private const val EXTRA_GOAL = "goal"
        private const val EXTRA_LIVE = "live"
        private const val EXTRA_MSG_APP = "msg_app"
        private const val EXTRA_MSG_SENDER = "msg_sender"
        private const val EXTRA_MSG_TEXT = "msg_text"

        private val wakeRegex = Regex(
            """\b(hey\s+|ok\s+|hi\s+|oye\s+|hello\s+)?(ultron|altron|altran|oltron|ultra\s*on|ul\s*tron|jarvis)\b""",
            RegexOption.IGNORE_CASE
        )

        fun startStandby(context: Context) {
            val i = Intent(context, AgentForegroundService::class.java).apply { action = ACTION_STANDBY }
            ContextCompat.startForegroundService(context, i)
        }

        fun sendGoal(context: Context, goal: String) {
            val i = Intent(context, AgentForegroundService::class.java).apply {
                action = ACTION_START_GOAL
                putExtra(EXTRA_GOAL, goal)
            }
            ContextCompat.startForegroundService(context, i)
        }

        fun setLiveMic(context: Context, enabled: Boolean) {
            val i = Intent(context, AgentForegroundService::class.java).apply {
                action = ACTION_TOGGLE_LIVE
                putExtra(EXTRA_LIVE, enabled)
            }
            ContextCompat.startForegroundService(context, i)
        }

        fun announceIncomingMessage(context: Context, app: String, sender: String, text: String) {
            if (!AgentState.readMessages.value) return
            val i = Intent(context, AgentForegroundService::class.java).apply {
                action = ACTION_INCOMING_MSG
                putExtra(EXTRA_MSG_APP, app)
                putExtra(EXTRA_MSG_SENDER, sender)
                putExtra(EXTRA_MSG_TEXT, text)
            }
            try {
                ContextCompat.startForegroundService(context, i)
            } catch (_: Exception) {}
        }

        fun refreshOrb(context: Context) {
            val i = Intent(context, AgentForegroundService::class.java).apply { action = ACTION_REFRESH_ORB }
            context.startService(i)
        }

        fun stopTask(context: Context) {
            val i = Intent(context, AgentForegroundService::class.java).apply { action = ACTION_STOP_TASK }
            context.startService(i)
        }

        fun exitService(context: Context) {
            val i = Intent(context, AgentForegroundService::class.java).apply { action = ACTION_EXIT }
            context.startService(i)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private lateinit var loop: AgentLoop
    private lateinit var orb: FloatingOrb
    private lateinit var audioManager: AudioManager

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var isSpeaking = false
    private var speechRecognizer: SpeechRecognizer? = null
    private var isListening = false
    private var liveChatUntil = 0L
    private var consecutiveErrors = 0
    private var lastErrorCode = -1

    private var mutedSystem = false
    private var mutedNotif = false
    private val unmuteRunnable = Runnable { restoreBeepStreams() }
    private val restartRunnable = Runnable { maybeStartListening() }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AudioManager::class.java)
        loop = AgentLoop(applicationContext)
        tts = TextToSpeech(this, this)
        ensureChannel()
        orb = FloatingOrb(
            context = applicationContext,
            onTap = { onOrbTapped() },
            onLongPress = { cancelCurrentTask() }
        )
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("en", "IN")
            tts?.setPitch(0.78f)
            tts?.setSpeechRate(0.98f)
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    mainHandler.post {
                        isSpeaking = true
                        setOrb(OrbState.SPEAKING)
                        stopListeningNow()
                    }
                }
                override fun onDone(utteranceId: String?) {
                    mainHandler.post {
                        isSpeaking = false
                        updateIdleOrb()
                        scheduleRestart(450)
                    }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    mainHandler.post {
                        isSpeaking = false
                        updateIdleOrb()
                        scheduleRestart(700)
                    }
                }
            })
            ttsReady = true
        }
    }

    /** Temporarily mutes ONLY system/notification chimes during SpeechRecognizer start. Never touches MUSIC! */
    private fun suppressMicBeepBriefly() {
        mainHandler.removeCallbacks(unmuteRunnable)
        try {
            if (!audioManager.isStreamMute(AudioManager.STREAM_SYSTEM)) {
                audioManager.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_MUTE, 0)
                mutedSystem = true
            }
            if (!audioManager.isStreamMute(AudioManager.STREAM_NOTIFICATION)) {
                audioManager.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_MUTE, 0)
                mutedNotif = true
            }
        } catch (_: Exception) {}
        mainHandler.postDelayed(unmuteRunnable, 600)
    }

    private fun restoreBeepStreams() {
        try {
            if (mutedSystem) {
                audioManager.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_UNMUTE, 0)
                mutedSystem = false
            }
            if (mutedNotif) {
                audioManager.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_UNMUTE, 0)
                mutedNotif = false
            }
        } catch (_: Exception) {}
    }

    private fun setOrb(state: OrbState) {
        AgentState.orbState.value = state
        orb.setState(state)
    }

    private fun updateIdleOrb() {
        val inLive = System.currentTimeMillis() < liveChatUntil
        AgentState.inLiveConversation.value = inLive
        setOrb(if (inLive) OrbState.LISTENING else OrbState.STANDBY)
        AgentState.status.value = when {
            AgentState.busy.value -> "ACTING"
            inLive -> "LIVE CHAT"
            AgentState.liveMicEnabled.value -> "LISTENING"
            else -> "STANDBY"
        }
    }

    private fun onOrbTapped() {
        if (!hasMicPermission()) {
            Toast.makeText(applicationContext, "Open ULTRON & enable LIVE mic permission", Toast.LENGTH_SHORT).show()
            return
        }
        AgentState.liveMicEnabled.value = true
        liveChatUntil = System.currentTimeMillis() + 35_000L
        goForeground("LIVE — Speak now!")
        orb.show()
        updateIdleOrb()
        speakLine("Haan boss, bolo!")
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun goForeground(text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val fgsType = if (hasMicPermission()) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            startForeground(NOTIF_ID, notif, fgsType)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        AgentState.serviceActive.value = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_EXIT -> {
                AgentState.liveMicEnabled.value = false
                stopListeningNow()
                restoreBeepStreams()
                cancelCurrentTask()
                orb.hide()
                AgentState.serviceActive.value = false
                AgentState.status.value = "OFF"
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }

            ACTION_STOP_TASK -> {
                cancelCurrentTask()
                updateNotification("Task stopped — Still active!")
            }

            ACTION_REFRESH_ORB -> orb.show()

            ACTION_STANDBY -> {
                goForeground("Active — Say 'Ultron' or tap Orb")
                orb.show()
                updateIdleOrb()
                maybeStartListening()
            }

            ACTION_INCOMING_MSG -> {
                val app = intent.getStringExtra(EXTRA_MSG_APP).orEmpty()
                val sender = intent.getStringExtra(EXTRA_MSG_SENDER).orEmpty()
                val text = intent.getStringExtra(EXTRA_MSG_TEXT).orEmpty()
                if (sender.isNotBlank() && !AgentState.busy.value) {
                    goForeground("Message from $sender")
                    orb.show()
                    AgentState.logs.add("MSG [$app] $sender: $text")
                    // Open 35-second live reply window automatically!
                    if (hasMicPermission() && AgentState.liveMicEnabled.value) {
                        liveChatUntil = System.currentTimeMillis() + 35_000L
                    }
                    updateIdleOrb()
                    speakLine("Boss, $sender ka $app message aaya hai: ${text.take(90)}. Kya reply karoon?")
                }
            }

            ACTION_TOGGLE_LIVE -> {
                val enable = intent.getBooleanExtra(EXTRA_LIVE, !AgentState.liveMicEnabled.value)
                AgentState.liveMicEnabled.value = enable
                if (enable) {
                    if (!hasMicPermission()) {
                        AgentState.liveMicEnabled.value = false
                        AgentState.logs.add("ERROR: Mic permission missing.")
                    } else if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                        AgentState.liveMicEnabled.value = false
                        AgentState.logs.add("ERROR: No Speech Service! Tap SET KEY -> FIX MIC & pick Google.")
                    } else {
                        consecutiveErrors = 0
                        lastErrorCode = -1
                        liveChatUntil = System.currentTimeMillis() + 35_000L
                        goForeground("LIVE — Say 'Ultron' anytime!")
                        orb.show()
                        updateIdleOrb()
                        AgentState.logs.add("LIVE MIC: ON (Smart beep guard active!)")
                        speakLine("Live mode online. Bolo boss!")
                    }
                } else {
                    liveChatUntil = 0L
                    stopListeningNow()
                    restoreBeepStreams()
                    updateIdleOrb()
                    AgentState.logs.add("LIVE MIC: OFF")
                    updateNotification("STANDBY — Tap LIVE to listen")
                }
            }

            ACTION_START_GOAL -> {
                val goal = intent.getStringExtra(EXTRA_GOAL).orEmpty()
                if (goal.isNotBlank()) {
                    goForeground("Working: $goal")
                    orb.show()
                    handleUserGoal(goal)
                }
            }
        }
        return START_STICKY
    }

    private fun cancelCurrentTask() {
        loop.stop()
        job?.cancel()
        AgentState.pendingConfirm.value?.second?.complete(false)
        AgentState.pendingConfirm.value = null
        AgentState.busy.value = false
        tts?.stop()
        isSpeaking = false
        updateIdleOrb()
        scheduleRestart(600)
    }

    private fun speakLine(text: String) {
        if (!AgentState.voiceEnabled.value || !ttsReady || text.isBlank()) {
            scheduleRestart(400)
            return
        }
        stopListeningNow()
        restoreBeepStreams()
        isSpeaking = true
        setOrb(OrbState.SPEAKING)
        tts?.speak(text.take(360), TextToSpeech.QUEUE_FLUSH, null, "ultron_live_${System.currentTimeMillis()}")
    }

    private fun handleUserGoal(goal: String) {
        stopListeningNow()
        restoreBeepStreams()
        job?.cancel()
        AgentState.busy.value = true
        AgentState.status.value = "THINKING"
        setOrb(OrbState.THINKING)
        updateNotification("Thinking: ${goal.take(60)}")

        job = scope.launch {
            val config = BrainStorage.load(applicationContext)
            var finalReply = ""
            try {
                finalReply = loop.run(
                    config = config,
                    goal = goal,
                    recentChat = AgentState.recentChat.toList(),
                    onLog = { line ->
                        AgentState.logs.add(line)
                        updateNotification(line.take(90))
                    },
                    onConfirmRoot = { cmd ->
                        val def = CompletableDeferred<Boolean>()
                        AgentState.pendingConfirm.value = cmd to def
                        Toast.makeText(applicationContext, "Open ULTRON to Allow/Deny root!", Toast.LENGTH_LONG).show()
                        updateNotification("APPROVAL NEEDED — Tap to open")
                        val ok = withTimeoutOrNull(45_000) { def.await() } ?: false
                        AgentState.pendingConfirm.value = null
                        ok
                    },
                    onFinishSpeak = { msg ->
                        Toast.makeText(applicationContext, "ULTRON: $msg", Toast.LENGTH_SHORT).show()
                        speakLine(msg)
                    }
                )
                AgentState.recentChat.add(ChatTurn(true, goal))
                AgentState.recentChat.add(ChatTurn(false, finalReply))
                while (AgentState.recentChat.size > 12) AgentState.recentChat.removeAt(0)
            } finally {
                AgentState.busy.value = false
                if (AgentState.liveMicEnabled.value) {
                    liveChatUntil = System.currentTimeMillis() + 35_000L
                }
                updateIdleOrb()
                updateNotification(
                    if (AgentState.liveMicEnabled.value) "LIVE — Say next command or 'Ultron'"
                    else "STANDBY — Ready"
                )
                if (!isSpeaking) scheduleRestart(600)
            }
        }
    }

    private fun destroyRecognizer() {
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {}
        speechRecognizer = null
        isListening = false
    }

    private fun scheduleRestart(delayMs: Long) {
        mainHandler.removeCallbacks(restartRunnable)
        if (AgentState.liveMicEnabled.value && !isSpeaking && !AgentState.busy.value) {
            mainHandler.postDelayed(restartRunnable, delayMs)
        }
    }

    private fun maybeStartListening() {
        if (!AgentState.liveMicEnabled.value || isSpeaking || AgentState.busy.value || isListening) return
        if (!hasMicPermission()) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            AgentState.liveMicEnabled.value = false
            AgentState.logs.add("ERROR: SpeechRecognizer missing. SET KEY -> FIX MIC dabao!")
            return
        }

        mainHandler.post {
            try {
                if (speechRecognizer == null) {
                    speechRecognizer = SpeechRecognizer.createSpeechRecognizer(applicationContext).apply {
                        setRecognitionListener(liveListener)
                    }
                }
                suppressMicBeepBriefly()
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2200L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1200L)
                }
                isListening = true
                updateIdleOrb()
                speechRecognizer?.startListening(intent)
            } catch (e: Exception) {
                destroyRecognizer()
                AgentState.logs.add("MIC WARN: ${e.message}")
                scheduleRestart(1800)
            }
        }
    }

    private fun stopListeningNow() {
        mainHandler.removeCallbacks(restartRunnable)
        if (isListening) {
            isListening = false
            try { speechRecognizer?.cancel() } catch (_: Exception) {}
        }
    }

    private fun errorName(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "NETWORK_TIMEOUT"
        SpeechRecognizer.ERROR_NETWORK -> "NETWORK_ERROR"
        SpeechRecognizer.ERROR_AUDIO -> "AUDIO_ERROR"
        SpeechRecognizer.ERROR_SERVER -> "SERVER_ERROR"
        SpeechRecognizer.ERROR_CLIENT -> "CLIENT_ERROR"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "NO_SPEECH"
        SpeechRecognizer.ERROR_NO_MATCH -> "NO_MATCH"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "BUSY"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "NO_MIC_PERM"
        else -> "CODE_$code"
    }

    private val liveListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            consecutiveErrors = 0
        }
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() {
            isListening = false
        }
        override fun onPartialResults(partialResults: Bundle?) = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onError(error: Int) {
            isListening = false
            consecutiveErrors++

            // Log non-trivial error once so Redmi/Vivo issues are instantly visible!
            if (error != SpeechRecognizer.ERROR_NO_MATCH &&
                error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT &&
                error != lastErrorCode
            ) {
                lastErrorCode = error
                AgentState.logs.add("MIC INFO: ${errorName(error)} (auto-recovering...)")
            }

            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                AgentState.liveMicEnabled.value = false
                restoreBeepStreams()
                AgentState.logs.add("ERROR: Allow Microphone permission in App Settings!")
                return
            }

            // Rebuild recognizer cleanly if it gets stuck!
            if (error == SpeechRecognizer.ERROR_CLIENT ||
                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                error == SpeechRecognizer.ERROR_AUDIO ||
                consecutiveErrors >= 3
            ) {
                destroyRecognizer()
                consecutiveErrors = 0
            }

            val inLive = System.currentTimeMillis() < liveChatUntil
            val backoff = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> if (inLive) 550L else 1200L
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 1500L
                else -> 1800L
            }
            updateIdleOrb()
            scheduleRestart(backoff)
        }

        override fun onResults(results: Bundle?) {
            isListening = false
            consecutiveErrors = 0
            lastErrorCode = -1
            val candidates = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val best = candidates.firstOrNull()?.trim().orEmpty()
            if (best.isBlank()) {
                scheduleRestart(600)
                return
            }

            val inLive = System.currentTimeMillis() < liveChatUntil
            val matchedLine = candidates.firstOrNull { wakeRegex.containsMatchIn(it) }

            if (matchedLine != null) {
                val match = wakeRegex.find(matchedLine)!!
                val afterWake = matchedLine.substring(match.range.last + 1)
                    .trim(',', '.', ' ', '!', '?')
                liveChatUntil = System.currentTimeMillis() + 35_000L
                if (afterWake.isBlank()) {
                    AgentState.logs.add("YOU: $matchedLine")
                    speakLine("Haan boss, bolo!")
                } else {
                    AgentState.logs.add("YOU (LIVE): $afterWake")
                    handleUserGoal(afterWake)
                }
            } else if (inLive) {
                val lower = best.lowercase()
                if (lower == "stop" || lower == "ruko" || lower == "chup" || lower == "sleep") {
                    liveChatUntil = 0L
                    AgentState.logs.add("YOU: $best (Sleep -> Standby)")
                    speakLine("Theek hai, standby pe hoon. Ultron bolke bulana.")
                } else {
                    AgentState.logs.add("YOU (LIVE): $best")
                    handleUserGoal(best)
                }
            } else {
                scheduleRestart(900)
            }
        }
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(CHANNEL_ID, "ULTRON Live Agent", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(ch)
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val toggleLive = PendingIntent.getService(
            this, 1,
            Intent(this, AgentForegroundService::class.java).apply {
                action = ACTION_TOGGLE_LIVE
                putExtra(EXTRA_LIVE, !AgentState.liveMicEnabled.value)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 2,
            Intent(this, AgentForegroundService::class.java).apply { action = ACTION_STOP_TASK },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val exitIntent = PendingIntent.getService(
            this, 3,
            Intent(this, AgentForegroundService::class.java).apply { action = ACTION_EXIT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val liveLabel = if (AgentState.liveMicEnabled.value) "MUTE MIC" else "LIVE ON"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("ULTRON OS — ${AgentState.status.value}")
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .addAction(0, liveLabel, toggleLive)
            .addAction(0, "STOP", stopIntent)
            .addAction(0, "EXIT", exitIntent)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        AgentState.liveMicEnabled.value = false
        stopListeningNow()
        restoreBeepStreams()
        destroyRecognizer()
        orb.hide()
        loop.stop()
        scope.cancel()
        AgentState.serviceActive.value = false
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}