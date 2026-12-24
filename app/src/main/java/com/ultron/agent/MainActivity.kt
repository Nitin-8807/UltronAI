package com.ultron.agent

import android.app.ActivityManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val memInfo = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java)?.getMemoryInfo(memInfo)
        val ramGb = (memInfo.totalMem / (1024.0 * 1024.0 * 1024.0)).let { "%.1f".format(it) }
        val deviceInfo = "${Build.MANUFACTURER.uppercase()} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} | ${ramGb}GB RAM"

        setContent {
            UltronLevel1Screen(deviceInfo)
        }
    }
}

@Composable
fun UltronLevel1Screen(deviceInfo: String) {
    var command by remember { mutableStateOf("") }
    val logs = remember {
        mutableStateListOf(
            "ULTRON OS v0.1 ONLINE",
            "Device: $deviceInfo",
            "Status: Level 1 Body Ready. Next -> Brain!"
        )
    }

    val infinite = rememberInfiniteTransition(label = "pulse")
    val pulse by infinite.animateFloat(
        initialValue = 0.8f,
        targetValue = 1.1f,
        animationSpec = infiniteRepeatable(tween(1500), RepeatMode.Reverse),
        label = "scale"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF07090D))
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(24.dp))
        Text(
            text = "U L T R O N  O S",
            color = Color(0xFFFF3B30),
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 6.sp
        )
        Text(
            text = deviceInfo,
            color = Color(0xFF00E5FF),
            fontSize = 11.sp,
            modifier = Modifier.padding(top = 6.dp)
        )

        Box(
            modifier = Modifier.size(190.dp),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawCircle(
                    brush = Brush.radialGradient(
                        listOf(Color(0xAAFF2D20), Color(0x22FF2D20), Color.Transparent)
                    ),
                    radius = (size.minDimension / 2f) * pulse
                )
                drawCircle(
                    color = Color(0xFFFF3B30),
                    radius = size.minDimension * 0.30f,
                    style = Stroke(width = 5f)
                )
                drawCircle(
                    color = Color(0xFF00E5FF),
                    radius = size.minDimension * 0.16f * pulse,
                    style = Stroke(width = 3f)
                )
            }
        }

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color(0xFF0D1117), RoundedCornerShape(12.dp))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            items(logs) { line ->
                Text(
                    text = line,
                    color = Color(0xFFD0D7DE),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = command,
                onValueChange = { command = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                placeholder = { Text("Command ULTRON...") },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color.White,
                    focusedBorderColor = Color(0xFFFF3B30),
                    unfocusedBorderColor = Color(0xFF333A45)
                )
            )
            Button(
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFF3B30)),
                onClick = {
                    if (command.isNotBlank()) {
                        logs.add("> $command")
                        logs.add("ULTRON: Received! Level 2 mein AI Brain jodenge.")
                        command = ""
                    }
                }
            ) {
                Text("SEND")
            }
        }
    }
}