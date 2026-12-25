package com.ultron.agent
import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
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
    val recordingHd = mutableStateOf(false)
    val downloadingModel = mutableStateOf(false)
    val modelReady = mutableStateOf(false)
    val serviceActive = mutableStateOf(false)
    val liveMicEnabled = mutableStateOf(false)
    val directMode = mutableStateOf(false) // true = NO wake word needed!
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
        private const val A_STBY = "u.STBY"; private const val A_GOAL = "u.GOAL"; private const val A_LIVE = "u.LIVE"
        private const val A_WAKE = "u.WAKE"; private const val A_247 = "u.247"; private const val A_MSG = "u.MSG"
        private const val A_STOP = "u.STOP"; private const val A_ORB = "u.ORB"; private const val A_EXIT = "u.EXIT"
        private val wakeRx = Regex("""\b(hey\s+|ok\s+|hi\s+|oye\s+|hello\s+)?(ultron|altron|altran|oltron|eltron|all\s*tron|ultra\s*on|ul\s*tron|ultra|jarvis|jar\s*vis)\b""", RegexOption.IGNORE_CASE)

        fun startStandby(c: Context, autoStartLive: Boolean = false) = ContextCompat.startForegroundService(c, Intent(c, AgentForegroundService::class.java).apply { action = A_STBY; putExtra("auto", autoStartLive) })
        fun sendGoal(c: Context, g: String) = ContextCompat.startForegroundService(c, Intent(c, AgentForegroundService::class.java).apply { action = A_GOAL; putExtra("g", g) })
        fun setLiveMic(c: Context, on: Boolean) = ContextCompat.startForegroundService(c, Intent(c, AgentForegroundService::class.java).apply { action = A_LIVE; putExtra("on", on) })
        fun wakeLive(c: Context) = ContextCompat.startForegroundService(c, Intent(c, AgentForegroundService::class.java).apply { action = A_WAKE })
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
    private lateinit var loop: AgentLoop
    private lateinit var orb: FloatingOrb
    private lateinit var vosk: VoskWakeEngine
    private var cpuWl: PowerManager.WakeLock? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val waiters = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    @Volatile private var lastWake = 0L
    @Volatile private var hdRec = false
    private var speaking = false
    private var liveConvoUntil = 0L

    // Auto-watchdog keeps wake/direct listening alive reliably!
    private val watchdog = object : Runnable {
        override fun run() {
            if (AgentState.liveMicEnabled.value && !speaking && !AgentState.busy.value && !hdRec) {
                if (AgentState.directMode.value || System.currentTimeMillis() < liveConvoUntil) {
                    triggerHd(autoFollow = true, waitMs = 6000L)
                } else if (!vosk.isRunning() && VoskModelManager.isReady(applicationContext)) {
                    restartVosk()
                }
            }
            mh.postDelayed(this, 3500L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        loop = AgentLoop(applicationContext); tts = TextToSpeech(this, this)
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(NotificationChannel(CH, "ULTRON Live", NotificationManager.IMPORTANCE_LOW))
        AgentState.keep24x7.value = BrainStorage.loadKeep24x7(this)
        AgentState.voiceFxEnabled.value = BrainStorage.loadVoiceFx(this)
        AgentState.readMessages.value = BrainStorage.loadReadMsgs(this)
        AgentState.modelReady.value = VoskModelManager.isReady(this)
        orb = FloatingOrb(applicationContext, { triggerHd(false, 4500L) }, { cancelTask() })
        vosk = VoskWakeEngine(applicationContext, { mh.post { onWake() } }, { s -> mh.post { if (wakeRx.containsMatchIn(s)) onWake() } }, { e -> mh.post { AgentState.logs.add("WAKE: $e") } })
        syncWl()
        mh.postDelayed(watchdog, 4000L)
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

    override fun onInit(st: Int) {
        if (st == TextToSpeech.SUCCESS) {
            tts?.language = Locale("en", "IN")
            try { tts?.voices?.firstOrNull { v -> v.locale.language == "en" && (v.name.contains("end", true) || v.name.contains("ene", true) || v.name.contains("male", true) || v.name.contains("tpd", true)) }?.let { tts?.voice = it } } catch (_: Exception) {}
            tts?.setPitch(0.76f); tts?.setSpeechRate(1.02f)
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
        setOrb(when { speaking -> OrbState.SPEAKING; hdRec || inConvo -> OrbState.LISTENING; AgentState.busy.value -> OrbState.THINKING; else -> OrbState.STANDBY })
        AgentState.status.value = when {
            AgentState.downloadingModel.value -> "DOWNLOAD"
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NID, n, if (hasMic()) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else startForeground(NID, n)
        AgentState.serviceActive.value = true
    }

    private fun onWake() {
        val now = System.currentTimeMillis()
        if (hdRec || speaking || AgentState.busy.value || now - lastWake < 2200L) return
        lastWake = now; liveConvoUntil = now + 45_000L
        wakeScreen(); AgentState.logs.add("WAKE: 'Ultron' detected!"); triggerHd(false, 4500L)
    }

    private fun triggerHd(autoFollow: Boolean, waitMs: Long = 4500L) {
        if (hdRec || AgentState.busy.value || speaking || !hasMic()) return
        hdRec = true; AgentState.recordingHd.value = true; vosk.stop(); updateUi(); goFg("Listening HD..."); orb.show()
        scope.launch {
            try {
                if (!autoFollow) UltronVoiceFX.playWakeChime()
                val wav = VoiceRecorder.recordCommandWav(maxWaitForSpeechMs = waitMs, silenceStopMs = 1250L, maxRecordMs = 10_500L)
                hdRec = false; AgentState.recordingHd.value = false
                if (wav == null) { restartVosk(); return@launch }
                val cfg = BrainStorage.load(applicationContext)
                if (cfg.provider == "GEMINI") handleGoal("", wav)
                else {
                    AgentState.status.value = "TRANSCRIBE"; setOrb(OrbState.THINKING)
                    val heard = try { BrainClient.transcribeGroqWhisper(cfg, wav) } catch (e: Exception) { AgentState.logs.add("STT ERR: ${e.message}"); restartVosk(); return@launch }
                    if (heard.isBlank()) { restartVosk(); return@launch }
                    AgentState.logs.add("HEARD: $heard"); handleGoal(heard, null)
                }
            } catch (e: Exception) { hdRec = false; AgentState.recordingHd.value = false; AgentState.logs.add("REC ERR: ${e.message}"); restartVosk() }
        }
    }

    private fun restartVosk() {
        updateUi(); syncWl()
        if (!AgentState.liveMicEnabled.value || speaking || AgentState.busy.value || hdRec || !hasMic()) return
        if (AgentState.directMode.value || System.currentTimeMillis() < liveConvoUntil) return // Watchdog handles direct convo!
        if (!VoskModelManager.isReady(this)) return
        scope.launch { if (vosk.start()) { updateUi(); updateNotif("WAKE ON — Say 'Ultron'") } }
    }

    private fun enableWake() {
        if (!hasMic() || AgentState.downloadingModel.value) return
        goFg("Starting voice engine..."); orb.show()
        scope.launch {
            if (!AgentState.directMode.value && !VoskModelManager.isReady(applicationContext)) {
                AgentState.downloadingModel.value = true; updateUi()
                val r = VoskModelManager.downloadAndExtract(applicationContext) { m -> mh.post { AgentState.logs.add(m); updateNotif(m) } }
                AgentState.downloadingModel.value = false
                if (r.isFailure) { AgentState.liveMicEnabled.value = false; AgentState.logs.add("ERR: ${r.exceptionOrNull()?.message}"); updateUi(); return@launch }
                AgentState.modelReady.value = true
            }
            AgentState.liveMicEnabled.value = true; syncWl()
            if (AgentState.directMode.value) {
                AgentState.logs.add("DIRECT MODE ON — Bina 'Ultron' bole seedha baat karo!")
                updateUi(); speak("Direct mode on. Bolo bhai, kya scene hai?")
            } else if (vosk.start()) {
                AgentState.logs.add("WAKE MODE READY!")
                updateUi(); speak("Haan bhai, online hoon. Ultron bolke bula lena.")
            } else { AgentState.liveMicEnabled.value = false; syncWl(); updateUi() }
        }
    }

    private fun speak(txt: String, keepConvo: Boolean = false) {
        if (!AgentState.voiceEnabled.value || !ttsReady || txt.isBlank()) {
            if (keepConvo) liveConvoUntil = System.currentTimeMillis() + 45_000L
            restartVosk(); return
        }
        scope.launch {
            speaking = true; vosk.stop(); updateUi()
            try {
                val clean = txt.take(360); val id = "u_${System.currentTimeMillis()}"
                if (AgentState.voiceFxEnabled.value) {
                    val f = File(cacheDir, "u_tmp.wav"); if (f.exists()) f.delete()
                    val d = CompletableDeferred<Boolean>(); waiters[id] = d
                    val ok = if (tts?.synthesizeToFile(clean, null, f, id) == TextToSpeech.SUCCESS) withTimeoutOrNull(8000L) { d.await() } == true else false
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
                if ((AgentState.directMode.value || System.currentTimeMillis() < liveConvoUntil) && AgentState.liveMicEnabled.value && !AgentState.busy.value) {
                    delay(420); triggerHd(autoFollow = true, waitMs = 6000L)
                } else restartVosk()
            }
        }
    }

    private fun handleGoal(goal: String, wav: ByteArray?) {
        vosk.stop(); job?.cancel(); AgentState.busy.value = true; updateUi(); updateNotif("Thinking...")
        val att = AgentState.pendingAttachment.value
        if (att != null) AgentState.pendingAttachment.value = null
        job = scope.launch {
            var heard = goal; var reply = ""; var spoke = false
            try {
                reply = loop.run(BrainStorage.load(applicationContext), goal, wav, att, AgentState.recentChat.toList(),
                    { h -> heard = h; AgentState.logs.add("HEARD: $h") },
                    { l -> AgentState.logs.add(l); updateNotif(l.take(90)) },
                    { cmd ->
                        val d = CompletableDeferred<Boolean>(); AgentState.pendingConfirm.value = cmd to d
                        Toast.makeText(applicationContext, "Open ULTRON to Allow/Deny root!", Toast.LENGTH_LONG).show()
                        val ok = withTimeoutOrNull(45000) { d.await() } ?: false; AgentState.pendingConfirm.value = null; ok
                    },
                    { m ->
                        if (m.isNotBlank()) {
                            spoke = true
                            Toast.makeText(applicationContext, "ULTRON: $m", Toast.LENGTH_SHORT).show()
                            val keepWindow = AgentState.liveMicEnabled.value && (AgentState.directMode.value || System.currentTimeMillis() < liveConvoUntil)
                            speak(m, keepConvo = keepWindow)
                        }
                    })
                if (heard.isNotBlank() && reply.isNotBlank()) {
                    AgentState.recentChat.add(ChatTurn(true, heard)); AgentState.recentChat.add(ChatTurn(false, reply))
                    while (AgentState.recentChat.size > 12) AgentState.recentChat.removeAt(0)
                }
            } finally { AgentState.busy.value = false; updateUi(); if (!spoke && !speaking) restartVosk() }
        }
    }

    private fun cancelTask() {
        VoiceRecorder.abort(); UltronVoiceFX.stopPlayback(); loop.stop(); job?.cancel()
        AgentState.pendingConfirm.value?.second?.complete(false); AgentState.pendingConfirm.value = null
        AgentState.busy.value = false; hdRec = false; AgentState.recordingHd.value = false
        tts?.stop(); waiters.values.forEach { it.complete(false) }; waiters.clear(); speaking = false; restartVosk()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            A_EXIT -> { AgentState.liveMicEnabled.value = false; liveConvoUntil = 0L; VoiceRecorder.abort(); UltronVoiceFX.stopPlayback(); vosk.stop(); cancelTask(); syncWl(); orb.hide(); AgentState.serviceActive.value = false; AgentState.status.value = "OFF"; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
            A_STOP -> { liveConvoUntil = 0L; cancelTask(); updateNotif("Stopped — Active") }
            A_ORB -> orb.show()
            A_247 -> syncWl()
            A_STBY -> { goFg("Say 'Ultron' or tap Orb"); orb.show(); updateUi(); if (intent.getBooleanExtra("auto", false)) enableWake() }
            A_WAKE -> { liveConvoUntil = System.currentTimeMillis() + 45_000L; wakeScreen(); triggerHd(false, 4500L) }
            A_MSG -> {
                val snd = intent.getStringExtra("snd").orEmpty(); val txt = intent.getStringExtra("txt").orEmpty(); val app = intent.getStringExtra("app").orEmpty()
                if (snd.isNotBlank() && !AgentState.busy.value && !hdRec && !speaking) {
                    wakeScreen(); goFg("Msg from $snd"); orb.show(); AgentState.logs.add("MSG [$app] $snd: $txt")
                    // Speaks ONCE cleanly — no infinite chatter loop!
                    speak("Arre sun, $snd ka $app message aaya hai: ${txt.take(80)}. Reply bhejna hai?", keepConvo = false)
                }
            }
            A_LIVE -> if (intent.getBooleanExtra("on", !AgentState.liveMicEnabled.value)) enableWake() else { AgentState.liveMicEnabled.value = false; liveConvoUntil = 0L; VoiceRecorder.abort(); vosk.stop(); syncWl(); updateUi() }
            A_GOAL -> { val g = intent.getStringExtra("g").orEmpty(); if (g.isNotBlank()) { goFg("Working: $g"); orb.show(); handleGoal(g, null) } }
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
        mh.removeCallbacks(watchdog)
        AgentState.liveMicEnabled.value = false; VoiceRecorder.abort(); UltronVoiceFX.stopPlayback(); vosk.destroy()
        try { if (cpuWl?.isHeld == true) cpuWl?.release() } catch (_: Exception) {}
        orb.hide(); loop.stop(); scope.cancel(); AgentState.serviceActive.value = false; tts?.stop(); tts?.shutdown(); super.onDestroy()
    }
}