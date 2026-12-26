package com.ultron.agent

import android.Manifest
import android.annotation.SuppressLint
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
import android.os.IBinder
import android.os.PowerManager
import android.widget.Toast
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

object AgentState {
    val logs = mutableStateListOf<String>()
    val recentChat = mutableStateListOf<ChatTurn>()
    val pendingAttachment = mutableStateOf<UltronAttachment?>(null)
    val busy = mutableStateOf(false)
    val autoReels = mutableStateOf(false)
    val recordingHd = mutableStateOf(false)
    val downloadingModel = mutableStateOf(false)
    val modelReady = mutableStateOf(false)
    val serviceActive = mutableStateOf(false)
    val liveMicEnabled = mutableStateOf(false)
    val directMode = mutableStateOf(false)
    val keep24x7 = mutableStateOf(true)
    val voiceFxEnabled = mutableStateOf(false)
    val neuralVoiceEnabled = mutableStateOf(true)
    val voiceName = mutableStateOf(UltronConfig.DEFAULT_VOICE)
    val readMessages = mutableStateOf(true)
    val orbState = mutableStateOf(OrbState.STANDBY)
    val voiceEnabled = mutableStateOf(true)
    val rootGranted = mutableStateOf(false)
    val status = mutableStateOf("STANDBY")
    val hybridMode = mutableStateOf(AssistantMode.OFFLINE_LOCAL)
    val pendingConfirm = mutableStateOf<Pair<String, CompletableDeferred<Boolean>>?>(null)
}

class AgentForegroundService : Service() {
    companion object {
        private const val CH = "ultron_hybrid_channel"
        private const val NID = 707
        private const val A_STBY = "u.STBY"
        private const val A_GOAL = "u.GOAL"
        private const val A_VISION = "u.VIS"
        private const val A_LIVE = "u.LIVE"
        private const val A_WAKE = "u.WAKE"
        private const val A_247 = "u.247"
        private const val A_MSG = "u.MSG"
        private const val A_STOP = "u.STOP"
        private const val A_ORB = "u.ORB"
        private const val A_EXIT = "u.EXIT"
        private const val A_REELS = "u.REELS"

        private fun safeStartFg(c: Context, i: Intent) {
            try { ContextCompat.startForegroundService(c, i) } catch (_: Exception) {}
        }
        private fun safeStart(c: Context, i: Intent) {
            try { c.startService(i) } catch (_: Exception) {}
        }

        fun startStandby(c: Context, autoStartLive: Boolean = false) =
            safeStartFg(c, Intent(c, AgentForegroundService::class.java).apply { action = A_STBY; putExtra("auto", autoStartLive) })
        fun sendGoal(c: Context, g: String) =
            safeStartFg(c, Intent(c, AgentForegroundService::class.java).apply { action = A_GOAL; putExtra("g", g) })
        fun setLiveMic(c: Context, on: Boolean) =
            safeStartFg(c, Intent(c, AgentForegroundService::class.java).apply { action = A_LIVE; putExtra("on", on) })
        fun wakeLive(c: Context) =
            safeStartFg(c, Intent(c, AgentForegroundService::class.java).apply { action = A_WAKE })
        fun startAutoReels(c: Context) =
            safeStart(c, Intent(c, AgentForegroundService::class.java).apply { action = A_REELS })
        fun update24x7(c: Context) =
            safeStart(c, Intent(c, AgentForegroundService::class.java).apply { action = A_247 })
        fun refreshOrb(c: Context) =
            safeStart(c, Intent(c, AgentForegroundService::class.java).apply { action = A_ORB })
        fun stopTask(c: Context) =
            safeStart(c, Intent(c, AgentForegroundService::class.java).apply { action = A_STOP })
        fun exitService(c: Context) =
            safeStart(c, Intent(c, AgentForegroundService::class.java).apply { action = A_EXIT })
        fun announceIncomingMessage(c: Context, app: String, sender: String, text: String) {
            if (!AgentState.readMessages.value) return
            safeStartFg(c, Intent(c, AgentForegroundService::class.java).apply {
                action = A_MSG; putExtra("app", app); putExtra("snd", sender); putExtra("txt", text)
            })
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var hybrid: HybridAssistantManager
    private lateinit var loop: AgentLoop
    private lateinit var orb: FloatingOrb
    private var actionJob: Job? = null
    private var reelsJob: Job? = null
    private var offlineRecJob: Job? = null
    private var cpuWl: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        CursorController.init(applicationContext)
        loop = AgentLoop(applicationContext)
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CH, "ULTRON Hybrid Live", NotificationManager.IMPORTANCE_LOW)
        )

