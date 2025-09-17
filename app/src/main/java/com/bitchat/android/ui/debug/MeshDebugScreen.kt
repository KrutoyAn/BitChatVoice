package com.bitchat.android.ui.debug

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.bitchat.android.mesh.MeshDebugConfig

@Composable
fun MeshDebugScreen() {
    var enabled by remember { mutableStateOf(MeshDebugConfig.enabled) }
    var threshold by remember { mutableStateOf(MeshDebugConfig.playbackThreshold) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        Row {
            Checkbox(
                checked = enabled,
                onCheckedChange = {
                    enabled = it
                    MeshDebugConfig.enabled = it
                }
            )
            Text("Enable Mesh Debug Mode")
        }

        Spacer(modifier = Modifier.height(16.dp))

        Text("Playback threshold: $threshold hops")

        Slider(
            value = threshold.toFloat(),
            onValueChange = {
                threshold = it.toInt()
                MeshDebugConfig.playbackThreshold = threshold
            },
            valueRange = 1f..30f
        )
    }
}
