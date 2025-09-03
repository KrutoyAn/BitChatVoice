package com.bitchat.android.protocol

import android.util.Log
import java.nio.ByteBuffer

data class VoiceFrame(
    val seq: Int,
    val data: ByteArray
) {
    fun toBytes(): ByteArray {
        val bb = ByteBuffer.allocate(4 + data.size)
        bb.putInt(seq)
        bb.put(data)
        return bb.array()
    }

    companion object {
        fun fromBytes(bytes: ByteArray): VoiceFrame {
            val bb = ByteBuffer.wrap(bytes)
            val seq = bb.int
            val rest = ByteArray(bb.remaining())
            bb.get(rest)
            Log.d("VoiceRadio", "VoiceFrame.fromBytes: seq=$seq, dataSize=${rest.size}")
            return VoiceFrame(seq = seq, data = rest)
        }
    }
}
