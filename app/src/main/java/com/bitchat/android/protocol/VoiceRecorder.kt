package com.bitchat.android.audio

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.ln

class VoiceRecorder(
    private val onFrame: (ByteArray /* muLaw */) -> Unit
) {
    private var audioRecord: AudioRecord? = null
    private var job: Job? = null

    // 8kHz, mono, 16-bit
    private val sampleRate = 8000
    private val channel = AudioFormat.CHANNEL_IN_MONO
    private val format = AudioFormat.ENCODING_PCM_16BIT

    // 20ms кадр: 8000 * 0.02 = 160 сэмплов (по 2 байта = 320 байт PCM)
    private val frameSamples = 160
    private val framePcmBytes = frameSamples * 2

    fun start(scope: CoroutineScope) {
        if (job != null) return
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channel, format)
        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate, channel, format,
            minBuf.coerceAtLeast(framePcmBytes * 4)
        )
        audioRecord?.startRecording()

        job = scope.launch(Dispatchers.Default) {
            val pcmBuf = ByteArray(framePcmBytes)
            while (isActive) {
                val read = audioRecord?.read(pcmBuf, 0, pcmBuf.size) ?: 0
                if (read == pcmBuf.size) {
                    val mu = MuLaw.encodePcm16leToMuLaw(pcmBuf)
                    onFrame(mu)
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        audioRecord?.stop()
        audioRecord?.release()
        audioRecord = null
    }
}

object MuLaw {
    private const val BIAS = 0x84
    private const val CLIP = 32635

    fun encodePcm16leToMuLaw(pcm: ByteArray): ByteArray {
        val out = ByteArray(pcm.size / 2)
        var j = 0
        for (i in 0 until pcm.size step 2) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            var sample = (hi shl 8) or lo
            if (sample < 0) sample = sample or -0x10000

            out[j++] = linearToMuLaw(sample).toByte()
        }
        return out
    }

    fun decodeMuLawToPcm16le(mu: ByteArray): ByteArray {
        val out = ByteArray(mu.size * 2)
        var j = 0
        for (b in mu) {
            val s = muLawToLinear(b.toInt() and 0xFF)
            out[j++] = (s and 0xFF).toByte()
            out[j++] = ((s ushr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun linearToMuLaw(sampleIn: Int): Int {
        var sample = sampleIn
        val sign = (sample shr 8) and 0x80
        if (sign != 0) sample = -sample
        if (sample > CLIP) sample = CLIP
        sample += BIAS
        val exponent = ln(sample.toDouble() / 256.0) / ln(2.0)
        val exp = exponent.toInt().coerceIn(0, 7)
        val mantissa = (sample shr (exp + 3)) and 0x0F
        var mu = (exp shl 4) or mantissa
        mu = mu xor 0xFF
        mu = mu or sign
        return mu and 0xFF
    }

    private fun muLawToLinear(muIn: Int): Int {
        var mu = muIn
        mu = mu xor 0xFF
        val sign = mu and 0x80
        val exp = (mu shr 4) and 0x07
        val mantissa = mu and 0x0F
        var sample = ((mantissa shl 3) + 0x84) shl exp
        sample -= 0x84
        return if (sign != 0) -sample else sample
    }
}