        hybrid = HybridAssistantManager(
            context = applicationContext,
            scope = scope,
            apiKeyProvider = { BrainStorage.load(applicationContext).apiKey },
            voiceNameProvider = { UltronConfig.DEFAULT_VOICE }, // "Charon" or "Fenrir"
            onTranscript = { role, text ->
                scope.launch(Dispatchers.Main) {
                    val prefix = if (role == "user") "YOU" else "ULTRON"
                    AgentState.logs.add("$prefix: $text")
                    AgentState.recentChat.add(ChatTurn(role == "user", text))
                    while (AgentState.recentChat.size > 10) AgentState.recentChat.removeAt(0)
                    updateNotif("$prefix: ${text.take(80)}")
                }
            }
        )
        hybrid.registerNetworkWatcher()

        scope.launch {
            hybrid.mode.collect { m ->
                AgentState.hybridMode.value = m
                AgentState.orbState.value = when {
                    AgentState.busy.value -> OrbState.THINKING
                    m == AssistantMode.ONLINE_LIVE && AgentState.liveMicEnabled.value -> OrbState.LISTENING
                    else -> OrbState.STANDBY
                }
                orb.setState(AgentState.orbState.value)
            }
        }
        scope.launch {
            hybrid.status.collect { s ->
                AgentState.status.value = s
                updateNotif(s)
            }
        }

