package com.ultron.agent
import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.*
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Toast
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*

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
    val voiceFxEnabled = mutableStateOf(true)
    val readMessages = mutableStateOf(true)
    val orbState = mutableStateOf(OrbState.STANDBY)
    val voiceEnabled = mutableStateOf(true)
    val rootGranted = mutableStateOf(false)
    val status = mutableStateOf("STANDBY")
    val pendingConfirm = mutableStateOf<Pair<String, CompletableDeferred<Boolean>>?>(null)
}

class AgentForegroundService : Service(), TextToSpeech.OnInitListener {
    companion object {
        private const val CH = "ultron_live_channel"; private const val NID = 707
        private const val A_STBY = "u.STBY"; private const val A_GOAL = "u.GOAL"; private const val A_VISION = "u.VIS"
        private const val A_LIVE = "u.LIVE"; private const val A_WAKE = "u.WAKE"; private const val A_247 = "u.247"
        private const val A_MSG = "u.MSG"; private const val A_STOP = "u.STOP"; private const val A_ORB = "u.ORB"
        private const val A_EXIT = "u.EXIT"; private const val A_REELS = "u.REELS"
        private val wakeRx = Regex("""\b(hey\s+|ok\s+|hi\s+|oye\s+|hello\s+)?(ultron|altron|altran|oltron|eltron|all\s*tron|ultra\s*on|ul\s*tron|ultra|jarvis|jar\s*vis)\b""", RegexOption.IGNORE_CASE)
        private val hindiRx = Regex("""[\u0900-\u097F]""")

        fun startStandby(c: Context, autoStartLive: Boolean = false) = ContextCompat.startForegroundService(c, Intent(c, AgentForegroundService::class.java).apply { action = A_STBY; putExtra("auto", autoStartLive) })
        fun sendGoal(c: Context, g: String) = ContextCompat.startForegroundService(c, Intent(c, AgentForegroundService::class.java).apply { action = A_GOAL; putExtra("g", g) })
        fun setLiveMic(c: Context, on: Boolean) = ContextCompat.startForegroundService(c, Intent(c, AgentForegroundService::class.java).apply { action = A_LIVE; putExtra("on", on) })
        fun wakeLive(c: Context) = ContextCompat.startForegroundService(c, Intent(c, AgentForegroundService::class.java).apply { action = A_WAKE })
        fun startAutoReels(c: Context) { c.startService(Intent(c, AgentForegroundService::class.java).apply { action = A_REELS }) }
        fun update24x7(c: Context) { c.startService(Intent(c, AgentForegroundService::class.java).apply { action = A_247 }) }
        fun refreshOrb(c: Context) { c.startService(Intent(c, AgentForegroundService::class.java).apply { action = A_ORB }) }
        fun stopTask(c: Context) { c.startService(Intent(c, AgentForegroundService::class.java).apply { action = A_STOP }) }
        fun exitService(c: Context) { c.startService(Intent(c, AgentForegroundService::class.java).apply { action = A_EXIT }) }
        fun announceIncomingMessage(c: Context, app: String, sender: String, text: String) {
            if (!AgentState.readMessages.value) return
            try { ContextCompat.startForegroundService(c, Intent(c, AgentForegroundService::class.java).apply { action = A_MSG; putExtra("app", app); putExtra("snd", sender); putExtra("txt", text) }) } catch (_: Exception) {}
        }
    }

    private val mh = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var reelsJob: Job? = null
    private lateinit var loop: AgentLoop
    private lateinit var orb: FloatingOrb
    private lateinit var vosk: VoskWakeEngine
    private lateinit var audioManager: AudioManager
    private var cpuWl: PowerManager.WakeLock? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val waiters = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    @Volatile private var lastWake = 0L
    @Volatile private var lastAutoFinish = 0L
    @Volatile private var hdRec = false
    private var speaking = false
    private var liveConvoUntil = 0L

