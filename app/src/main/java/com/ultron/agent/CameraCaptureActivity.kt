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
    private val camL = registerForActivityResult(ActivityResultContracts.TakePicturePreview()) { bmp ->
        if (bmp != null) {
            try {
                val sc = if (bmp.width > 640) Bitmap.createScaledBitmap(bmp, 640, (bmp.height * 640 / bmp.width).coerceAtLeast(1), true) else bmp
                val bos = ByteArrayOutputStream(); sc.compress(Bitmap.CompressFormat.JPEG, 70, bos)
                AgentState.pendingAttachment.value = UltronAttachment("camera.jpg", "image/jpeg", Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP), null)
                AgentState.logs.add("CAM: Photo captured!")
                AgentForegroundService.sendGoal(applicationContext, prompt)
            } catch (e: Exception) { AgentState.logs.add("CAM ERR: ${e.message}") }
        }
        finish()
    }
    private val permL = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) camL.launch(null) else { Toast.makeText(this, "Camera permission denied", Toast.LENGTH_SHORT).show(); finish() }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent?.getStringExtra(EXTRA_PROMPT)?.takeIf { it.isNotBlank() }?.let { prompt = it }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            try { camL.launch(null) } catch (_: Exception) { finish() }
        } else permL.launch(Manifest.permission.CAMERA)
    }
}