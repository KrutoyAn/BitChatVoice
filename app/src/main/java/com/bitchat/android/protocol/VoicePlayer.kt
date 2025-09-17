package com.bitchat.android.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlinx.coroutines.*
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.atomic.AtomicBoolean

class VoicePlayer {
    private val scope = CoroutineScope(Dispatchers.Default)
    private var track: AudioTrack? = null
    private val started = AtomicBoolean(false)

    // Упорядочивание по seq с небольшим джиттер-буфером
    private val buffer = ConcurrentSkipListMap<Int, ByteArray>()
    private var nextSeq = 0
    private var pumpJob: Job? = null

    private val sampleRate = 8000

    fun start(coroutineScope: CoroutineScope) {
        Log.d("VoicePlayer","start() called")
        if (started.getAndSet(true)) return
        ensureTrack()
        nextSeq = 0
        pumpJob = coroutineScope.launch(Dispatchers.Default) {
            while (isActive) {
                val data = buffer.remove(nextSeq)
                if (data != null) {
                    val pcm = MuLaw.decodeMuLawToPcm16le(data)
                    track?.write(pcm, 0, pcm.size)
                    nextSeq++
                } else {
                    delay(4) //  догоняем сеть?
                }
            }
        }
    }
    fun start() = start(this.scope)

    /**
     * Просто декодирует и сразу пишет в AudioTrack.
     * Используйте, если порядковый номер уже не важен.
     */
    fun play(muLawData: ByteArray) {
        if (!started.get()) return
        val pcm = MuLaw.decodeMuLawToPcm16le(muLawData)
        track?.write(pcm, 0, pcm.size)
    }

    fun stop() {
        started.set(false)
        pumpJob?.cancel()
        pumpJob = null
        try { track?.stop() } catch (_: Throwable) {}
        try { track?.release() } catch (_: Throwable) {}
        track = null
        buffer.clear()
    }

    fun enqueue(seq: Int, muLawData: ByteArray) {
        if (!started.get()) return
        // защищаемся от переполнений очереди
        if (buffer.size > 5) { // примернно4 сек при 20мс
            // дропаем всё до текущего и начинаем с этого seq
            buffer.clear()
            nextSeq = seq
        }
        buffer[seq] = muLawData
    }

    private fun ensureTrack() {
        if (track != null) return
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track?.play()
    }
}
