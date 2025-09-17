package com.bitchat.android.util

import com.bitchat.android.audio.VoicePlayer
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.ConcurrentSkipListMap

class VoiceJitterBuffer(
    private val voicePlayer: VoicePlayer,
    private val scope: CoroutineScope,
    private val bufferMs: Long = 20
) {
    private val buffer = ConcurrentSkipListMap<Int, ByteArray>()
    private var nextSeq = 0
    private var job: Job? = null

    init {
        job = scope.launch {
            while (isActive) {
                val data = buffer.remove(nextSeq)
                if (data != null) {
                    voicePlayer.play(data)
                    nextSeq++
                } else {
                    delay(1)
                }
            }
        }
    }

    fun addPacket(seq: Int, data: ByteArray) {
        buffer[seq] = data
    }

    fun stop() {
        job?.cancel()
        buffer.clear()
        nextSeq = 0
    }
}