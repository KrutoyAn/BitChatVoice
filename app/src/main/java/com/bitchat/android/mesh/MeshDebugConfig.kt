package com.bitchat.android.mesh

/**
 * Debug config for mesh packet testing.
 * В релизе можно выключить через BuildConfig.DEBUG
 */
object MeshDebugConfig {
    var enabled: Boolean = false          // включить/выключить debug режим
    var playbackThreshold: Int = 30    // TTL-порог для проигрывания пакета
    var voiceTtl: Int = 3             // TTL для голосовых пакетов
}