    private val watchdog = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val mediaActive = try { audioManager.isMusicActive } catch (_: Exception) { false }
            if (AgentState.liveMicEnabled.value && !speaking && !AgentState.busy.value && !hdRec && (now - lastAutoFinish > 2200L)) {
                val wantDirect = (AgentState.directMode.value && !mediaActive) || (now < liveConvoUntil && !mediaActive)
                if (wantDirect) triggerHd(autoFollow = true, waitMs = 5500L)
                else if (!vosk.isRunning() && VoskModelManager.isReady(applicationContext)) restartVosk()
            }
            mh.postDelayed(this, 3600L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        CursorController.init(applicationContext)
        audioManager = getSystemService(AudioManager::class.java)
        loop = AgentLoop(applicationContext); tts = TextToSpeech(this, this)
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(NotificationChannel(CH, "ULTRON Live", NotificationManager.IMPORTANCE_LOW))
        AgentState.keep24x7.value = BrainStorage.loadKeep24x7(this)
        AgentState.voiceFxEnabled.value = BrainStorage.loadVoiceFx(this)
        AgentState.readMessages.value = BrainStorage.loadReadMsgs(this)
        AgentState.modelReady.value = VoskModelManager.isReady(this)

        orb = FloatingOrb(
            context = applicationContext,
            onSingleTap = { bargeInAndTalk() },
            onSendChat = { txt -> AgentState.logs.add("YOU (ORB): $txt"); handleGoal(txt, null, false) },
            onAskVision = { AgentState.logs.add("YOU (EYE): Explain screen"); handleGoal("Look closely at this screen screenshot and explain concisely.", null, true) },
            onOpenCamera = { startActivity(Intent(this, CameraCaptureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) },
            onStopTask = { cancelTask() }
        )
        vosk = VoskWakeEngine(applicationContext, { mh.post { onWake() } }, { s -> mh.post { if (wakeRx.containsMatchIn(s)) onWake() } }, { e -> mh.post { AgentState.logs.add("WAKE: $e") } })
        syncWl(); mh.postDelayed(watchdog, 3800L)
    }

    private fun runAutoReels() {
        reelsJob?.cancel()
        AgentState.autoReels.value = true
        updateUi()
        reelsJob = scope.launch {
            val a11y = PhoneAccessibilityService.instance
            val (w, h) = a11y?.screenSize() ?: (1080 to 2400)
            for (i in 1..25) {
                if (!AgentState.autoReels.value) break
                CursorController.moveAndPulse(w / 2, (h * 0.72).toInt())
                delay(150)
                CursorController.moveAndPulse(w / 2, (h * 0.25).toInt())
                if (RootController.isGranted()) RootController.swipe(w/2, (h*0.78).toInt(), w/2, (h*0.24).toInt(), 280)
                else a11y?.swipe(w * 0.5f, h * 0.78f, w * 0.5f, h * 0.24f, 280)
                updateNotif("Auto Reels #$i — Tap STOP to halt")
                delay(4800L)
            }
            AgentState.autoReels.value = false; updateUi()
        }
    }

    private fun bargeInAndTalk() {
        reelsJob?.cancel(); AgentState.autoReels.value = false
        if (speaking || AgentState.busy.value) cancelTask()
        liveConvoUntil = System.currentTimeMillis() + 45_000L
        wakeScreen(); triggerHd(false, 4800L)
    }

    @SuppressLint("WakelockTimeout")
    private fun syncWl() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        if (AgentState.keep24x7.value && AgentState.liveMicEnabled.value) {
            if (cpuWl == null) cpuWl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "UltronOS::24x7")
            if (cpuWl?.isHeld == false) try { cpuWl?.acquire() } catch (_: Exception) {}
        } else try { if (cpuWl?.isHeld == true) cpuWl?.release() } catch (_: Exception) {}
    }

    @Suppress("DEPRECATION")
    private fun wakeScreen() {
        try { val pm = getSystemService(PowerManager::class.java) ?: return; if (!pm.isInteractive) pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "UltronOS::Scr").acquire(6000L) } catch (_: Exception) {}
    }

    private fun selectBestVoice(preferHindi: Boolean) {
        try {
            val lang = if (preferHindi) "hi" else "en"
            val m = tts?.voices?.firstOrNull { v -> v.locale.language == lang && (v.name.contains("male", true) || v.name.contains("hia", true) || v.name.contains("hid", true) || v.name.contains("end", true) || v.name.contains("ene", true) || v.name.contains("tpd", true)) }
            if (m != null) tts?.voice = m else tts?.language = Locale(lang, "IN")
        } catch (_: Exception) {}
    }

    override fun onInit(st: Int) {
        if (st == TextToSpeech.SUCCESS) {
            selectBestVoice(false)
            tts?.setPitch(0.84f); tts?.setSpeechRate(1.0f)
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) = Unit
                override fun onDone(id: String?) { id?.let { waiters.remove(it)?.complete(true) } }
                @Deprecated("Deprecated") override fun onError(id: String?) { id?.let { waiters.remove(it)?.complete(false) } }
            }); ttsReady = true
        }
    }

    private fun hasMic() = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private fun setOrb(s: OrbState) { AgentState.orbState.value = s; orb.setState(s) }
    private fun updateUi() {
        val inConvo = System.currentTimeMillis() < liveConvoUntil
        setOrb(when { speaking -> OrbState.SPEAKING; hdRec || inConvo -> OrbState.LISTENING; AgentState.busy.value || AgentState.autoReels.value -> OrbState.THINKING; else -> OrbState.STANDBY })
        AgentState.status.value = when {
            AgentState.downloadingModel.value -> "DOWNLOAD"
            AgentState.autoReels.value -> "REELS ON"
            speaking -> "SPEAKING"
            hdRec -> "HEARING"
            AgentState.busy.value -> "ACTING"
            AgentState.directMode.value && AgentState.liveMicEnabled.value -> "DIRECT"
            inConvo -> "CONVO"
            AgentState.liveMicEnabled.value -> "WAKE ON"
            else -> "STANDBY"
        }
    }

    private fun goFg(txt: String) {
        val n = buildNotif(txt)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) startForeground(NID, n, if (hasMic()) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NID, n)
        AgentState.serviceActive.value = true
    }

    private fun onWake() {
        val now = System.currentTimeMillis()
        if (hdRec || speaking || AgentState.busy.value || now - lastWake < 2600L) return
        lastWake = now; liveConvoUntil = now + 45_000L
        reelsJob?.cancel(); AgentState.autoReels.value = false
        wakeScreen(); AgentState.logs.add("WAKE: 'Ultron' detected!"); triggerHd(false, 4800L)
    }

    private fun triggerHd(autoFollow: Boolean, waitMs: Long = 4800L) {
        if (hdRec || AgentState.busy.value || speaking || !hasMic()) return
        hdRec = true; AgentState.recordingHd.value = true; vosk.stop(); updateUi(); goFg("Listening..."); orb.show()
        scope.launch {
            try {
                if (!autoFollow) UltronVoiceFX.playWakeChime()
                val wav = VoiceRecorder.recordCommandWav(maxWaitForSpeechMs = waitMs, silenceStopMs = 1200L, maxRecordMs = 10_000L)
                hdRec = false; AgentState.recordingHd.value = false
                if (wav == null) { restartVosk(); return@launch }
                val cfg = BrainStorage.load(applicationContext)
                if (!OfflineBrain.isOnline(applicationContext)) {
                    AgentState.logs.add("OFFLINE: Voice needs internet or type command.")
                    restartVosk(); return@launch
                }
                if (cfg.provider == "GEMINI") handleGoal("", wav, false)
                else {
                    AgentState.status.value = "TRANSCRIBE"; setOrb(OrbState.THINKING)
                    val heard = try { BrainClient.transcribeGroqWhisper(cfg, wav) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { AgentState.logs.add("STT ERR: ${e.message}"); restartVosk(); return@launch }
                    if (heard.isBlank()) { restartVosk(); return@launch }
                    AgentState.logs.add("HEARD: $heard"); handleGoal(heard, null, false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                restartVosk()
            } finally {
                hdRec = false; AgentState.recordingHd.value = false
            }
        }
    }

    private fun restartVosk() {
        updateUi(); syncWl()
        if (!AgentState.liveMicEnabled.value || speaking || AgentState.busy.value || hdRec || !hasMic()) return
        val mediaActive = try { audioManager.isMusicActive } catch (_: Exception) { false }
        if ((AgentState.directMode.value || System.currentTimeMillis() < liveConvoUntil) && !mediaActive) return
        if (!VoskModelManager.isReady(this)) return
        scope.launch { if (vosk.start()) { updateUi(); updateNotif(if (mediaActive) "MEDIA ON — Say 'Ultron'" else "WAKE ON — Say 'Ultron'") } }
    }

    private fun enableWake() {
        if (!hasMic() || AgentState.downloadingModel.value) return
        goFg("Starting voice..."); orb.show()
        scope.launch {
            if (!AgentState.directMode.value && !VoskModelManager.isReady(applicationContext)) {
                AgentState.downloadingModel.value = true; updateUi()
                val r = VoskModelManager.downloadAndExtract(applicationContext) { m -> mh.post { AgentState.logs.add(m); updateNotif(m) } }
                AgentState.downloadingModel.value = false
                if (r.isFailure) { AgentState.liveMicEnabled.value = false; AgentState.logs.add("ERR: ${r.exceptionOrNull()?.message}"); updateUi(); return@launch }
                AgentState.modelReady.value = true
            }
            AgentState.liveMicEnabled.value = true; syncWl()
            if (AgentState.directMode.value) { updateUi(); speak("Direct mode on. Bolo.") }
            else if (vosk.start()) { updateUi(); speak("Ultron online.") }
            else { AgentState.liveMicEnabled.value = false; syncWl(); updateUi() }
        }
    }

    private fun speak(txt: String, keepConvo: Boolean = false) {
        if (!AgentState.voiceEnabled.value || !ttsReady || txt.isBlank()) {
            if (keepConvo) liveConvoUntil = System.currentTimeMillis() + 45_000L; restartVosk(); return
        }
        scope.launch {
            speaking = true; vosk.stop(); updateUi()
            try {
                val clean = txt.take(380); val id = "u_${System.currentTimeMillis()}"
                selectBestVoice(hindiRx.containsMatchIn(clean))
                tts?.setSpeechRate(1.0f)
                if (AgentState.voiceFxEnabled.value) {
                    val f = File(cacheDir, "u_tmp.wav"); if (f.exists()) f.delete()
                    val d = CompletableDeferred<Boolean>(); waiters[id] = d
                    val ok = if (tts?.synthesizeToFile(clean, null, f, id) == TextToSpeech.SUCCESS) withTimeoutOrNull(8500L) { d.await() } == true else false
                    waiters.remove(id)
                    if (ok && UltronVoiceFX.playWithUltronFx(f)) { f.delete(); return@launch }
                }
                val d = CompletableDeferred<Boolean>(); waiters[id] = d
                tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, id)
                withTimeoutOrNull(12000L) { d.await() }; waiters.remove(id)
            } finally {
                speaking = false
                if (keepConvo) liveConvoUntil = System.currentTimeMillis() + 45_000L
                updateUi()
                val mediaActive = try { audioManager.isMusicActive } catch (_: Exception) { false }
                if (!mediaActive && (AgentState.directMode.value || System.currentTimeMillis() < liveConvoUntil) && AgentState.liveMicEnabled.value && !AgentState.busy.value) {
                    delay(400); triggerHd(autoFollow = true, waitMs = 6000L)
                } else restartVosk()
            }
        }
    }

    private fun handleGoal(goal: String, wav: ByteArray?, forceVision: Boolean) {
        vosk.stop(); job?.cancel(); AgentState.busy.value = true; updateUi(); updateNotif("Thinking...")
        val att = AgentState.pendingAttachment.value; if (att != null) AgentState.pendingAttachment.value = null
        job = scope.launch {
            var heard = goal; var reply = ""; var spoke = false
            try {
                reply = loop.run(BrainStorage.load(applicationContext), goal, wav, forceVision, att, AgentState.recentChat.toList(),
                    { h -> heard = h; AgentState.logs.add("HEARD: $h") },
                    { l -> AgentState.logs.add(l); updateNotif(l.take(90)) },
                    { cmd ->
                        val d = CompletableDeferred<Boolean>(); AgentState.pendingConfirm.value = cmd to d
                        Toast.makeText(applicationContext, "Open ULTRON to Allow/Deny root!", Toast.LENGTH_LONG).show()
                        val ok = withTimeoutOrNull(45000) { d.await() } ?: false; AgentState.pendingConfirm.value = null; ok
                    },
                    { m ->
                        if (m.isNotBlank()) {
                            spoke = true; Toast.makeText(applicationContext, "ULTRON: $m", Toast.LENGTH_SHORT).show()
                            val mediaActive = try { audioManager.isMusicActive } catch (_: Exception) { false }
                            speak(m, keepConvo = !mediaActive && AgentState.liveMicEnabled.value && (AgentState.directMode.value || System.currentTimeMillis() < liveConvoUntil))
                        }
                    })
                if (heard.isNotBlank() && reply.isNotBlank()) {
                    AgentState.recentChat.add(ChatTurn(true, heard)); AgentState.recentChat.add(ChatTurn(false, reply))
                    while (AgentState.recentChat.size > 12) AgentState.recentChat.removeAt(0)
                }
            } finally { lastAutoFinish = System.currentTimeMillis(); AgentState.busy.value = false; updateUi(); if (!spoke && !speaking) restartVosk() }
        }
    }

    private fun cancelTask() {
        reelsJob?.cancel(); AgentState.autoReels.value = false
        VoiceRecorder.abort(); UltronVoiceFX.stopPlayback(); CursorController.hide(); loop.stop(); job?.cancel()
        AgentState.pendingConfirm.value?.second?.complete(false); AgentState.pendingConfirm.value = null
        AgentState.busy.value = false; hdRec = false; AgentState.recordingHd.value = false
        tts?.stop(); waiters.values.forEach { it.complete(false) }; waiters.clear(); speaking = false; restartVosk()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            A_EXIT -> { AgentState.liveMicEnabled.value = false; liveConvoUntil = 0L; cancelTask(); vosk.stop(); syncWl(); orb.hide(); AgentState.serviceActive.value = false; AgentState.status.value = "OFF"; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
            A_STOP -> { liveConvoUntil = 0L; cancelTask(); updateNotif("Stopped — Active") }
            A_REELS -> runAutoReels()
            A_ORB -> orb.show()
            A_247 -> syncWl()
            A_STBY -> { goFg("Say 'Ultron' • 2x Tap Orb = Chat"); orb.show(); updateUi(); if (intent.getBooleanExtra("auto", false)) enableWake() }
            A_WAKE -> bargeInAndTalk()
            A_MSG -> {
                val snd = intent.getStringExtra("snd").orEmpty(); val txt = intent.getStringExtra("txt").orEmpty(); val app = intent.getStringExtra("app").orEmpty()
                if (snd.isNotBlank() && !AgentState.busy.value && !hdRec && !speaking) {
                    wakeScreen(); goFg("Msg from $snd"); orb.show(); AgentState.logs.add("MSG [$app] $snd: $txt")
                    speak("Sun, $snd ka $app message aaya hai: ${txt.take(80)}. Reply karoon?", false)
                }
            }
            A_LIVE -> if (intent.getBooleanExtra("on", !AgentState.liveMicEnabled.value)) enableWake() else { AgentState.liveMicEnabled.value = false; liveConvoUntil = 0L; VoiceRecorder.abort(); vosk.stop(); syncWl(); updateUi() }
            A_GOAL -> { val g = intent.getStringExtra("g").orEmpty(); if (g.isNotBlank()) { goFg("Working: $g"); orb.show(); handleGoal(g, null, false) } }
            A_VISION -> { goFg("Observing..."); orb.show(); handleGoal("Observe screen and help concisely.", null, true) }
        }
        return START_STICKY
    }

    private fun updateNotif(t: String) { getSystemService(NotificationManager::class.java)?.notify(NID, buildNotif(t)) }
    private fun buildNotif(t: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val talk = PendingIntent.getService(this, 1, Intent(this, AgentForegroundService::class.java).apply { action = A_WAKE }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 2, Intent(this, AgentForegroundService::class.java).apply { action = A_STOP }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val exit = PendingIntent.getService(this, 3, Intent(this, AgentForegroundService::class.java).apply { action = A_EXIT }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CH).setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("ULTRON — ${AgentState.status.value}").setContentText(t).setContentIntent(open).setOngoing(true)
            .addAction(0, "TALK", talk).addAction(0, "STOP", stop).addAction(0, "EXIT", exit).build()
    }
    override fun onBind(i: Intent?): IBinder? = null
    override fun onDestroy() {
        mh.removeCallbacks(watchdog); AgentState.liveMicEnabled.value = false; cancelTask(); vosk.destroy()
        try { if (cpuWl?.isHeld == true) cpuWl?.release() } catch (_: Exception) {}
        orb.hide(); scope.cancel(); AgentState.serviceActive.value = false; tts?.stop(); tts?.shutdown(); super.onDestroy()
    }
}