package com.ultron.agent

import android.Manifest
import android.app.ActivityManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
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
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val ctrlEnabled = mutableStateOf(false)
    private val overlayEnabled = mutableStateOf(false)
    private val msgEnabled = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AgentState.rootGranted.value = RootController.isGranted()
        AgentState.modelReady.value = VoskModelManager.isReady(this)

        if (intent?.action == Intent.ACTION_ASSIST) {
            AgentForegroundService.wakeLive(this)
        }

        val memInfo = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java)?.getMemoryInfo(memInfo)
        val ramGb = (memInfo.totalMem / (1024.0 * 1024.0 * 1024.0)).let { "%.1f".format(it) }
        val deviceInfo = "${Build.MANUFACTURER.uppercase()} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} | ${ramGb}GB"

        if (AgentState.logs.isEmpty()) {
            AgentState.logs.add("ULTRON OS v0.7 — SILENT OFFLINE WAKE + DIGITAL ASSISTANT")
            AgentState.logs.add("Device: $deviceInfo")
            AgentState.logs.add("1) Tap ASSIST -> pick ULTRON as Default Digital Assistant!")
            AgentState.logs.add("2) Tap LIVE -> downloads 36MB offline engine (0% beep!).")
        }

        setContent {
            UltronLevel7Screen(
                deviceInfo = deviceInfo,
                ctrlEnabled = ctrlEnabled.value,
                overlayEnabled = overlayEnabled.value,
                msgEnabled = msgEnabled.value,
                openAssistSettings = {
                    try {
                        startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
                    } catch (_: Exception) {
                        try {
                            startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
                        } catch (_: Exception) {
                            startActivity(Intent(Settings.ACTION_SETTINGS))
                        }
                    }
                },
                openA11ySettings = {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                },
                openNotifListenerSettings = {
                    try {
                        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    } catch (_: Exception) {
                        startActivity(Intent(Settings.ACTION_SETTINGS))
                    }
                },
                openOverlaySettings = {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    try { startActivity(intent) } catch (_: Exception) {
                        startActivity(Intent(Settings.ACTION_SETTINGS))
                    }
                },
                openBatterySettings = {
                    try {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } catch (_: Exception) {
                        startActivity(Intent(Settings.ACTION_SETTINGS))
                    }
                }
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == Intent.ACTION_ASSIST) {
            AgentForegroundService.wakeLive(this)
        }
    }

    private fun isNotifListenerOn(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        return flat.contains(packageName)
    }

    override fun onResume() {
        super.onResume()
        ctrlEnabled.value = PhoneAccessibilityService.instance != null
        overlayEnabled.value = Settings.canDrawOverlays(this)
        msgEnabled.value = isNotifListenerOn()
        AgentState.rootGranted.value = RootController.isGranted()
        AgentState.modelReady.value = VoskModelManager.isReady(this)
        if (overlayEnabled.value && AgentState.serviceActive.value) {
            AgentForegroundService.refreshOrb(this)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UltronLevel7Screen(
    deviceInfo: String,
    ctrlEnabled: Boolean,
    overlayEnabled: Boolean,
    msgEnabled: Boolean,
    openAssistSettings: () -> Unit,
    openA11ySettings: () -> Unit,
    openNotifListenerSettings: () -> Unit,
    openOverlaySettings: () -> Unit,
    openBatterySettings: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    var config by remember { mutableStateOf(BrainStorage.load(context)) }
    var showSettings by remember { mutableStateOf(false) }
    var showMemory by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }

    val logs = AgentState.logs
    val busy = AgentState.busy.value
    val liveMic = AgentState.liveMicEnabled.value
    val downloading = AgentState.downloadingModel.value
    val orbState = AgentState.orbState.value
    val voiceEnabled = AgentState.voiceEnabled.value
    val rootGranted = AgentState.rootGranted.value
    val pendingConfirm = AgentState.pendingConfirm.value

    val notifPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { }

    val micPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) AgentForegroundService.setLiveMic(context, true)
        else logs.add("ERROR: Microphone permission needed for silent voice engine.")
    }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (!AgentState.serviceActive.value) {
            AgentForegroundService.startStandby(context)
        }
    }

    LaunchedEffect(logs.size) {
        if (logs.isNotEmpty()) listState.animateScrollToItem(logs.lastIndex)
    }

    fun toggleLive() {
        if (downloading) return
        if (liveMic) {
            AgentForegroundService.setLiveMic(context, false)
        } else {
            val granted = ContextCompat.checkSelfPermission(
                context, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) AgentForegroundService.setLiveMic(context, true)
            else micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    val coreColor = when (orbState) {
        OrbState.STANDBY -> Color(0xFFFF3B30)
        OrbState.LISTENING -> Color(0xFF00E5FF)
        OrbState.THINKING -> Color(0xFFFF9500)
        OrbState.SPEAKING -> Color(0xFF4ADE80)
    }

    val infinite = rememberInfiniteTransition(label = "core")
    val pulse by infinite.animateFloat(
        initialValue = 0.78f,
        targetValue = 1.12f,
        animationSpec = infiniteRepeatable(
            tween(
                when (orbState) {
                    OrbState.STANDBY -> 1500
                    OrbState.LISTENING -> 550
                    OrbState.THINKING -> 380
                    OrbState.SPEAKING -> 620
                }
            ),
            RepeatMode.Reverse
        ),
        label = "pulse"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF07090D))
            .padding(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(8.dp))
        Text(
            text = "U L T R O N  O S",
            color = coreColor,
            fontSize = 21.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 6.sp
        )
        Text(text = deviceInfo, color = Color(0xFF8B949E), fontSize = 10.sp)

        Spacer(Modifier.height(6.dp))

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            AssistChip(
                onClick = { showSettings = true },
                label = {
                    Text(
                        if (config.apiKey.isBlank()) "SET KEY" else config.provider,
                        color = if (config.apiKey.isBlank()) Color(0xFFFFCC00) else Color(0xFF00E5FF),
                        fontSize = 10.sp
                    )
                }
            )
            AssistChip(
                onClick = { toggleLive() },
                label = {
                    Text(
                        when {
                            downloading -> "GETTING..."
                            liveMic -> "LIVE: ON"
                            else -> "LIVE: OFF"
                        },
                        color = if (liveMic) Color(0xFF00E5FF) else Color(0xFFFFCC00),
                        fontSize = 10.sp
                    )
                }
            )
            AssistChip(
                onClick = openAssistSettings,
                label = { Text("ASSIST", color = Color(0xFFF472B6), fontSize = 10.sp) }
            )
            AssistChip(
                onClick = openNotifListenerSettings,
                label = {
                    Text(
                        if (msgEnabled) "MSG: ON" else "MSG",
                        color = if (msgEnabled) Color(0xFF4ADE80) else Color(0xFFFFCC00),
                        fontSize = 10.sp
                    )
                }
            )
            AssistChip(
                onClick = { showMemory = true },
                label = { Text("MEM", color = Color(0xFFC084FC), fontSize = 10.sp) }
            )
            AssistChip(
                onClick = openOverlaySettings,
                label = {
                    Text(
                        if (overlayEnabled) "ORB: ON" else "ORB",
                        color = if (overlayEnabled) Color(0xFF4ADE80) else Color(0xFF888888),
                        fontSize = 10.sp
                    )
                }
            )
            AssistChip(
                onClick = openA11ySettings,
                label = {
                    Text(
                        if (ctrlEnabled) "CTRL: ON" else "CTRL",
                        color = if (ctrlEnabled) Color(0xFF4ADE80) else Color(0xFFFFCC00),
                        fontSize = 10.sp
                    )
                }
            )
            AssistChip(
                onClick = {
                    scope.launch {
                        val ok = RootController.requestRoot()
                        AgentState.rootGranted.value = ok
                        Toast.makeText(
                            context,
                            if (ok) "ROOT GRANTED!" else "No root detected",
                            Toast.LENGTH_SHORT
                        ).show()
                        logs.add(if (ok) "ROOT: Granted!" else "ROOT: Not available.")
                    }
                },
                label = {
                    Text(
                        if (rootGranted) "ROOT: ON" else "ROOT",
                        color = if (rootGranted) Color(0xFFFF9500) else Color(0xFF888888),
                        fontSize = 10.sp
                    )
                }
            )
            AssistChip(
                onClick = openBatterySettings,
                label = { Text("NO KILL", color = Color(0xFF38BDF8), fontSize = 10.sp) }
            )
            AssistChip(
                onClick = { AgentState.voiceEnabled.value = !voiceEnabled },
                label = {
                    Text(
                        if (voiceEnabled) "VOICE" else "MUTE",
                        color = if (voiceEnabled) Color(0xFF4ADE80) else Color(0xFF888888),
                        fontSize = 10.sp
                    )
                }
            )
            AssistChip(
                onClick = {
                    AgentState.recentChat.clear()
                    logs.clear()
                    logs.add("Chat cleared. Learned memory safe in MEM.")
                },
                label = { Text("CLR", color = Color(0xFFFF6B6B), fontSize = 10.sp) }
            )
        }

        Box(
            modifier = Modifier
                .size(124.dp)
                .clickable { toggleLive() },
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val glow = coreColor.copy(alpha = 0.65f)
                val fade = coreColor.copy(alpha = 0.14f)
                drawCircle(
                    brush = Brush.radialGradient(listOf(glow, fade, Color.Transparent)),
                    radius = (size.minDimension / 2f) * pulse
                )
                drawCircle(
                    color = coreColor,
                    radius = size.minDimension * 0.31f,
                    style = Stroke(width = 4.5f)
                )
                drawCircle(
                    color = Color.White.copy(alpha = 0.85f),
                    radius = size.minDimension * 0.14f * pulse,
                    style = Stroke(width = 2.5f)
                )
            }
            Text(AgentState.status.value, color = Color.White, fontSize = 8.sp, letterSpacing = 1.2.sp)
        }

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
                    line.startsWith("YOU") -> Color(0xFF00E5FF)
                    line.startsWith("DONE:") || line.startsWith("ULTRON:") -> Color(0xFFFFD166)
                    line.startsWith("LEARNED:") -> Color(0xFFC084FC)
                    line.startsWith("MSG ") -> Color(0xFF60A5FA)
                    line.startsWith("ERROR:") || line.startsWith("MIC ") -> Color(0xFFFF5252)
                    line.startsWith("ASK USER:") || line.startsWith("ROOT:") -> Color(0xFFFF9500)
                    line.startsWith("  ↳") || line.startsWith("Voice engine READY") -> Color(0xFF4ADE80)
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
                placeholder = { Text("Say 'Ultron' or type...", fontSize = 12.sp) },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color.White,
                    focusedBorderColor = coreColor,
                    unfocusedBorderColor = Color(0xFF333A45)
                )
            )
            Button(
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (busy) Color(0xFFB71C1C) else Color(0xFFFF3B30)
                ),
                onClick = {
                    if (busy) {
                        AgentForegroundService.stopTask(context)
                    } else if (input.isNotBlank()) {
                        val goal = input.trim()
                        input = ""
                        logs.add("YOU: $goal")
                        AgentForegroundService.sendGoal(context, goal)
                    }
                }
            ) {
                Text(if (busy) "STOP" else "GO", fontSize = 11.sp)
            }
        }
    }

    pendingConfirm?.let { (cmd, deferred) ->
        AlertDialog(
            onDismissRequest = { deferred.complete(false) },
            title = { Text("Root Command Approval") },
            text = { Text("Allow ULTRON to run:\n\n$cmd", fontFamily = FontFamily.Monospace) },
            confirmButton = {
                TextButton(onClick = { deferred.complete(true) }) { Text("ALLOW") }
            },
            dismissButton = {
                TextButton(onClick = { deferred.complete(false) }) { Text("DENY") }
            }
        )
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

    if (showMemory) {
        MemoryDialog(onDismiss = { showMemory = false })
    }
}

@Composable
fun MemoryDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val facts = remember { mutableStateListOf<String>().apply { addAll(UltronMemory.load(context)) } }
    var newFact by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("ULTRON Self-Learning Memory") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = newFact,
                        onValueChange = { newFact = it },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text("Teach a rule/fact...", fontSize = 12.sp) },
                        singleLine = true
                    )
                    TextButton(onClick = {
                        if (UltronMemory.add(context, newFact)) {
                            facts.add(newFact.trim())
                            newFact = ""
                        }
                    }) { Text("ADD") }
                }
                if (facts.isEmpty()) {
                    Text("No facts learned yet. Just talk naturally to teach ULTRON!", fontSize = 12.sp)
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 240.dp)) {
                        itemsIndexed(facts) { idx, item ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("• $item", modifier = Modifier.weight(1f), fontSize = 12.sp)
                                TextButton(onClick = {
                                    UltronMemory.removeAt(context, idx)
                                    facts.removeAt(idx)
                                }) { Text("X", color = Color(0xFFFF5252)) }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("DONE") } },
        dismissButton = {
            TextButton(onClick = {
                UltronMemory.clear(context)
                facts.clear()
            }) { Text("CLEAR ALL") }
        }
    )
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