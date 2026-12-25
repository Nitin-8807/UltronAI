package com.ultron.agent

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val ctrlEnabled = mutableStateOf(false)
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var agentLoop: AgentLoop

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)
        agentLoop = AgentLoop(applicationContext)

        val memInfo = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java)?.getMemoryInfo(memInfo)
        val ramGb = (memInfo.totalMem / (1024.0 * 1024.0 * 1024.0)).let { "%.1f".format(it) }
        val deviceInfo = "${Build.MANUFACTURER.uppercase()} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} | ${ramGb}GB"

        setContent {
            UltronLevel3Screen(
                deviceInfo = deviceInfo,
                ctrlEnabled = ctrlEnabled.value,
                openA11ySettings = {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                },
                appScope = appScope,
                agentLoop = agentLoop,
                speak = { text -> speakOut(text) },
                stopSpeak = { tts?.stop() },
                showToast = { msg ->
                    Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
                }
            )
        }
    }

    override fun onResume() {
        super.onResume()
        ctrlEnabled.value = PhoneAccessibilityService.instance != null
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("en", "IN")
            tts?.setPitch(0.78f)
            tts?.setSpeechRate(0.96f)
            ttsReady = true
        }
    }

    private fun speakOut(text: String) {
        if (ttsReady && text.isNotBlank()) {
            tts?.speak(text.take(400), TextToSpeech.QUEUE_FLUSH, null, "ultron_utt")
        }
    }

    override fun onDestroy() {
        agentLoop.stop()
        appScope.cancel()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UltronLevel3Screen(
    deviceInfo: String,
    ctrlEnabled: Boolean,
    openA11ySettings: () -> Unit,
    appScope: CoroutineScope,
    agentLoop: AgentLoop,
    speak: (String) -> Unit,
    stopSpeak: () -> Unit,
    showToast: (String) -> Unit
) {
    val context = LocalContext.current
    val listState = rememberLazyListState()

    var config by remember { mutableStateOf(BrainStorage.load(context)) }
    var showSettings by remember { mutableStateOf(false) }
    var voiceEnabled by remember { mutableStateOf(true) }
    var agentMode by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }

    val history = remember { mutableStateListOf<ChatTurn>() }
    val logs = remember {
        mutableStateListOf(
            "ULTRON OS v0.3 — HUMAN CONTROL READY",
            "Device: $deviceInfo",
            if (config.apiKey.isBlank()) "1) Tap SET KEY to add Gemini/Groq key."
            else "Brain Ready: ${config.provider} (${config.model})",
            "2) Tap CTRL pill to turn ON Screen Control."
        )
    }

    fun submitGoal(rawText: String) {
        val msg = rawText.trim()
        if (msg.isBlank() || busy) return
        input = ""
        logs.add("YOU: $msg")
        busy = true

        if (agentMode) {
            appScope.launch {
                try {
                    agentLoop.run(
                        config = config,
                        goal = msg,
                        onLog = { line -> logs.add(line) },
                        onFinishSpeak = { reply ->
                            showToast("ULTRON: $reply")
                            if (voiceEnabled) speak(reply)
                        }
                    )
                } finally {
                    busy = false
                }
            }
        } else {
            appScope.launch {
                try {
                    val reply = BrainClient.askChat(config, history.toList(), msg)
                    history.add(ChatTurn(true, msg))
                    history.add(ChatTurn(false, reply))
                    logs.add("ULTRON: $reply")
                    if (voiceEnabled) speak(reply)
                } catch (e: Exception) {
                    logs.add("ERROR: ${e.message ?: "Network error"}")
                } finally {
                    busy = false
                }
            }
        }
    }

    val speechLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
            if (!spoken.isNullOrBlank()) submitGoal(spoken)
        }
    }

    fun launchSpeech() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Command ULTRON...")
        }
        try {
            speechLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            logs.add("ERROR: Google Speech Service not found on this phone.")
        }
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) launchSpeech()
        else logs.add("ERROR: Microphone permission denied.")
    }

    LaunchedEffect(logs.size) {
        if (logs.isNotEmpty()) listState.animateScrollToItem(logs.lastIndex)
    }

    val infinite = rememberInfiniteTransition(label = "core")
    val pulse by infinite.animateFloat(
        initialValue = 0.78f,
        targetValue = 1.12f,
        animationSpec = infiniteRepeatable(tween(if (busy) 420 else 1500), RepeatMode.Reverse),
        label = "pulse"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF07090D))
            .padding(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(10.dp))
        Text(
            text = "U L T R O N  O S",
            color = if (busy) Color(0xFF00E5FF) else Color(0xFFFF3B30),
            fontSize = 21.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 6.sp
        )
        Text(text = deviceInfo, color = Color(0xFF8B949E), fontSize = 10.sp)

        Spacer(Modifier.height(8.dp))

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            AssistChip(
                onClick = { showSettings = true },
                label = {
                    Text(
                        if (config.apiKey.isBlank()) "SET KEY" else config.provider,
                        color = if (config.apiKey.isBlank()) Color(0xFFFFCC00) else Color(0xFF00E5FF),
                        fontSize = 11.sp
                    )
                }
            )
            AssistChip(
                onClick = openA11ySettings,
                label = {
                    Text(
                        if (ctrlEnabled) "CTRL: ON" else "ENABLE CTRL",
                        color = if (ctrlEnabled) Color(0xFF4ADE80) else Color(0xFFFFCC00),
                        fontSize = 11.sp
                    )
                }
            )
            AssistChip(
                onClick = { agentMode = !agentMode },
                label = {
                    Text(
                        if (agentMode) "MODE: AGENT" else "MODE: CHAT",
                        color = if (agentMode) Color(0xFFFF9500) else Color(0xFF00E5FF),
                        fontSize = 11.sp
                    )
                }
            )
            AssistChip(
                onClick = {
                    voiceEnabled = !voiceEnabled
                    if (!voiceEnabled) stopSpeak()
                },
                label = {
                    Text(
                        if (voiceEnabled) "VOICE" else "MUTE",
                        color = if (voiceEnabled) Color(0xFF4ADE80) else Color(0xFF888888),
                        fontSize = 11.sp
                    )
                }
            )
            AssistChip(
                onClick = {
                    history.clear()
                    logs.clear()
                    logs.add("Log cleared. Ready.")
                },
                label = { Text("CLR", color = Color(0xFFFF6B6B), fontSize = 11.sp) }
            )
        }

        // Core Orb
        Box(modifier = Modifier.size(132.dp), contentAlignment = Alignment.Center) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val glow = if (busy) Color(0xAA00E5FF) else Color(0xAAFF2D20)
                val fade = if (busy) Color(0x2200E5FF) else Color(0x22FF2D20)
                drawCircle(
                    brush = Brush.radialGradient(listOf(glow, fade, Color.Transparent)),
                    radius = (size.minDimension / 2f) * pulse
                )
                drawCircle(
                    color = if (busy) Color(0xFF00E5FF) else Color(0xFFFF3B30),
                    radius = size.minDimension * 0.30f,
                    style = Stroke(width = 4.5f)
                )
                drawCircle(
                    color = if (busy) Color(0xFFFF3B30) else Color(0xFF00E5FF),
                    radius = size.minDimension * 0.16f * pulse,
                    style = Stroke(width = 3f)
                )
            }
            if (busy) {
                Text(if (agentMode) "ACTING" else "THINKING", color = Color.White, fontSize = 9.sp, letterSpacing = 1.5.sp)
            }
        }

        // Feed
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color(0xFF0D1117), RoundedCornerShape(12.dp))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            items(logs) { line ->
                val color = when {
                    line.startsWith("YOU:") -> Color(0xFF00E5FF)
                    line.startsWith("DONE:") || line.startsWith("ULTRON:") -> Color(0xFFFFD166)
                    line.startsWith("ERROR:") || line.startsWith("STOPPED") -> Color(0xFFFF5252)
                    line.startsWith("ASK USER:") -> Color(0xFFFF9500)
                    line.startsWith("  ↳") -> Color(0xFF4ADE80)
                    else -> Color(0xFFA0AAB8)
                }
                Text(
                    text = line,
                    color = color,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp
                )
            }
        }

        Spacer(Modifier.height(8.dp))

        // Command Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                placeholder = {
                    Text(if (agentMode) "Ex: Open YouTube & search lo-fi" else "Ask ULTRON...", fontSize = 12.sp)
                },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color.White,
                    focusedBorderColor = Color(0xFFFF3B30),
                    unfocusedBorderColor = Color(0xFF333A45)
                )
            )
            FilledTonalButton(
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 14.dp),
                onClick = {
                    val granted = ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                    if (granted) launchSpeech()
                    else micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            ) {
                Text("MIC", fontSize = 11.sp)
            }
            Button(
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (busy) Color(0xFFB71C1C) else Color(0xFFFF3B30)
                ),
                onClick = {
                    if (busy) {
                        agentLoop.stop()
                        busy = false
                    } else {
                        submitGoal(input)
                    }
                }
            ) {
                Text(if (busy) "STOP" else "GO", fontSize = 11.sp)
            }
        }
    }

    if (showSettings) {
        SettingsDialog(
            current = config,
            onDismiss = { showSettings = false },
            onSave = { updated ->
                config = updated
                BrainStorage.save(context, updated)
                showSettings = false
                logs.add("Saved: ${updated.provider} (${updated.model})")
            }
        )
    }
}

