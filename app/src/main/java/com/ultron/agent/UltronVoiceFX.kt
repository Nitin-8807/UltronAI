package com.ultron.agent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.tanh
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

object UltronVoiceFX {
    @Volatile private var activeTrack: AudioTrack? = null
    fun stopPlayback() {
        try { activeTrack?.stop(); activeTrack?.release() } catch (_: Exception) {}
        activeTrack = null
    }

    suspend fun playWakeChime() = withContext(Dispatchers.IO) {
        val sr = 16000; val count = (sr * 0.14).toInt(); val s = ShortArray(count)
        for (i in 0 until count) {
            val t = i.toDouble() / sr
            val freq = 180.0 + (290.0 * i / count)
            val env = sin(PI * i / count)
            val w = sin(2.0 * PI * freq * t) * 0.7 + sin(2.0 * PI * freq * 0.5 * t) * 0.3
            s[i] = (w * env * 11500).toInt().coerceIn(-32767, 32767).toShort()
        }
        playShorts(s, sr)
    }

    suspend fun playWithUltronFx(wavFile: File): Boolean = withContext(Dispatchers.IO) {
        if (!wavFile.exists() || wavFile.length() < 64) return@withContext false
        val parsed = parseWavPcm16(wavFile.readBytes()) ?: return@withContext false
        val (mono, sr) = parsed
        if (mono.size < 16) return@withContext false

        // 1) Deep resonant formant/pitch lowering (0.85x smooth linear resample)
        val pitchFactor = 0.85
        val newLen = (mono.size / pitchFactor).toInt().coerceAtLeast(1)
        val deep = DoubleArray(newLen)
        for (i in 0 until newLen) {
            val src = i * pitchFactor
            val idx = src.toInt().coerceAtMost(mono.size - 1)
            val next = (idx + 1).coerceAtMost(mono.size - 1)
            val frac = src - idx
            deep[i] = (mono[idx] * (1.0 - frac) + mono[next] * frac) / 32768.0
        }

        // 2) Smooth bass warmth + subtle metallic edge + dark chamber slapback
        val out = ShortArray(newLen)
        val dComb = (sr * 0.008).toInt().coerceAtLeast(1)
        val d1 = (sr * 0.046).toInt().coerceAtLeast(1)
        val d2 = (sr * 0.094).toInt().coerceAtLeast(1)
        var lp = 0.0
        for (i in 0 until newLen) {
            val dry = deep[i]
            lp = lp * 0.22 + dry * 0.78 // Gentle warmth (cuts harsh hiss)
            val comb = if (i >= dComb) deep[i - dComb] * 0.14 else 0.0
            val sub = sin(2.0 * PI * 24.0 * (i.toDouble() / sr))
            val body = (lp + comb) * (0.92 + 0.08 * sub)
            val e1 = if (i >= d1) (out[i - d1] / 32768.0) * 0.19 else 0.0
            val e2 = if (i >= d2) deep[i - d2] * 0.09 else 0.0
            out[i] = (tanh((body + e1 + e2) * 1.42) * 30000.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        playShorts(out, sr); true
    }

    private suspend fun playShorts(samples: ShortArray, sr: Int) {
        stopPlayback()
        val byteCount = samples.size * 2; if (byteCount <= 0) return
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(sr).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(byteCount).setTransferMode(AudioTrack.MODE_STATIC).build()
        } catch (_: Exception) { return }
        activeTrack = track
        try {
            track.write(samples, 0, samples.size); track.play()
            delay((samples.size * 1000L) / sr + 140L)
        } catch (_: Exception) {}
        finally {
            try { track.stop(); track.release() } catch (_: Exception) {}
            if (activeTrack === track) activeTrack = null
        }
    }

    private fun parseWavPcm16(bytes: ByteArray): Pair<ShortArray, Int>? {
        if (bytes.size < 44) return null
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" || String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE") return null
        var pos = 12; var sr = 22050; var ch = 1; var bits = 16; var dStart = -1; var dLen = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII); val size = bb.getInt(pos + 4)
            if (size < 0 || pos + 8 + size > bytes.size) break
            when (id) {
                "fmt " -> if (size >= 16) { ch = bb.getShort(pos + 10).toInt().coerceAtLeast(1); sr = bb.getInt(pos + 12).coerceAtLeast(8000); bits = bb.getShort(pos + 22).toInt() }
                "data" -> { dStart = pos + 8; dLen = size; break }
            }
            pos += 8 + size + (size and 1)
        }
        if (dStart < 0 || bits != 16 || dLen < 2) return null
        val frames = dLen / (2 * ch); val mono = ShortArray(frames); var off = dStart
        for (i in 0 until frames) {
            var sum = 0; for (c in 0 until ch) { sum += bb.getShort(off).toInt(); off += 2 }
            mono[i] = (sum / ch).toShort()
        }
        return mono to sr
    }
}