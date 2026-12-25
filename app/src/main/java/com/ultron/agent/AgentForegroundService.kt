package com.ultron.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.speech.tts.TextToSpeech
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
    val busy = mutableStateOf(false)
    val serviceActive = mutableStateOf(false)
    val alwaysOn = mutableStateOf(true)
    val rootGranted = mutableStateOf(false)
    val status = mutableStateOf("STANDBY")
    val pendingConfirm = mutableStateOf<Pair<String, CompletableDeferred<Boolean>>?>(null)
}

class AgentForegroundService : Service(), TextToSpeech.OnInitListener {

    companion object {
        private const val CHANNEL_ID = "ultron_agent_channel"
        private const val NOTIF_ID = 707
        private const val ACTION_START = "com.ultron.agent.START"
        private const val ACTION_STANDBY = "com.ultron.agent.STANDBY"
        private const val ACTION_STOP = "com.ultron.agent.STOP"
        private const val ACTION_EXIT = "com.ultron.agent.EXIT"
        private const val EXTRA_GOAL = "goal"
        private const val EXTRA_VOICE = "voice"

        fun startStandby(context: Context) {
            val intent = Intent(context, AgentForegroundService::class.java).apply {
                action = ACTION_STANDBY
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun startGoal(context: Context, goal: String, voiceEnabled: Boolean) {
            val intent = Intent(context, AgentForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_GOAL, goal)
                putExtra(EXTRA_VOICE, voiceEnabled)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopTask(context: Context) {
            val intent = Intent(context, AgentForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun exitService(context: Context) {
            val intent = Intent(context, AgentForegroundService::class.java).apply {
                action = ACTION_EXIT
            }
            context.startService(intent)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private lateinit var loop: AgentLoop
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    override fun onCreate() {
        super.onCreate()
        loop = AgentLoop(applicationContext)
        tts = TextToSpeech(this, this)
        ensureChannel()
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("en", "IN")
            tts?.setPitch(0.78f)
            tts?.setSpeechRate(0.96f)
            ttsReady = true
        }
    }

    private fun goForeground(text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        AgentState.serviceActive.value = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_EXIT -> {
                loop.stop()
                job?.cancel()
                AgentState.pendingConfirm.value?.second?.complete(false)
                AgentState.pendingConfirm.value = null
                AgentState.busy.value = false
                AgentState.serviceActive.value = false
                AgentState.status.value = "OFF"
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }

            ACTION_STOP -> {
                loop.stop()
                job?.cancel()
                AgentState.pendingConfirm.value?.second?.complete(false)
                AgentState.pendingConfirm.value = null
                AgentState.busy.value = false
                AgentState.status.value = "STANDBY"
                AgentState.logs.add("Task stopped. ULTRON still active in STANDBY.")
                updateNotification("STANDBY — Tap ASK for next command")
            }

            ACTION_STANDBY -> {
                goForeground("STANDBY — Tap ASK for next command")
                AgentState.status.value = "STANDBY"
            }

            ACTION_START -> {
                val goal = intent.getStringExtra(EXTRA_GOAL).orEmpty()
                val voice = intent.getBooleanExtra(EXTRA_VOICE, true)
                goForeground("Working: $goal")

                job?.cancel()
                AgentState.busy.value = true
                AgentState.status.value = "ACTING"

                job = scope.launch {
                    val config = BrainStorage.load(applicationContext)
                    try {
                        loop.run(
                            config = config,
                            goal = goal,
                            onLog = { line ->
                                AgentState.logs.add(line)
                                AgentState.status.value = line.take(36)
                                updateNotification(line.take(90))
                            },
                            onConfirmRoot = { cmd ->
                                val def = CompletableDeferred<Boolean>()
                                AgentState.pendingConfirm.value = cmd to def
                                Toast.makeText(
                                    applicationContext,
                                    "Open ULTRON to Allow/Deny root command!",
                                    Toast.LENGTH_LONG
                                ).show()
                                updateNotification("APPROVAL NEEDED: Tap notification")
                                val approved = withTimeoutOrNull(45_000) { def.await() } ?: false
                                AgentState.pendingConfirm.value = null
                                approved
                            },
                            onFinishSpeak = { msg ->
                                Toast.makeText(applicationContext, "ULTRON: $msg", Toast.LENGTH_LONG).show()
                                if (voice && ttsReady) {
                                    tts?.speak(msg.take(350), TextToSpeech.QUEUE_FLUSH, null, "ultron_svc")
                                }
                            }
                        )
                    } finally {
                        AgentState.busy.value = false
                        if (AgentState.alwaysOn.value) {
                            // STAY ACTIVE in STANDBY for the next command!
                            AgentState.status.value = "STANDBY"
                            updateNotification("STANDBY — Ready. Tap ASK for next task")
                        } else {
                            AgentState.serviceActive.value = false
                            AgentState.status.value = "OFF"
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        }
                    }
                }
            }
        }
        return START_STICKY
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "ULTRON Always-On Agent",
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(ch)
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val askMic = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_AUTO_MIC, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, AgentForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val exitIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, AgentForegroundService::class.java).apply { action = ACTION_EXIT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("ULTRON OS — ${AgentState.status.value}")
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .addAction(0, "ASK", askMic)
            .addAction(0, "STOP", stopIntent)
            .addAction(0, "EXIT", exitIntent)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        loop.stop()
        scope.cancel()
        AgentState.serviceActive.value = false
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}