@Composable
fun SettingsDialog(
    current: BrainConfig,
    onDismiss: () -> Unit,
    onSave: (BrainConfig) -> Unit
) {
    var provider by remember { mutableStateOf(current.provider) }
    var apiKey by remember { mutableStateOf(current.apiKey) }
    var model by remember { mutableStateOf(current.model) }
    var endpoint by remember { mutableStateOf(current.openAiEndpoint) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("ULTRON Brain Settings") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = provider == "GEMINI",
                        onClick = {
                            provider = "GEMINI"
                            model = "gemini-3.5-flash-lite"
                        },
                        label = { Text("GEMINI") }
                    )
                    FilterChip(
                        selected = provider == "GROQ",
                        onClick = {
                            provider = "GROQ"
                            model = "llama-3.3-70b-versatile"
                        },
                        label = { Text("GROQ") }
                    )
                }
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("API Key") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text("Model ID") },
                    singleLine = true
                )
                if (provider != "GEMINI") {
                    OutlinedTextField(
                        value = endpoint,
                        onValueChange = { endpoint = it },
                        label = { Text("Endpoint URL") },
                        singleLine = true
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onSave(BrainConfig(provider, apiKey, model, endpoint))
            }) { Text("SAVE") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("CANCEL") }
        }
    )
}