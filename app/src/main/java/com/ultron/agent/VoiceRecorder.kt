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
    private const val SAMPLE_RATE = 16000
    private const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
    private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
    @Volatile private var abortFlag = false
    fun abort() { abortFlag = true }

    @SuppressLint("MissingPermission")
    suspend fun recordCommandWav(
        maxWaitForSpeechMs: Long = 3800L,
        silenceStopMs: Long = 1350L,
        maxRecordMs: Long = 10_000L
    ): ByteArray? = withContext(Dispatchers.IO) {
        abortFlag = false
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING)
        if (minBuf <= 0) return@withContext null
        val bufSize = (minBuf * 2).coerceAtLeast(4096)
        val recorder = try {
            AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, CHANNEL, ENCODING, bufSize)
        } catch (_: Exception) {
            try { AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, CHANNEL, ENCODING, bufSize) }
            catch (_: Exception) { return@withContext null }
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) { recorder.release(); return@withContext null }
        val pcmOut = ByteArrayOutputStream(SAMPLE_RATE * 2 * 4)
        val shortBuf = ShortArray(1024)
        val byteBuf = ByteBuffer.allocate(shortBuf.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        try {
            recorder.startRecording()
            val startMs = System.currentTimeMillis()
            var lastVoiceMs = startMs
            var speechStarted = false
            var ambientRms = 260.0
            var calibChunks = 0
            while (!abortFlag) {
                val now = System.currentTimeMillis()
                val elapsed = now - startMs
                if (elapsed > maxRecordMs) break
                val read = recorder.read(shortBuf, 0, shortBuf.size)
                if (read <= 0) continue
                var sumSq = 0.0
                for (i in 0 until read) { val s = shortBuf[i].toDouble(); sumSq += s * s }
                val rms = sqrt(sumSq / read)
                if (calibChunks < 3) { ambientRms = (ambientRms * calibChunks + rms) / (calibChunks + 1); calibChunks++ }
                val threshold = (ambientRms * 2.2).coerceIn(520.0, 2200.0)
                if (rms > threshold) { speechStarted = true; lastVoiceMs = now }
                byteBuf.clear()
                for (i in 0 until read) byteBuf.putShort(shortBuf[i])
                pcmOut.write(byteBuf.array(), 0, read * 2)
                if (!speechStarted && elapsed > maxWaitForSpeechMs) return@withContext null
                if (speechStarted && (now - lastVoiceMs) > silenceStopMs) break
            }
            if (!speechStarted || abortFlag) return@withContext null
            val pcm = pcmOut.toByteArray()
            if (pcm.size < SAMPLE_RATE / 2) return@withContext null
            wrapWav(pcm, SAMPLE_RATE, 1, 16)
        } catch (_: Exception) { null }
        finally {
            try { recorder.stop() } catch (_: Exception) {}
            try { recorder.release() } catch (_: Exception) {}
        }
    }

    private fun wrapWav(pcm: ByteArray, sr: Int, ch: Int, bits: Int): ByteArray {
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII)); putInt(36 + pcm.size)
            put("WAVE".toByteArray(Charsets.US_ASCII)); put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16); putShort(1.toShort()); putShort(ch.toShort()); putInt(sr)
            putInt(sr * ch * bits / 8); putShort((ch * bits / 8).toShort()); putShort(bits.toShort())
            put("data".toByteArray(Charsets.US_ASCII)); putInt(pcm.size)
        }.array()
        return h + pcm
    }
}