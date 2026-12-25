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
        private const val ACTION_STOP_TASK = "com.ultron.agent.STOP_TASK"
        private const val ACTION_REFRESH_ORB = "com.ultron.agent.REFRESH_ORB"
        private const val ACTION_EXIT = "com.ultron.agent.EXIT"
        private const val EXTRA_GOAL = "goal"
        private const val EXTRA_LIVE = "live"

        private val wakeRegex = Regex(
            """\b(hey\s+|ok\s+|hi\s+|oye\s+|hello\s+)?(ultron|altron|altran|oltron|ultra\s*on|ul\s*tron)\b""",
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

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var isSpeaking = false
    private var speechRecognizer: SpeechRecognizer? = null
    private var isListening = false
    private var liveChatUntil = 0L

    private val restartRunnable = Runnable { maybeStartListening() }

    override fun onCreate() {
        super.onCreate()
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
                        scheduleRestart(350)
                    }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    mainHandler.post {
                        isSpeaking = false
                        updateIdleOrb()
                        scheduleRestart(500)
                    }
                }
            })
            ttsReady = true
        }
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

            ACTION_REFRESH_ORB -> {
                orb.show()
            }

            ACTION_STANDBY -> {
                goForeground("Active — Say 'Ultron' or tap Orb")
                orb.show()
                updateIdleOrb()
                maybeStartListening()
            }

            ACTION_TOGGLE_LIVE -> {
                val enable = intent.getBooleanExtra(EXTRA_LIVE, !AgentState.liveMicEnabled.value)
                AgentState.liveMicEnabled.value = enable
                if (enable) {
                    if (!hasMicPermission()) {
                        AgentState.liveMicEnabled.value = false
                        AgentState.logs.add("ERROR: Mic permission missing.")
                    } else {
                        liveChatUntil = System.currentTimeMillis() + 30_000L
                        goForeground("LIVE — Say 'Ultron' anytime!")
                        orb.show()
                        updateIdleOrb()
                        AgentState.logs.add("LIVE MIC: ON (Say 'Ultron' or talk freely for 30s!)")
                        speakLine("Live mode online. Bolo boss!")
                    }
                } else {
                    liveChatUntil = 0L
                    stopListeningNow()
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
        scheduleRestart(400)
    }

    private fun speakLine(text: String) {
        if (!AgentState.voiceEnabled.value || !ttsReady || text.isBlank()) {
            scheduleRestart(300)
            return
        }
        stopListeningNow()
        isSpeaking = true
        setOrb(OrbState.SPEAKING)
        tts?.speak(text.take(360), TextToSpeech.QUEUE_FLUSH, null, "ultron_live_${System.currentTimeMillis()}")
    }

    private fun handleUserGoal(goal: String) {
        stopListeningNow()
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
                // Stay in live conversation window after every answer!
                if (AgentState.liveMicEnabled.value) {
                    liveChatUntil = System.currentTimeMillis() + 35_000L
                }
                updateIdleOrb()
                updateNotification(
                    if (AgentState.liveMicEnabled.value) "LIVE — Say next command or 'Ultron'"
                    else "STANDBY — Ready"
                )
                if (!isSpeaking) scheduleRestart(400)
            }
        }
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
            AgentState.logs.add("ERROR: SpeechRecognizer unavailable on this device.")
            return
        }

        mainHandler.post {
            try {
                if (speechRecognizer == null) {
                    speechRecognizer = SpeechRecognizer.createSpeechRecognizer(applicationContext).apply {
                        setRecognitionListener(liveListener)
                    }
                }
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                }
                isListening = true
                updateIdleOrb()
                speechRecognizer?.startListening(intent)
            } catch (_: Exception) {
                isListening = false
                scheduleRestart(1200)
            }
        }
    }

    private fun stopListeningNow() {
        mainHandler.removeCallbacks(restartRunnable)
        if (isListening) {
            isListening = false
            try {
                speechRecognizer?.cancel()
            } catch (_: Exception) {}
        }
    }

    private val liveListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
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
            val backoff = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 350L
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 1000L
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    AgentState.liveMicEnabled.value = false
                    AgentState.logs.add("ERROR: Microphone permission required for LIVE mode.")
                    return
                }
                else -> 1400L
            }
            updateIdleOrb()
            scheduleRestart(backoff)
        }

        override fun onResults(results: Bundle?) {
            isListening = false
            val candidates = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val best = candidates.firstOrNull()?.trim().orEmpty()
            if (best.isBlank()) {
                scheduleRestart(350)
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
                    speakLine("Theek hai, standby pe ja raha hoon. Ultron bolke bulana.")
                } else {
                    AgentState.logs.add("YOU (LIVE): $best")
                    handleUserGoal(best)
                }
            } else {
                // Heard background speech without wake word — ignore quietly
                scheduleRestart(300)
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
        try { speechRecognizer?.destroy() } catch (_: Exception) {}
        speechRecognizer = null
        orb.hide()
        loop.stop()
        scope.cancel()
        AgentState.serviceActive.value = false
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}