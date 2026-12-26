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
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private val ctrlOn = mutableStateOf(false); private val orbOn = mutableStateOf(false); private val msgOn = mutableStateOf(false)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) { setShowWhenLocked(true); setTurnScreenOn(true) }
        AgentState.rootGranted.value = RootController.isGranted(); AgentState.modelReady.value = VoskModelManager.isReady(this)
        AgentState.keep24x7.value = BrainStorage.loadKeep24x7(this); AgentState.neuralVoiceEnabled.value = BrainStorage.loadNeuralVoice(this)
        AgentState.voiceFxEnabled.value = BrainStorage.loadVoiceFx(this); AgentState.voiceName.value = BrainStorage.loadVoiceName(this)
        AgentState.readMessages.value = BrainStorage.loadReadMsgs(this)
        if (intent?.action == Intent.ACTION_ASSIST) AgentForegroundService.wakeLive(this)
        val mi = ActivityManager.MemoryInfo(); getSystemService(ActivityManager::class.java)?.getMemoryInfo(mi)
        val info = "${Build.MANUFACTURER.uppercase()} ${Build.MODEL} • A${Build.VERSION.RELEASE} • ${"%.1f".format(mi.totalMem / 1073741824.0)}GB"
        if (AgentState.logs.isEmpty()) { AgentState.logs.add("ULTRON OS v1.2 — SKYDIVE & NEURAL VOICE"); AgentState.logs.add("Tap ⚙ for Settings, API Key & Voice!") }
        val lastCrash = CrashStore.get(this)
setContent {
    var crashText by remember { mutableStateOf(lastCrash) }
    if (crashText != null) {
        AlertDialog(
            onDismissRequest = { CrashStore.clear(this@MainActivity); crashText = null },
            title = { Text("Last Crash Reason") },
            text = { Text(crashText!!.take(900), fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
            confirmButton = { TextButton({ CrashStore.clear(this@MainActivity); crashText = null }) { Text("OK") } }
        )
    }
            var showSet by remember { mutableStateOf(false) }
            if (showSet) {
                LiquidSettingsScreen(info, ctrlOn.value, orbOn.value, msgOn.value, { showSet = false },
                    { try { startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) } catch (_: Exception) { try { startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) } catch (_: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) } } },
                    { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                    { try { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) } catch (_: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) } },
                    { try { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) } catch (_: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) } },
                    { try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) } })
            } else LiquidUltronHome(info) { showSet = true }
        }
    }
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); if (i.action == Intent.ACTION_ASSIST) AgentForegroundService.wakeLive(this) }
    override fun onResume() {
        super.onResume(); ctrlOn.value = PhoneAccessibilityService.instance != null; orbOn.value = Settings.canDrawOverlays(this)
        msgOn.value = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")?.contains(packageName) == true
        AgentState.rootGranted.value = RootController.isGranted(); AgentState.modelReady.value = VoskModelManager.isReady(this)
        if (orbOn.value && AgentState.serviceActive.value) AgentForegroundService.refreshOrb(this)
    }
}

