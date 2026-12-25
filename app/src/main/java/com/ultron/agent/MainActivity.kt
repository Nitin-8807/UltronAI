package com.ultron.agent
import android.Manifest
import android.app.ActivityManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Base64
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
    private val ctrlOn = mutableStateOf(false); private val orbOn = mutableStateOf(false); private val msgOn = mutableStateOf(false)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        AgentState.rootGranted.value = RootController.isGranted()
        AgentState.modelReady.value = VoskModelManager.isReady(this)
        AgentState.keep24x7.value = BrainStorage.loadKeep24x7(this)
        AgentState.voiceFxEnabled.value = BrainStorage.loadVoiceFx(this)
        AgentState.readMessages.value = BrainStorage.loadReadMsgs(this)
        if (intent?.action == Intent.ACTION_ASSIST) AgentForegroundService.wakeLive(this)
        val mi = ActivityManager.MemoryInfo(); getSystemService(ActivityManager::class.java)?.getMemoryInfo(mi)
        val info = "${Build.MANUFACTURER.uppercase()} ${Build.MODEL} | A${Build.VERSION.RELEASE} | ${"%.1f".format(mi.totalMem / 1073741824.0)}GB"
        if (AgentState.logs.isEmpty()) { AgentState.logs.add("ULTRON OS v0.9 — REAL VOICE + FILES + NO SPAM"); AgentState.logs.add("Device: $info") }
        setContent {
            UltronScreen(info, ctrlOn.value, orbOn.value, msgOn.value,
                { try { startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) } catch (_: Exception) { try { startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) } catch (_: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) } } },
                { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                { try { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) } catch (_: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) } },
                { try { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) } catch (_: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) } },
                { try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) } })
        }
    }
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); if (i.action == Intent.ACTION_ASSIST) AgentForegroundService.wakeLive(this) }
    override fun onResume() {
        super.onResume()
        ctrlOn.value = PhoneAccessibilityService.instance != null
        orbOn.value = Settings.canDrawOverlays(this)
        msgOn.value = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")?.contains(packageName) == true
        AgentState.rootGranted.value = RootController.isGranted(); AgentState.modelReady.value = VoskModelManager.isReady(this)
        if (orbOn.value && AgentState.serviceActive.value) AgentForegroundService.refreshOrb(this)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UltronScreen(info: String, ctrl: Boolean, orb: Boolean, msg: Boolean, onAssist: ()->Unit, onA11y: ()->Unit, onMsg: ()->Unit, onOrb: ()->Unit, onBat: ()->Unit) {
    val ctx = LocalContext.current; val scope = rememberCoroutineScope(); val ls = rememberLazyListState()
    var cfg by remember { mutableStateOf(BrainStorage.load(ctx)) }; var showSet by remember { mutableStateOf(false) }; var showMem by remember { mutableStateOf(false) }; var inp by remember { mutableStateOf("") }
    val logs = AgentState.logs; val busy = AgentState.busy.value; val live = AgentState.liveMicEnabled.value; val dm = AgentState.directMode.value
    val k247 = AgentState.keep24x7.value; val fx = AgentState.voiceFxEnabled.value; val rm = AgentState.readMessages.value
    val dl = AgentState.downloadingModel.value; val st = AgentState.orbState.value; val ve = AgentState.voiceEnabled.value; val rg = AgentState.rootGranted.value
    val att = AgentState.pendingAttachment.value

    val notifL = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val micL = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) AgentForegroundService.setLiveMic(ctx, true) }
    val fileL = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                val mime = ctx.contentResolver.getType(uri) ?: "application/octet-stream"
                var name = "file"
                ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) name = c.getString(0) ?: name }
                val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@rememberLauncherForActivityResult
                if (bytes.size > 6 * 1024 * 1024) { Toast.makeText(ctx, "Max 6 MB file!", Toast.LENGTH_SHORT).show(); return@rememberLauncherForActivityResult }
                val isText = mime.startsWith("text/") || name.endsWith(".txt") || name.endsWith(".md") || name.endsWith(".json") || name.endsWith(".csv") || name.endsWith(".kt") || name.endsWith(".py")
                AgentState.pendingAttachment.value = if (isText) UltronAttachment(name, mime, null, String(bytes, Charsets.UTF_8))
                else UltronAttachment(name, mime, Base64.encodeToString(bytes, Base64.NO_WRAP), null)
                logs.add("FILE READY: $name (${bytes.size / 1024} KB)")
            } catch (e: Exception) { logs.add("FILE ERR: ${e.message}") }
        }
    }

    fun hasMic() = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) notifL.launch(Manifest.permission.POST_NOTIFICATIONS)
        if (!AgentState.serviceActive.value) AgentForegroundService.startStandby(ctx)
    }
    LaunchedEffect(logs.size) { if (logs.isNotEmpty()) ls.animateScrollToItem(logs.lastIndex) }
    val col = when (st) { OrbState.STANDBY -> Color(0xFFFF3B30); OrbState.LISTENING -> Color(0xFF00E5FF); OrbState.THINKING -> Color(0xFFFF9500); OrbState.SPEAKING -> Color(0xFF4ADE80) }
    val pulse by rememberInfiniteTransition("c").animateFloat(0.78f, 1.12f, infiniteRepeatable(tween(if (st == OrbState.STANDBY) 1500 else 480), RepeatMode.Reverse), "p")

    Column(Modifier.fillMaxSize().background(Color(0xFF07090D)).padding(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(6.dp))
        Text("U L T R O N  O S", color = col, fontSize = 20.sp, fontWeight = FontWeight.Bold, letterSpacing = 6.sp)
        Text(info, color = Color(0xFF8B949E), fontSize = 10.sp)
        Spacer(Modifier.height(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            AssistChip({ showSet = true }, { Text(if (cfg.apiKey.isBlank()) "SET KEY" else cfg.provider, color = if (cfg.apiKey.isBlank()) Color(0xFFFFCC00) else Color(0xFF00E5FF), fontSize = 9.5.sp) })
            AssistChip({ if (!dl) { if (live) AgentForegroundService.setLiveMic(ctx, false) else if (hasMic()) AgentForegroundService.setLiveMic(ctx, true) else micL.launch(Manifest.permission.RECORD_AUDIO) } }, { Text(if (dl) "GET..." else if (live) "MIC: ON" else "MIC: OFF", color = if (live) Color(0xFF00E5FF) else Color(0xFFFFCC00), fontSize = 9.5.sp) })
            AssistChip({ AgentState.directMode.value = !dm; logs.add(if (!dm) "MODE: DIRECT (No wake word!)" else "MODE: WAKE ('Ultron')") }, { Text(if (dm) "DIRECT" else "WAKE", color = if (dm) Color(0xFF00E5FF) else Color(0xFFFF9500), fontSize = 9.5.sp) })
            AssistChip({ val n = !k247; AgentState.keep24x7.value = n; BrainStorage.saveKeep24x7(ctx, n); AgentForegroundService.update24x7(ctx) }, { Text(if (k247) "24/7" else "ECO", color = if (k247) Color(0xFF38BDF8) else Color(0xFF888888), fontSize = 9.5.sp) })
            AssistChip({ val n = !fx; AgentState.voiceFxEnabled.value = n; BrainStorage.saveVoiceFx(ctx, n) }, { Text(if (fx) "FX: ON" else "FX: OFF", color = if (fx) Color(0xFFF43F5E) else Color(0xFF888888), fontSize = 9.5.sp) })
            AssistChip({ val n = !rm; AgentState.readMessages.value = n; BrainStorage.saveReadMsgs(ctx, n) }, { Text(if (rm) "M-READ" else "M-MUTE", color = if (rm) Color(0xFF4ADE80) else Color(0xFF888888), fontSize = 9.5.sp) })
            AssistChip(onAssist, { Text("ASSIST", color = Color(0xFFF472B6), fontSize = 9.5.sp) })
            AssistChip(onMsg, { Text(if (msg) "MSG: ON" else "MSG", color = if (msg) Color(0xFF4ADE80) else Color(0xFFFFCC00), fontSize = 9.5.sp) })
            AssistChip({ showMem = true }, { Text("MEM", color = Color(0xFFC084FC), fontSize = 9.5.sp) })
            AssistChip(onOrb, { Text(if (orb) "ORB: ON" else "ORB", color = if (orb) Color(0xFF4ADE80) else Color(0xFF888888), fontSize = 9.5.sp) })
            AssistChip(onA11y, { Text(if (ctrl) "CTRL: ON" else "CTRL", color = if (ctrl) Color(0xFF4ADE80) else Color(0xFFFFCC00), fontSize = 9.5.sp) })
            AssistChip({ scope.launch { val ok = RootController.requestRoot(); AgentState.rootGranted.value = ok; Toast.makeText(ctx, if (ok) "ROOT GRANTED!" else "No root", Toast.LENGTH_SHORT).show() } }, { Text(if (rg) "ROOT: ON" else "ROOT", color = if (rg) Color(0xFFFF9500) else Color(0xFF888888), fontSize = 9.5.sp) })
            AssistChip(onBat, { Text("NO KILL", color = Color(0xFF38BDF8), fontSize = 9.5.sp) })
            AssistChip({ AgentState.voiceEnabled.value = !ve }, { Text(if (ve) "VOICE" else "MUTE", color = if (ve) Color(0xFF4ADE80) else Color(0xFF888888), fontSize = 9.5.sp) })
            AssistChip({ AgentState.recentChat.clear(); logs.clear(); logs.add("Cleared.") }, { Text("CLR", color = Color(0xFFFF6B6B), fontSize = 9.5.sp) })
        }
        Box(Modifier.size(116.dp).clickable { if (hasMic()) AgentForegroundService.wakeLive(ctx) else micL.launch(Manifest.permission.RECORD_AUDIO) }, Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                drawCircle(Brush.radialGradient(listOf(col.copy(0.68f), col.copy(0.14f), Color.Transparent)), (size.minDimension / 2f) * pulse)
                drawCircle(col, size.minDimension * 0.31f, style = Stroke(4.5f))
                drawCircle(Color.White.copy(0.85f), size.minDimension * 0.14f * pulse, style = Stroke(2.5f))
            }
            Text(AgentState.status.value, color = Color.White, fontSize = 8.sp, letterSpacing = 1.2.sp)
        }
        if (att != null) {
            AssistChip({ AgentState.pendingAttachment.value = null }, { Text("FILE: ${att.name}  [X]", color = Color(0xFFC084FC), fontSize = 11.sp) })
        }
        LazyColumn(state = ls, modifier = Modifier.weight(1f).fillMaxWidth().background(Color(0xFF0D1117), RoundedCornerShape(12.dp)).padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(logs) { l ->
                val c = when { l.startsWith("HEARD:") || l.startsWith("YOU") -> Color(0xFF00E5FF); l.startsWith("DONE:") || l.startsWith("ULTRON:") -> Color(0xFFFFD166); l.startsWith("LEARNED:") || l.startsWith("FILE") -> Color(0xFFC084FC); l.startsWith("MSG ") -> Color(0xFF60A5FA); l.startsWith("ERR") -> Color(0xFFFF5252); l.startsWith("  ↳") || l.startsWith("WAKE MODE") || l.startsWith("DIRECT") -> Color(0xFF4ADE80); else -> Color(0xFFA0AAB8) }
                Text(l, color = c, fontFamily = FontFamily.Monospace, fontSize = 11.5.sp)
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            FilledTonalButton({ fileL.launch(arrayOf("*/*")) }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 14.dp)) { Text("FILE", fontSize = 10.sp) }
            OutlinedTextField(inp, { inp = it }, Modifier.weight(1f), singleLine = true, placeholder = { Text("Ask / attach file...", fontSize = 12.sp) },
                colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White, focusedBorderColor = col, unfocusedBorderColor = Color(0xFF333A45)))
            Button(contentPadding = PaddingValues(horizontal = 12.dp, vertical = 14.dp), colors = ButtonDefaults.buttonColors(containerColor = if (busy) Color(0xFFB71C1C) else Color(0xFFFF3B30)), onClick = {
                if (busy) AgentForegroundService.stopTask(ctx)
                else if (inp.isNotBlank() || AgentState.pendingAttachment.value != null) {
                    val g = inp.trim().ifBlank { "Analyze and explain this attached file." }
                    inp = ""; logs.add("YOU: $g"); AgentForegroundService.sendGoal(ctx, g)
                }
            }) { Text(if (busy) "STOP" else "GO", fontSize = 11.sp) }
        }
    }
    AgentState.pendingConfirm.value?.let { (cmd, def) ->
        AlertDialog(onDismissRequest = { def.complete(false) }, title = { Text("Root Approval") }, text = { Text(cmd, fontFamily = FontFamily.Monospace) },
            confirmButton = { TextButton({ def.complete(true) }) { Text("ALLOW") } }, dismissButton = { TextButton({ def.complete(false) }) { Text("DENY") } })
    }
    if (showSet) {
        var prov by remember { mutableStateOf(cfg.provider) }; var key by remember { mutableStateOf(cfg.apiKey) }; var mod by remember { mutableStateOf(cfg.model) }; var ep by remember { mutableStateOf(cfg.openAiEndpoint) }
        AlertDialog(onDismissRequest = { showSet = false }, title = { Text("Brain Settings") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(prov == "GEMINI", { prov = "GEMINI"; mod = "gemini-3.5-flash-lite" }, { Text("GEMINI") })
                    FilterChip(prov == "GROQ", { prov = "GROQ"; mod = "llama-3.3-70b-versatile" }, { Text("GROQ") })
                }
                OutlinedTextField(key, { key = it }, label = { Text("API Key") }, singleLine = true)
                OutlinedTextField(mod, { mod = it }, label = { Text("Model ID") }, singleLine = true)
                if (prov != "GEMINI") OutlinedTextField(ep, { ep = it }, label = { Text("Endpoint URL") }, singleLine = true)
            }
        }, confirmButton = { TextButton({ val u = BrainConfig(prov, key, mod, ep); cfg = u; BrainStorage.save(ctx, u); showSet = false }) { Text("SAVE") } },
            dismissButton = { TextButton({ showSet = false }) { Text("CANCEL") } })
    }
    if (showMem) {
        val facts = remember { mutableStateListOf<String>().apply { addAll(UltronMemory.load(ctx)) } }; var nf by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { showMem = false }, title = { Text("Self-Learning Memory") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(nf, { nf = it }, Modifier.weight(1f), placeholder = { Text("Teach fact...", fontSize = 12.sp) }, singleLine = true)
                    TextButton({ if (UltronMemory.add(ctx, nf)) { facts.add(nf.trim()); nf = "" } }) { Text("ADD") }
                }
                LazyColumn(Modifier.heightIn(max = 220.dp)) { itemsIndexed(facts) { i, s -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { Text("• $s", Modifier.weight(1f), fontSize = 12.sp); TextButton({ UltronMemory.removeAt(ctx, i); facts.removeAt(i) }) { Text("X", color = Color(0xFFFF5252)) } } } }
            }
        }, confirmButton = { TextButton({ showMem = false }) { Text("DONE") } }, dismissButton = { TextButton({ UltronMemory.clear(ctx); facts.clear() }) { Text("CLEAR") } })
    }
}