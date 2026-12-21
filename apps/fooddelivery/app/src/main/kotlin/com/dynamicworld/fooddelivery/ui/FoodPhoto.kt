package com.dynamicworld.fooddelivery.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.dynamicworld.fooddelivery.R

/** The same bundled visual and honest label are used on every product surface. */
@Composable
internal fun FoodPhoto(
    @DrawableRes resource: Int,
    name: String,
    modifier: Modifier = Modifier,
    showCaption: Boolean = true,
) {
    val unavailable = resource == R.drawable.food_photo_unavailable
    val caption = if (unavailable) "Photo unavailable" else "Serving suggestion"
    Box(modifier.background(Color(0xFFF1F3EE))) {
        Image(
            painter = painterResource(resource),
            contentDescription = "$name · $caption",
            contentScale = if (unavailable) ContentScale.Fit else ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        if (showCaption) {
            Surface(
                modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp),
                shape = RoundedCornerShape(5.dp),
                color = Color.White.copy(alpha = 0.92f),
            ) {
                Text(caption, style = MaterialTheme.typography.labelSmall, color = Color(0xFF394536),
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp))
            }
        }
    }
}