@Composable fun LiquidUltronHome(info: String, onOpenSettings: () -> Unit) {
    val ctx = LocalContext.current; val ls = rememberLazyListState(); var inp by remember { mutableStateOf("") }
    val logs = AgentState.logs; val busy = AgentState.busy.value || AgentState.autoReels.value
    val st = AgentState.orbState.value; val att = AgentState.pendingAttachment.value
    val notifL = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val micL = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) AgentForegroundService.wakeLive(ctx) }
    val fileL = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                val mime = ctx.contentResolver.getType(uri) ?: "application/octet-stream"; var name = "file"
                ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) name = c.getString(0) ?: name }
                val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@rememberLauncherForActivityResult
                if (bytes.size > 6 * 1024 * 1024) { Toast.makeText(ctx, "Max 6 MB!", Toast.LENGTH_SHORT).show(); return@rememberLauncherForActivityResult }
                val isText = mime.startsWith("text/") || listOf(".txt",".md",".json",".csv",".kt",".py").any { name.endsWith(it) }
                AgentState.pendingAttachment.value = if (isText) UltronAttachment(name, mime, null, String(bytes, Charsets.UTF_8)) else UltronAttachment(name, mime, Base64.encodeToString(bytes, Base64.NO_WRAP), null)
                logs.add("FILE READY: $name")
            } catch (e: Exception) { logs.add("FILE ERR: ${e.message}") }
        }
    }
    fun hasMic() = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) notifL.launch(Manifest.permission.POST_NOTIFICATIONS)
        if (!AgentState.serviceActive.value) AgentForegroundService.startStandby(ctx)
    }
    LaunchedEffect(logs.size) { if (logs.isNotEmpty()) ls.animateScrollToItem(logs.lastIndex) }

    val cMain = when (st) { OrbState.STANDBY -> Color(0xFFFF2D55); OrbState.LISTENING -> Color(0xFF00E5FF); OrbState.THINKING -> Color(0xFFA855F7); OrbState.SPEAKING -> Color(0xFF34D399) }
    val cAlt = when (st) { OrbState.STANDBY -> Color(0xFF7C3AED); OrbState.LISTENING -> Color(0xFF3B82F6); OrbState.THINKING -> Color(0xFFFF9500); OrbState.SPEAKING -> Color(0xFF00E5FF) }
    val inf = rememberInfiniteTransition("liq")
    val spin by inf.animateFloat(0f, 360f, infiniteRepeatable(tween(if (st == OrbState.STANDBY) 9000 else 2800, easing = LinearEasing)), "s")
    val drift by inf.animateFloat(0f, 1f, infiniteRepeatable(tween(7500, easing = FastOutSlowInEasing), RepeatMode.Reverse), "d")
    val pulse by inf.animateFloat(0.86f, 1.08f, infiniteRepeatable(tween(if (st == OrbState.STANDBY) 1800 else 550), RepeatMode.Reverse), "p")

    Box(Modifier.fillMaxSize().background(Color(0xFF03050A))) {
        Canvas(Modifier.fillMaxSize()) {
            drawCircle(Brush.radialGradient(listOf(cMain.copy(0.28f), Color.Transparent), Offset(size.width*(0.2f+0.5f*drift), size.height*0.22f), size.width*0.78f))
            drawCircle(Brush.radialGradient(listOf(cAlt.copy(0.24f), Color.Transparent), Offset(size.width*(0.85f-0.45f*drift), size.height*0.58f), size.width*0.72f))
            drawCircle(Brush.radialGradient(listOf(Color(0xFF00E5FF).copy(0.14f), Color.Transparent), Offset(size.width*0.5f, size.height*0.92f), size.width*0.8f))
        }
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Column { Text("ULTRON", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold, letterSpacing = 7.sp); Text(info, color = Color(0xFF9BA3B0), fontSize = 10.sp) }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.clip(RoundedCornerShape(16.dp)).background(cMain.copy(0.16f)).border(1.dp, cMain.copy(0.55f), RoundedCornerShape(16.dp)).padding(horizontal = 10.dp, vertical = 6.dp)) { Text(AgentState.status.value, color = cMain, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp) }
                    Box(Modifier.size(42.dp).clip(CircleShape).background(Color.White.copy(0.08f)).border(1.dp, Brush.linearGradient(listOf(Color.White.copy(0.4f), Color(0xFF00E5FF).copy(0.2f))), CircleShape).clickable { onOpenSettings() }, Alignment.Center) { Text("⚙", color = Color.White, fontSize = 18.sp) }
                }
            }
            Spacer(Modifier.height(10.dp))
            Box(Modifier.size(188.dp).clickable { if (hasMic()) AgentForegroundService.wakeLive(ctx) else micL.launch(Manifest.permission.RECORD_AUDIO) }, Alignment.Center) {
                Canvas(Modifier.fillMaxSize()) {
                    val r = size.minDimension / 2f
                    drawCircle(Brush.radialGradient(listOf(cMain.copy(0.42f), cAlt.copy(0.14f), Color.Transparent)), r * pulse)
                    drawCircle(Color.White.copy(0.14f), r * 0.78f, style = Stroke(2f))
                    rotate(spin) { drawCircle(Brush.sweepGradient(listOf(cMain, Color.Transparent, cAlt, Color.Transparent, cMain)), r * 0.70f, style = Stroke(6.5f, cap = StrokeCap.Round)) }
                    rotate(-spin * 1.4f) { drawCircle(Brush.sweepGradient(listOf(Color.Transparent, cAlt.copy(0.8f), Color.Transparent, cMain.copy(0.8f))), r * 0.56f, style = Stroke(3.5f)) }
                    drawCircle(Brush.radialGradient(listOf(Color.White.copy(0.32f), cMain.copy(0.28f), Color(0xFF050811).copy(0.88f)), Offset(center.x - r*0.14f, center.y - r*0.16f)), r * 0.44f * (0.94f + 0.06f * pulse))
                    drawCircle(Color.White.copy(0.25f), r * 0.44f, style = Stroke(1.5f))
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) { Text(if (busy) "ACTIVE" else "SPEAK", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 3.sp); Text(if (AgentState.neuralVoiceEnabled.value) AgentState.voiceName.value else "OFFLINE", color = Color.White.copy(0.65f), fontSize = 9.sp) }
            }
            if (att != null) Box(Modifier.padding(bottom = 6.dp).clip(RoundedCornerShape(14.dp)).background(Color(0xFFC084FC).copy(0.18f)).border(1.dp, Color(0xFFC084FC), RoundedCornerShape(14.dp)).clickable { AgentState.pendingAttachment.value = null }.padding(horizontal = 12.dp, vertical = 5.dp)) { Text("ATTACHED: ${att.name}  ✕", color = Color(0xFFE9D5FF), fontSize = 11.sp) }
            LazyColumn(state = ls, modifier = Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Color.White.copy(0.055f)).border(1.dp, Brush.linearGradient(listOf(Color.White.copy(0.24f), Color(0xFF00E5FF).copy(0.14f), Color.White.copy(0.04f))), RoundedCornerShape(24.dp)).padding(14.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                items(logs) { l ->
                    val tc = when { l.startsWith("HEARD:") || l.startsWith("YOU") -> Color(0xFF00E5FF); l.startsWith("DONE:") || l.startsWith("ULTRON:") -> Color(0xFFFDE68A); l.startsWith("PLAN") || l.startsWith("REFLEX") || l.startsWith("EYE:") -> Color(0xFFC084FC); l.startsWith("MSG ") -> Color(0xFF60A5FA); l.startsWith("ERR") -> Color(0xFFFF5252); l.startsWith("  ↳") || l.startsWith("LOCAL:") || l.startsWith("OFFLINE:") -> Color(0xFF34D399); else -> Color(0xFFB6C0CF) }
                    Text(l, color = tc, fontFamily = FontFamily.Monospace, fontSize = 11.5.sp, lineHeight = 16.sp)
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(Color.White.copy(0.08f)).border(1.dp, Brush.linearGradient(listOf(Color.White.copy(0.32f), cMain.copy(0.22f), Color.White.copy(0.06f))), RoundedCornerShape(28.dp)).padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(40.dp).clip(CircleShape).background(Color(0xFFC084FC).copy(0.22f)).clickable { ctx.startActivity(Intent(ctx, CameraCaptureActivity::class.java)) }, Alignment.Center) { Text("CAM", color = Color(0xFFE9D5FF), fontSize = 9.sp, fontWeight = FontWeight.Bold) }
                Box(Modifier.size(40.dp).clip(CircleShape).background(Color(0xFF38BDF8).copy(0.20f)).clickable { fileL.launch(arrayOf("*/*")) }, Alignment.Center) { Text("FILE", color = Color(0xFFBAE6FD), fontSize = 9.sp, fontWeight = FontWeight.Bold) }
                OutlinedTextField(inp, { inp = it }, Modifier.weight(1f), singleLine = true, placeholder = { Text("Ask Ultron...", color = Color(0xFF8B949E), fontSize = 13.sp) }, shape = RoundedCornerShape(20.dp), colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White, focusedBorderColor = Color.Transparent, unfocusedBorderColor = Color.Transparent))
                Box(Modifier.height(42.dp).clip(CircleShape).background(Brush.horizontalGradient(if (busy) listOf(Color(0xFFEF4444), Color(0xFF991B1B)) else listOf(cMain, cAlt)))
                    .clickable {
                        if (busy) AgentForegroundService.stopTask(ctx)
                        else if (inp.isNotBlank() || AgentState.pendingAttachment.value != null) { val g = inp.trim().ifBlank { "Explain this file." }; inp = ""; logs.add("YOU: $g"); AgentForegroundService.sendGoal(ctx, g) }
                        else if (hasMic()) AgentForegroundService.wakeLive(ctx) else micL.launch(Manifest.permission.RECORD_AUDIO)
                    }.padding(horizontal = 16.dp), Alignment.Center) { Text(if (busy) "STOP" else if (inp.isBlank() && att == null) "MIC" else "GO", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold) }
            }
        }
    }
    AgentState.pendingConfirm.value?.let { (cmd, def) -> AlertDialog(onDismissRequest = { def.complete(false) }, title = { Text("Root Approval") }, text = { Text(cmd, fontFamily = FontFamily.Monospace) }, confirmButton = { TextButton({ def.complete(true) }) { Text("ALLOW") } }, dismissButton = { TextButton({ def.complete(false) }) { Text("DENY") } }) }
}