        orb = FloatingOrb(
            context = applicationContext,
            onSingleTap = { onTalkOrInterrupt() },
            onSendChat = { t ->
                AgentState.logs.add("YOU (ORB): $t")
                handleCommand(t, forceVision = false)
            },
            onAskVision = {
                AgentState.logs.add("YOU (EYE): Observe screen")
                handleCommand("Look closely at this screen and explain concisely.", forceVision = true)
            },
            onOpenCamera = {
                try {
                    startActivity(Intent(this, CameraCaptureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) {}
            },
            onStopTask = { stopAllCurrent() }
        )

        syncWakeLock()
    }

    private fun hasMic() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun goFg(txt: String) {
        val n = buildNotif(txt)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val fgs = if (hasMic()) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                }
                startForeground(NID, n, fgs)
            } else {
                startForeground(NID, n)
            }
            AgentState.serviceActive.value = true
        } catch (_: Exception) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                } else {
                    startForeground(NID, n)
                }
                AgentState.serviceActive.value = true
            } catch (e: Exception) {
                AgentState.logs.add("FG WARN: ${e.message}")
            }
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun syncWakeLock() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        if (AgentState.keep24x7.value && AgentState.liveMicEnabled.value) {
            if (cpuWl == null) cpuWl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "UltronOS::Hybrid247")
            if (cpuWl?.isHeld == false) try { cpuWl?.acquire() } catch (_: Exception) {}
        } else {
            try { if (cpuWl?.isHeld == true) cpuWl?.release() } catch (_: Exception) {}
        }
    }

    private fun onTalkOrInterrupt() {
        reelsJob?.cancel()
        AgentState.autoReels.value = false
        hybrid.bargeInInterrupt()
        if (!hasMic()) {
            Toast.makeText(applicationContext, "Allow Microphone permission in Settings", Toast.LENGTH_SHORT).show()
            return
        }
        goFg("Hybrid Live Active")
        orb.show()
        if (hybrid.mode.value == AssistantMode.ONLINE_LIVE) {
            AgentState.liveMicEnabled.value = true
            syncWakeLock()
            hybrid.startSession()
        } else {
            recordOfflineTurn()
        }
    }

    private fun recordOfflineTurn() {
        offlineRecJob?.cancel()
        AgentState.recordingHd.value = true
        orb.setState(OrbState.LISTENING)
        AgentState.status.value = "OFFLINE LISTENING"
        offlineRecJob = scope.launch {
            try {
                val wav = VoiceRecorder.recordCommandWav(maxWaitForSpeechMs = 4500L, silenceStopMs = 1200L, maxRecordMs = 9500L)
                if (wav != null && wav.size > 44) {
                    val pcm = wavToShortArray(wav)
                    hybrid.processOfflineAudio(pcm)
                } else {
                    AgentState.status.value = "OFFLINE STANDBY"
                }
            } finally {
                AgentState.recordingHd.value = false
                orb.setState(OrbState.STANDBY)
            }
        }
    }

    private fun wavToShortArray(wav: ByteArray): ShortArray {
        val pcmLen = (wav.size - 44).coerceAtLeast(0)
        val count = pcmLen / 2
        val out = ShortArray(count)
        ByteBuffer.wrap(wav, 44, count * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(out)
        return out
    }

    private fun runAutoReels() {
        reelsJob?.cancel()
        AgentState.autoReels.value = true
        reelsJob = scope.launch {
            val a = PhoneAccessibilityService.instance
            val (w, h) = a?.screenSize() ?: (1080 to 2400)
            for (i in 1..25) {
                if (!AgentState.autoReels.value) break
                CursorController.moveAndPulse(w / 2, (h * 0.72).toInt(), "REEL #$i")
                delay(140)
                CursorController.moveAndPulse(w / 2, (h * 0.24).toInt(), "SWIPE")
                if (RootController.isGranted()) RootController.swipe(w / 2, (h * 0.78).toInt(), w / 2, (h * 0.24).toInt(), 280)
                else a?.swipe(w * 0.5f, h * 0.78f, w * 0.5f, h * 0.24f, 280)
                updateNotif("Auto Reels #$i")
                delay(4800L)
            }
            AgentState.autoReels.value = false
        }
    }

    private fun isPhoneControlIntent(text: String): Boolean {
        val t = text.lowercase()
        return listOf(
            "open ", "khol", "uninstall", "hotspot", "wifi", "bluetooth", "torch", "flash",
            "volume", "battery", "scroll", "reels", "click ", "tap ", "press ", "dabao",
            "back", "home", "recents", "notification", "camera", "reply", "screen"
        ).any { t.contains(it) }
    }

    private fun handleCommand(goal: String, forceVision: Boolean) {
        val att = AgentState.pendingAttachment.value
        if (att != null) AgentState.pendingAttachment.value = null

        // Instant local device actions (torch, battery, time, volume, reels, app open)
        if (att == null && !forceVision) {
            val quick = OfflineBrain.tryHandleOffline(applicationContext, goal, forceOffline = false)
            if (quick != null) {
                AgentState.logs.add("LOCAL: $quick")
                hybrid.memory.addUser(goal)
                hybrid.memory.addAssistant(quick)
                if (hybrid.mode.value == AssistantMode.ONLINE_LIVE) {
                    hybrid.sendText("Confirm in 1 short Hinglish line: $quick")
                }
                return
            }
        }

        // Pure chat / Q&A -> straight to Hybrid Voice Engine (Gemini Live 24kHz OR llama.cpp + Piper!)
        if (!forceVision && att == null && !isPhoneControlIntent(goal)) {
            hybrid.sendText(goal)
            return
        }

        // Multi-step phone control / Camera / File / Vision -> AgentLoop + speaks final result via Hybrid!
        actionJob?.cancel()
        AgentState.busy.value = true
        orb.setState(OrbState.THINKING)
        actionJob = scope.launch {
            try {
                loop.run(
                    config = BrainStorage.load(applicationContext),
                    initialGoal = goal,
                    initialAudioWav = null,
                    forceVision = forceVision,
                    attachment = att,
                    recentChat = AgentState.recentChat.toList(),
                    onHeard = { h -> AgentState.logs.add("HEARD: $h") },
                    onLog = { l -> AgentState.logs.add(l); updateNotif(l.take(90)) },
                    onConfirmRoot = { cmd ->
                        val d = CompletableDeferred<Boolean>()
                        AgentState.pendingConfirm.value = cmd to d
                        Toast.makeText(applicationContext, "Open ULTRON to Allow/Deny root!", Toast.LENGTH_LONG).show()
                        val ok = withTimeoutOrNull(45_000) { d.await() } ?: false
                        AgentState.pendingConfirm.value = null
                        ok
                    },
                    onFinishSpeak = { msg ->
                        if (msg.isNotBlank()) {
                            Toast.makeText(applicationContext, "ULTRON: $msg", Toast.LENGTH_SHORT).show()
                            if (hybrid.mode.value == AssistantMode.ONLINE_LIVE) {
                                hybrid.sendText("Say this naturally to Nitin in 1 short line: $msg")
                            } else {
                                AgentState.logs.add("ULTRON: $msg")
                            }
                        }
                    }
                )
            } finally {
                AgentState.busy.value = false
                orb.setState(OrbState.STANDBY)
            }
        }
    }

    private fun stopAllCurrent() {
        reelsJob?.cancel(); AgentState.autoReels.value = false
        offlineRecJob?.cancel(); VoiceRecorder.abort()
        actionJob?.cancel(); loop.stop()
        hybrid.bargeInInterrupt()
        CursorController.hide()
        AgentState.pendingConfirm.value?.second?.complete(false)
        AgentState.pendingConfirm.value = null
        AgentState.busy.value = false
        AgentState.recordingHd.value = false
        orb.setState(OrbState.STANDBY)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            A_EXIT -> {
                AgentState.liveMicEnabled.value = false
                stopAllCurrent()
                hybrid.stopSession()
                syncWakeLock()
                orb.hide()
                AgentState.serviceActive.value = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            A_STOP -> {
                stopAllCurrent()
                updateNotif("Stopped — Hybrid Ready")
            }
            A_REELS -> runAutoReels()
            A_ORB -> orb.show()
            A_247 -> syncWakeLock()
            A_STBY -> {
                goFg("Hybrid Ready — Tap Orb to Talk")
                orb.show()
                if (intent.getBooleanExtra("auto", false) && hasMic()) {
                    AgentState.liveMicEnabled.value = true
                    syncWakeLock()
                    hybrid.startSession()
                }
            }
            A_WAKE -> onTalkOrInterrupt()
            A_LIVE -> {
                val on = intent.getBooleanExtra("on", !AgentState.liveMicEnabled.value)
                AgentState.liveMicEnabled.value = on
                syncWakeLock()
                if (on) {
                    goFg("Hybrid Live ON")
                    orb.show()
                    hybrid.startSession()
                } else {
                    offlineRecJob?.cancel()
                    VoiceRecorder.abort()
                    hybrid.stopSession()
                    updateNotif("STANDBY — Tap TALK")
                }
            }
            A_MSG -> {
                val snd = intent.getStringExtra("snd").orEmpty()
                val txt = intent.getStringExtra("txt").orEmpty()
                val app = intent.getStringExtra("app").orEmpty()
                if (snd.isNotBlank() && !AgentState.busy.value) {
                    goFg("Message from $snd")
                    AgentState.logs.add("MSG [$app] $snd: $txt")
                    hybrid.sendText("Nitin ko batao ki $snd ka $app message aaya hai: '$txt'. Puchho ki reply bhejna hai kya.")
                }
            }
            A_GOAL -> {
                val g = intent.getStringExtra("g").orEmpty()
                if (g.isNotBlank()) {
                    goFg("Working: ${g.take(40)}")
                    orb.show()
                    handleCommand(g, forceVision = false)
                }
            }
            A_VISION -> {
                goFg("Observing screen...")
                orb.show()
                handleCommand("Look at this screen and help concisely.", forceVision = true)
            }
        }
        return START_STICKY
    }

    private fun updateNotif(t: String) {
        try { getSystemService(NotificationManager::class.java)?.notify(NID, buildNotif(t)) } catch (_: Exception) {}
    }

    private fun buildNotif(t: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val talk = PendingIntent.getService(this, 1, Intent(this, AgentForegroundService::class.java).apply { action = A_WAKE }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 2, Intent(this, AgentForegroundService::class.java).apply { action = A_STOP }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val exit = PendingIntent.getService(this, 3, Intent(this, AgentForegroundService::class.java).apply { action = A_EXIT }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CH)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("ULTRON ${AgentState.hybridMode.value.name}")
            .setContentText(t)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(0, "TALK", talk)
            .addAction(0, "STOP", stop)
            .addAction(0, "EXIT", exit)
            .build()
    }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onDestroy() {
        stopAllCurrent()
        hybrid.destroy()
        try { if (cpuWl?.isHeld == true) cpuWl?.release() } catch (_: Exception) {}
        orb.hide()
        scope.cancel()
        AgentState.serviceActive.value = false
        super.onDestroy()
    }
}