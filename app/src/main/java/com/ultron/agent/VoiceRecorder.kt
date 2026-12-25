package com.ultron.agent
import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object VoiceRecorder {
    private const val SR = 16000
    @Volatile private var abortFlag = false
    fun abort() { abortFlag = true }

    @SuppressLint("MissingPermission")
    suspend fun recordCommandWav(maxWaitForSpeechMs: Long = 4200L, silenceStopMs: Long = 1200L, maxRecordMs: Long = 10_000L): ByteArray? = withContext(Dispatchers.IO) {
        abortFlag = false
        val minBuf = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return@withContext null
        val rec = try { AudioRecord(MediaRecorder.AudioSource.MIC, SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, (minBuf * 2).coerceAtLeast(4096)) }
        catch (_: Exception) { try { AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, (minBuf * 2).coerceAtLeast(4096)) } catch (_: Exception) { return@withContext null } }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return@withContext null }
        val pcmOut = ByteArrayOutputStream(SR * 8); val sBuf = ShortArray(1024); val bBuf = ByteBuffer.allocate(2048).order(ByteOrder.LITTLE_ENDIAN)
        try {
            rec.startRecording(); val start = System.currentTimeMillis(); var lastVoice = start; var spoke = false; var amb = 260.0; var cal = 0
            while (!abortFlag) {
                val now = System.currentTimeMillis(); if (now - start > maxRecordMs) break
                val n = rec.read(sBuf, 0, sBuf.size); if (n <= 0) continue
                var sq = 0.0; for (i in 0 until n) { val s = sBuf[i].toDouble(); sq += s * s }; val rms = sqrt(sq / n)
                if (cal < 3) { amb = (amb * cal + rms) / (cal + 1); cal++ }
                if (rms > (amb * 2.2).coerceIn(520.0, 2200.0)) { spoke = true; lastVoice = now }
                bBuf.clear(); for (i in 0 until n) bBuf.putShort(sBuf[i]); pcmOut.write(bBuf.array(), 0, n * 2)
                if (!spoke && now - start > maxWaitForSpeechMs) return@withContext null
                if (spoke && now - lastVoice > silenceStopMs) break
            }
            if (!spoke || abortFlag) return@withContext null
            val pcm = pcmOut.toByteArray(); if (pcm.size < SR / 2) return@withContext null
            val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII)); putInt(36 + pcm.size); put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII)); putInt(16); putShort(1); putShort(1); putInt(SR); putInt(SR * 2); putShort(2); putShort(16)
                put("data".toByteArray(Charsets.US_ASCII)); putInt(pcm.size)
            }.array()
            hdr + pcm
        } catch (_: Exception) { null } finally { try { rec.stop() } catch (_: Exception) {}; try { rec.release() } catch (_: Exception) {} }
    }
}