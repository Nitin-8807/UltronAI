package com.ultron.agent
import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.util.Base64
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream

class CameraCaptureActivity : ComponentActivity() {
    companion object { const val EXTRA_PROMPT = "prompt" }
    private var prompt = "Look closely at this camera photo and explain or help concisely in natural Hinglish."

    private val camLauncher = registerForActivityResult(ActivityResultContracts.TakePicturePreview()) { bmp ->
        if (bmp != null) {
            try {
                val maxW = 640
                val scaled = if (bmp.width > maxW) Bitmap.createScaledBitmap(bmp, maxW, (bmp.height * maxW / bmp.width).coerceAtLeast(1), true) else bmp
                val bos = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 70, bos)
                val b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
                AgentState.pendingAttachment.value = UltronAttachment("camera.jpg", "image/jpeg", b64, null)
                AgentState.logs.add("CAM: Photo captured -> analyzing...")
                AgentForegroundService.sendGoal(applicationContext, prompt)
            } catch (e: Exception) {
                AgentState.logs.add("CAM ERR: ${e.message}")
            }
        }
        finish()
    }

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) camLauncher.launch(null)
        else { Toast.makeText(this, "Camera permission denied", Toast.LENGTH_SHORT).show(); finish() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent?.getStringExtra(EXTRA_PROMPT)?.takeIf { it.isNotBlank() }?.let { prompt = it }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            try { camLauncher.launch(null) } catch (_: Exception) { finish() }
        } else permLauncher.launch(Manifest.permission.CAMERA)
    }
}