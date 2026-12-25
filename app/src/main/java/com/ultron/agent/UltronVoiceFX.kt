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
    fun stopPlayback() { try { activeTrack?.stop(); activeTrack?.release() } catch (_: Exception) {}; activeTrack = null }
    suspend fun playWakeChime() = withContext(Dispatchers.IO) {
        val sr = 16000; val count = (sr * 0.11).toInt(); val s = ShortArray(count)
        for (i in 0 until count) { val t = i.toDouble() / sr; val fq = 190.0 + (260.0 * i / count); s[i] = ((sin(2*PI*fq*t)*0.7 + sin(PI*fq*t)*0.3) * sin(PI*i/count) * 11000).toInt().coerceIn(-32767, 32767).toShort() }
        playShorts(s, sr)
    }
    suspend fun playWithUltronFx(wavFile: File): Boolean = withContext(Dispatchers.IO) {
        if (!wavFile.exists() || wavFile.length() < 64) return@withContext false
        val parsed = parseWavPcm16(wavFile.readBytes()) ?: return@withContext false
        val (mono, sr) = parsed; if (mono.size < 16) return@withContext false
        val pf = 0.89; val nLen = (mono.size / pf).toInt().coerceAtLeast(1); val deep = DoubleArray(nLen)
        for (i in 0 until nLen) { val src = i * pf; val idx = src.toInt().coerceAtMost(mono.size - 1); val nxt = (idx + 1).coerceAtMost(mono.size - 1); deep[i] = (mono[idx]*(1-(src-idx)) + mono[nxt]*(src-idx))/32768.0 }
        val out = ShortArray(nLen); val d1 = (sr * 0.036).toInt().coerceAtLeast(1); val d2 = (sr * 0.074).toInt().coerceAtLeast(1); var lp = 0.0
        for (i in 0 until nLen) { val dry = deep[i]; lp = lp*0.85 + dry*0.15; val body = (dry + lp*0.35)*(0.96 + 0.04*sin(2*PI*20*i/sr)); val r1 = if (i>=d1) (out[i-d1]/32768.0)*0.13 else 0.0; val r2 = if (i>=d2) deep[i-d2]*0.06 else 0.0; out[i] = (tanh((body+r1+r2)*1.38)*30000).toInt().coerceIn(-32767, 32767).toShort() }
        playShorts(out, sr); true
    }
    private suspend fun playShorts(s: ShortArray, sr: Int) {
        stopPlayback(); if (s.isEmpty()) return
        val tr = try { AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()).setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(sr).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()).setBufferSizeInBytes(s.size*2).setTransferMode(AudioTrack.MODE_STATIC).build() } catch (_: Exception) { return }
        activeTrack = tr
        try { tr.write(s, 0, s.size); tr.play(); delay((s.size * 1000L) / sr + 100L) } catch (_: Exception) {}
        finally { try { tr.stop(); tr.release() } catch (_: Exception) {}; if (activeTrack === tr) activeTrack = null }
    }
    private fun parseWavPcm16(b: ByteArray): Pair<ShortArray, Int>? {
        if (b.size < 44 || String(b, 0, 4, Charsets.US_ASCII) != "RIFF" || String(b, 8, 4, Charsets.US_ASCII) != "WAVE") return null
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN); var pos = 12; var sr = 22050; var ch = 1; var bits = 16; var ds = -1; var dl = 0
        while (pos + 8 <= b.size) { val id = String(b, pos, 4, Charsets.US_ASCII); val sz = bb.getInt(pos + 4); if (sz < 0 || pos + 8 + sz > b.size) break; if (id == "fmt " && sz >= 16) { ch = bb.getShort(pos+10).toInt().coerceAtLeast(1); sr = bb.getInt(pos+12).toInt().coerceAtLeast(8000); bits = bb.getShort(pos+22).toInt() } else if (id == "data") { ds = pos + 8; dl = sz; break }; pos += 8 + sz + (sz and 1) }
        if (ds < 0 || bits != 16 || dl < 2) return null; val fr = dl / (2 * ch); val m = ShortArray(fr); var off = ds
        for (i in 0 until fr) { var sum = 0; for (c in 0 until ch) { sum += bb.getShort(off).toInt(); off += 2 }; m[i] = (sum / ch).toShort() }
        return m to sr
    }
}