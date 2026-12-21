package com.dynamicworld.smarthome.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import com.dynamicworld.smarthome.R

/** One publication-safe camera frame whose identity is derived from canonical event state. */
internal data class PorchCameraMedia(
    @param:DrawableRes val drawableRes: Int,
    val assetKey: String,
    val contentDescription: String,
)

/**
 * Resolve the camera frame without inventing identity recognition or recording history.
 * Unknown events retain the ordinary current porch view but use a neutral description.
 */
internal fun porchCameraMedia(lastEvent: String?): PorchCameraMedia {
    val event = lastEvent.orEmpty().trim().lowercase()
    return when {
        "person" in event -> PorchCameraMedia(
            drawableRes = R.drawable.smarthome_front_porch_person_generated,
            assetKey = "front_porch_person",
            contentDescription = "Doorbell camera still: person detected at the front porch",
        )
        "package" in event || "deliver" in event -> PorchCameraMedia(
            drawableRes = R.drawable.smarthome_front_porch_package_generated,
            assetKey = "front_porch_package",
            contentDescription = "Doorbell camera still: package delivered at the front porch",
        )
        else -> PorchCameraMedia(
            drawableRes = R.drawable.smarthome_front_porch_package_generated,
            assetKey = "front_porch_default",
            contentDescription = "Doorbell camera view of the front porch",
        )
    }
}

/** Original generated doorbell-camera photography with a restrained text-legibility scrim. */
@Composable
fun PorchCameraScene(lastEvent: String?, modifier: Modifier = Modifier) {
    val media = porchCameraMedia(lastEvent)
    Box(modifier) {
        Image(
            painter = painterResource(media.drawableRes),
            contentDescription = media.contentDescription,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    0.0f to Color(0x66000000),
                    0.30f to Color.Transparent,
                    0.64f to Color.Transparent,
                    1.0f to Color(0x88000000),
                )
            )
        )
    }
}
