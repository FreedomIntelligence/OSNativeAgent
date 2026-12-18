package com.dynamicworld.smarthome.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.dynamicworld.smarthome.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal fun cameraCaptureTime(value: Any?): String = (value as? Number)?.toLong()?.let {
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(it))
} ?: "No capture"

@Composable
internal fun CameraCaptureImage(mediaId: String?, modifier: Modifier = Modifier) {
    val resource = when (mediaId) {
        "porch_still_01" -> R.drawable.smarthome_front_porch_person_generated
        "porch_still_02" -> R.drawable.smarthome_front_porch_package_generated
        else -> null
    }
    if (resource != null) Image(
        painterResource(resource), contentDescription = "Camera event capture",
        contentScale = ContentScale.Fit, modifier = modifier,
    ) else Text("Capture unavailable", modifier = modifier)
}

@Composable
internal fun CameraCaptureDialog(event: Map<String, Any>?, cameraName: String, onClose: () -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(modifier = Modifier.fillMaxWidth().fillMaxHeight(0.9f)) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
                Text(cameraName, style = MaterialTheme.typography.titleLarge)
                Text("Motion detected")
                Text("Captured: ${cameraCaptureTime(event?.get("captured_at"))}")
                Text("Received: ${cameraCaptureTime(event?.get("received_at"))}")
                CameraCaptureImage(event?.get("media_id")?.toString(), Modifier.fillMaxWidth().weight(1f))
                Button(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text("Back to camera history") }
            }
        }
    }
}
