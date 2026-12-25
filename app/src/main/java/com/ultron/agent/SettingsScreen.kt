package com.ultron.agent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

@Composable fun GlassCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Color.White.copy(0.06f))
        .border(1.dp, Brush.linearGradient(listOf(Color.White.copy(0.28f), Color(0xFF00E5FF).copy(0.18f), Color.White.copy(0.04f))), RoundedCornerShape(22.dp))
        .padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable fun LiquidSettingsScreen(
    deviceInfo: String, ctrlOn: Boolean, orbOn: Boolean, msgOn: Boolean, onClose: () -> Unit,
    onAssist: () -> Unit, onA11y: () -> Unit, onMsg: () -> Unit, onOrb: () -> Unit, onBat: () -> Unit
) {
    val ctx = LocalContext.current; val scope = rememberCoroutineScope()
    var cfg by remember { mutableStateOf(BrainStorage.load(ctx)) }
    var prov by remember { mutableStateOf(cfg.provider) }; var apiKey by remember { mutableStateOf(cfg.apiKey) }
    var model by remember { mutableStateOf(cfg.model) }; var endpoint by remember { mutableStateOf(cfg.openAiEndpoint) }
    var vStyle by remember { mutableStateOf(BrainStorage.loadVoiceStyle(ctx)) }; var showMem by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().background(Color(0xFF04060B)).padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Column { Text("SETTINGS", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold, letterSpacing = 4.sp); Text(deviceInfo, color = Color(0xFF8B949E), fontSize = 10.sp) }
            TextButton(onClose, Modifier.clip(RoundedCornerShape(14.dp)).background(Color.White.copy(0.08f))) { Text("DONE", color = Color(0xFF00E5FF), fontWeight = FontWeight.Bold) }
        }
        GlassCard {
            Text("SKYDIVE BRAIN & API", color = Color(0xFF00E5FF), fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(prov == "GEMINI", { prov = "GEMINI"; model = "gemini-3.5-flash-lite" }, { Text("GEMINI") })
                FilterChip(prov == "GROQ", { prov = "GROQ"; model = "llama-3.3-70b-versatile" }, { Text("GROQ") })
            }
            OutlinedTextField(apiKey, { apiKey = it }, label = { Text("API Key") }, singleLine = true, modifier = Modifier.fillMaxWidth(), colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White, focusedBorderColor = Color(0xFF00E5FF)))
            OutlinedTextField(model, { model = it }, label = { Text("Brain Model ID") }, singleLine = true, modifier = Modifier.fillMaxWidth(), colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White, focusedBorderColor = Color(0xFF00E5FF)))
            if (prov != "GEMINI") OutlinedTextField(endpoint, { endpoint = it }, label = { Text("Endpoint URL") }, singleLine = true, modifier = Modifier.fillMaxWidth(), colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White))
            Button({ val u = BrainConfig(prov, apiKey, model, endpoint, ctx.applicationContext); cfg = u; BrainStorage.save(ctx, u); BrainStorage.saveVoiceStyle(ctx, vStyle); Toast.makeText(ctx, "Saved!", Toast.LENGTH_SHORT).show() }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00B4D8)), shape = RoundedCornerShape(14.dp)) { Text("SAVE CONFIG", color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 12.sp) }
        }
        GlassCard {
            Text("HUMAN AI VOICE (GEMINI 3.8 TTS)", color = Color(0xFFC084FC), fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
            ToggleRow("Voice Output", AgentState.voiceEnabled.value) { AgentState.voiceEnabled.value = it }
            ToggleRow("Neural Human Voice", AgentState.neuralVoiceEnabled.value) { AgentState.neuralVoiceEnabled.value = it; BrainStorage.saveNeuralVoice(ctx, it) }
            ToggleRow("Subtle Movie Ultron FX", AgentState.voiceFxEnabled.value) { AgentState.voiceFxEnabled.value = it; BrainStorage.saveVoiceFx(ctx, it) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                GeminiLiveVoice.AVAILABLE_VOICES.forEach { n -> FilterChip(AgentState.voiceName.value == n, { AgentState.voiceName.value = n; BrainStorage.saveVoiceName(ctx, n) }, { Text(n, fontSize = 11.sp) }) }
            }
            OutlinedTextField(vStyle, { vStyle = it }, label = { Text("Voice Style") }, modifier = Modifier.fillMaxWidth(), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White, focusedBorderColor = Color(0xFFC084FC)))
        }
        GlassCard {
            Text("SYSTEM & PERMISSIONS", color = Color(0xFF34D399), fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
            ToggleRow("Hands-Free Wake Mic", AgentState.liveMicEnabled.value) { AgentForegroundService.setLiveMic(ctx, it) }
            ToggleRow("Direct Mode (Skip 'Ultron')", AgentState.directMode.value) { AgentState.directMode.value = it }
            ToggleRow("24/7 Screen-OFF WakeLock", AgentState.keep24x7.value) { AgentState.keep24x7.value = it; BrainStorage.saveKeep24x7(ctx, it); AgentForegroundService.update24x7(ctx) }
            ToggleRow("Read WhatsApp / SMS Alerts", AgentState.readMessages.value) { AgentState.readMessages.value = it; BrainStorage.saveReadMsgs(ctx, it) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                PermChip(if (ctrlOn) "CTRL: ON" else "ENABLE CTRL", ctrlOn, onA11y)
                PermChip(if (orbOn) "ORB: ON" else "ENABLE ORB", orbOn, onOrb)
                PermChip(if (msgOn) "MSG: ON" else "ENABLE MSG", msgOn, onMsg)
                PermChip("DEFAULT ASSIST", false, onAssist)
                PermChip("NO KILL BATTERY", false, onBat)
                PermChip(if (AgentState.rootGranted.value) "ROOT: ON" else "REQUEST ROOT", AgentState.rootGranted.value) { scope.launch { val ok = RootController.requestRoot(); AgentState.rootGranted.value = ok; Toast.makeText(ctx, if (ok) "ROOT ON!" else "Non-root mode", Toast.LENGTH_SHORT).show() } }
            }
        }
        GlassCard {
            Text("MEMORY & LOGS", color = Color(0xFFFF9500), fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ showMem = true }, shape = RoundedCornerShape(14.dp)) { Text("MEMORY (${UltronMemory.load(ctx).size})", fontSize = 11.sp) }
                OutlinedButton({ AgentState.recentChat.clear(); AgentState.logs.clear(); AgentState.logs.add("Ready.") }, shape = RoundedCornerShape(14.dp)) { Text("CLEAR CHAT", fontSize = 11.sp, color = Color(0xFFFF6B6B)) }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
    if (showMem) {
        val facts = remember { mutableStateListOf<String>().apply { addAll(UltronMemory.load(ctx)) } }; var nf by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { showMem = false }, title = { Text("Self-Learning Memory") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) { OutlinedTextField(nf, { nf = it }, Modifier.weight(1f), placeholder = { Text("Teach fact...", fontSize = 12.sp) }, singleLine = true); TextButton({ if (UltronMemory.add(ctx, nf)) { facts.add(nf.trim()); nf = "" } }) { Text("ADD") } }
                LazyColumn(Modifier.heightIn(max = 220.dp)) { itemsIndexed(facts) { i, s -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { Text("• $s", Modifier.weight(1f), fontSize = 12.sp); TextButton({ UltronMemory.removeAt(ctx, i); facts.removeAt(i) }) { Text("X", color = Color(0xFFFF5252)) } } } }
            }
        }, confirmButton = { TextButton({ showMem = false }) { Text("DONE") } }, dismissButton = { TextButton({ UltronMemory.clear(ctx); facts.clear() }) { Text("CLEAR") } })
    }
}

@Composable private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) { Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) { Text(label, color = Color(0xFFE5E7EB), fontSize = 13.sp, modifier = Modifier.weight(1f)); Switch(checked = checked, onCheckedChange = onChange) } }
@Composable private fun PermChip(label: String, active: Boolean, onClick: () -> Unit) { Box(Modifier.clip(RoundedCornerShape(12.dp)).background(if (active) Color(0xFF34D399).copy(0.22f) else Color.White.copy(0.08f)).border(1.dp, if (active) Color(0xFF34D399) else Color.White.copy(0.18f), RoundedCornerShape(12.dp)).clickable { onClick() }.padding(horizontal = 10.dp, vertical = 7.dp)) { Text(label, color = if (active) Color(0xFF34D399) else Color.White, fontSize = 10.5.sp) } }