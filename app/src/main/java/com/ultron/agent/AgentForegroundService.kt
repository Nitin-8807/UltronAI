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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
    val downloadingModel = mutableStateOf(false)
    val modelReady = mutableStateOf(false)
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
        private const val ACTION_WAKE_LIVE = "com.ultron.agent.WAKE_LIVE"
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
            """\b(hey\s+|ok\s+|hi\s+|oye\s+|hello\s+)?(ultron|altron|altran|oltron|eltron|all\s*tron|ultra\s*on|ul\s*tron|ultra|jarvis|jar\s*vis)\b""",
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

        fun wakeLive(context: Context) {
            val i = Intent(context, AgentForegroundService::class.java).apply { action = ACTION_WAKE_LIVE }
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
            try { ContextCompat.startForegroundService(context, i) } catch (_: Exception) {}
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
    private lateinit var vosk: VoskWakeEngine

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var isSpeaking = false
    private var liveChatUntil = 0L

    private val resumeMicRunnable = Runnable {
        if (AgentState.liveMicEnabled.value && !isSpeaking && !AgentState.busy.value) {
            vosk.setPaused(false)
            updateIdleOrb()
        }
    }

    override fun onCreate() {
        super.onCreate()
        loop = AgentLoop(applicationContext)
        tts = TextToSpeech(this, this)
        ensureChannel()
        AgentState.modelReady.value = VoskModelManager.isReady(applicationContext)

        orb = FloatingOrb(
            context = applicationContext,
            onTap = { triggerWakeAndListen() },
            onLongPress = { cancelCurrentTask() }
        )

        vosk = VoskWakeEngine(
            context = applicationContext,
            onWakeDetected = {
                mainHandler.post {
                    if (!isSpeaking && !AgentState.busy.value) {
                        setOrb(OrbState.LISTENING)
                        AgentState.status.value = "LISTENING"
                    }
                }
            },
            onFinalText = { spoken ->
                mainHandler.post { onSpeechHeard(spoken) }
            },
            onError = { err ->
                mainHandler.post {
                    AgentState.logs.add("MIC WARN: $err")
                }
            }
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
                        vosk.setPaused(true)
                        setOrb(OrbState.SPEAKING)
                    }
                }
                override fun onDone(utteranceId: String?) {
                    mainHandler.post {
                        isSpeaking = false
                        mainHandler.removeCallbacks(resumeMicRunnable)
                        mainHandler.postDelayed(resumeMicRunnable, 380)
                    }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    mainHandler.post {
                        isSpeaking = false
                        mainHandler.postDelayed(resumeMicRunnable, 450)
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
            AgentState.downloadingModel.value -> "DOWNLOAD"
            AgentState.busy.value -> "ACTING"
            inLive -> "LIVE CHAT"
            AgentState.liveMicEnabled.value -> "SILENT ON"
            else -> "STANDBY"
        }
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

    private fun enableSilentVosk(greet: Boolean) {
        if (!hasMicPermission()) {
            AgentState.liveMicEnabled.value = false
            AgentState.logs.add("ERROR: Mic permission missing. Tap LIVE to allow.")
            return
        }
        if (AgentState.downloadingModel.value) return

        goForeground("Silent Voice — Say 'Ultron'!")
        orb.show()

        scope.launch {
            if (!VoskModelManager.isReady(applicationContext)) {
                AgentState.downloadingModel.value = true
                updateIdleOrb()
                val res = VoskModelManager.downloadAndExtract(applicationContext) { msg ->
                    mainHandler.post {
                        AgentState.logs.add(msg)
                        updateNotification(msg)
                    }
                }
                AgentState.downloadingModel.value = false
                if (res.isFailure) {
                    AgentState.liveMicEnabled.value = false
                    AgentState.logs.add("ERROR: Model download failed (${res.exceptionOrNull()?.message}). Check internet & retry.")
                    updateIdleOrb()
                    return@launch
                }
                AgentState.modelReady.value = true
            }

            val started = vosk.start()
            if (started) {
                AgentState.liveMicEnabled.value = true
                vosk.setPaused(false)
                liveChatUntil = System.currentTimeMillis() + 35_000L
                updateIdleOrb()
                updateNotification("SILENT LIVE — Say 'Ultron' anytime (0% beep!)")
                if (greet) speakLine("Silent live mode online. Bolo boss!")
            } else {
                AgentState.liveMicEnabled.value = false
                AgentState.logs.add("ERROR: Could not start offline mic engine.")
                updateIdleOrb()
            }
        }
    }

    private fun triggerWakeAndListen() {
        liveChatUntil = System.currentTimeMillis() + 35_000L
        if (!AgentState.liveMicEnabled.value) {
            enableSilentVosk(greet = true)
        } else {
            orb.show()
            updateIdleOrb()
            speakLine("Haan boss, bolo!")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_EXIT -> {
                AgentState.liveMicEnabled.value = false
                vosk.stop()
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
            }

            ACTION_WAKE_LIVE -> {
                triggerWakeAndListen()
            }

            ACTION_INCOMING_MSG -> {
                val app = intent.getStringExtra(EXTRA_MSG_APP).orEmpty()
                val sender = intent.getStringExtra(EXTRA_MSG_SENDER).orEmpty()
                val text = intent.getStringExtra(EXTRA_MSG_TEXT).orEmpty()
                if (sender.isNotBlank() && !AgentState.busy.value) {
                    goForeground("Message from $sender")
                    orb.show()
                    AgentState.logs.add("MSG [$app] $sender: $text")
                    liveChatUntil = System.currentTimeMillis() + 35_000L
                    updateIdleOrb()
                    speakLine("Boss, $sender ka $app message aaya hai: ${text.take(90)}. Kya reply karoon?")
                }
            }

            ACTION_TOGGLE_LIVE -> {
                val enable = intent.getBooleanExtra(EXTRA_LIVE, !AgentState.liveMicEnabled.value)
                if (enable) {
                    enableSilentVosk(greet = true)
                } else {
                    AgentState.liveMicEnabled.value = false
                    liveChatUntil = 0L
                    vosk.stop()
                    updateIdleOrb()
                    AgentState.logs.add("SILENT MIC: OFF")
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

    private fun onSpeechHeard(raw: String) {
        if (isSpeaking || AgentState.busy.value) return
        val clean = raw.trim()
        if (clean.length < 2) return

        val inLive = System.currentTimeMillis() < liveChatUntil
        val match = wakeRegex.find(clean)

        if (match != null) {
            val afterWake = clean.substring(match.range.last + 1)
                .trim(',', '.', ' ', '!', '?')
            liveChatUntil = System.currentTimeMillis() + 35_000L
            if (afterWake.isBlank()) {
                AgentState.logs.add("YOU: $clean")
                speakLine("Haan boss, bolo!")
            } else {
                AgentState.logs.add("YOU (LIVE): $afterWake")
                handleUserGoal(afterWake)
            }
        } else if (inLive) {
            val lower = clean.lowercase()
            if (lower == "stop" || lower == "ruko" || lower == "chup" || lower == "sleep") {
                liveChatUntil = 0L
                AgentState.logs.add("YOU: $clean (Sleep -> Standby)")
                speakLine("Theek hai, standby pe hoon. Ultron bolke bulana.")
            } else {
                AgentState.logs.add("YOU (LIVE): $clean")
                handleUserGoal(clean)
            }
        }
    }

    private fun cancelCurrentTask() {
        loop.stop()
        job?.cancel()
        AgentState.pendingConfirm.value?.second?.complete(false)
        AgentState.pendingConfirm.value = null
        AgentState.busy.value = false
        tts?.stop()
        isSpeaking = false
        if (AgentState.liveMicEnabled.value) vosk.setPaused(false)
        updateIdleOrb()
    }

    private fun speakLine(text: String) {
        if (!AgentState.voiceEnabled.value || !ttsReady || text.isBlank()) {
            if (AgentState.liveMicEnabled.value) vosk.setPaused(false)
            return
        }
        vosk.setPaused(true)
        isSpeaking = true
        setOrb(OrbState.SPEAKING)
        tts?.speak(text.take(360), TextToSpeech.QUEUE_FLUSH, null, "ultron_live_${System.currentTimeMillis()}")
    }

    private fun handleUserGoal(goal: String) {
        vosk.setPaused(true)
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
                    if (AgentState.liveMicEnabled.value) "SILENT LIVE — Say 'Ultron' anytime"
                    else "STANDBY — Ready"
                )
                if (!isSpeaking && AgentState.liveMicEnabled.value) {
                    mainHandler.postDelayed(resumeMicRunnable, 400)
                }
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
        vosk.destroy()
        orb.hide()
        loop.stop()
        scope.cancel()
        AgentState.serviceActive.value = false
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}