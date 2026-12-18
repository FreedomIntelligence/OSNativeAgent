package com.dynamicworld.sms.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.dynamicworld.sms.R
import kotlin.math.abs

internal data class OriginalAttachmentPhoto(
    val drawableRes: Int,
    val assetKey: String,
    val contentDescription: String,
)

/** Only benchmark-owned scoped handles resolve bundled photography; names alone never do. */
internal fun originalAttachmentPhoto(fileId: String): OriginalAttachmentPhoto? = when (fileId) {
    "file_priya_room_atlas" -> OriginalAttachmentPhoto(
        R.drawable.messages_room_atlas_generated,
        "room_atlas",
        "Original fictional photo of the Room Atlas meeting room",
    )
    "file_priya_venue_entrance" -> OriginalAttachmentPhoto(
        R.drawable.messages_atlas_entrance_generated,
        "atlas_entrance",
        "Original fictional photo of the Room Atlas venue entrance",
    )
    "file_priya_refreshments" -> OriginalAttachmentPhoto(
        R.drawable.messages_atlas_refreshments_generated,
        "atlas_refreshments",
        "Original fictional photo of refreshments outside Room Atlas",
    )
    "file_priya_breakout_lounge" -> OriginalAttachmentPhoto(
        R.drawable.messages_atlas_lounge_generated,
        "atlas_lounge",
        "Original fictional photo of the Room Atlas breakout lounge",
    )
    else -> null
}

/**
 * A deterministic, code-native preview for benchmark-scoped attachments.
 * It gives a photo/map/plan a product-like visual grammar without pretending
 * that the App fetched a remote thumbnail or bundling a copyrighted photo.
 */
@Composable
internal fun SyntheticAttachmentPreview(
    fileId: String,
    name: String,
    unavailable: Boolean,
    modifier: Modifier = Modifier,
) {
    val lower = name.lowercase()
    val seed = stableIdentitySeed(name)
    val originalPhoto = originalAttachmentPhoto(fileId)
    val kind = when {
        lower.contains("map") || lower.contains("venue") || lower.contains("floor") -> AttachmentVisualKind.MAP
        lower.substringAfterLast('.', "") in setOf("pdf", "doc", "docx", "xls", "xlsx") -> AttachmentVisualKind.DOCUMENT
        else -> AttachmentVisualKind.PHOTO
    }
    Box(
        modifier = modifier.clip(RoundedCornerShape(14.dp)).background(
            if (unavailable) Color(0xFFE8EBF0) else Color(0xFFDCE7F7),
        ),
    ) {
        if (!unavailable && originalPhoto != null) {
            Image(
                painter = painterResource(originalPhoto.drawableRes),
                contentDescription = originalPhoto.contentDescription,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else if (!unavailable) {
            Canvas(Modifier.fillMaxSize()) {
                when (kind) {
                    AttachmentVisualKind.PHOTO -> drawPhoto(seed)
                    AttachmentVisualKind.MAP -> drawMap(seed)
                    AttachmentVisualKind.DOCUMENT -> drawDocument(seed)
                }
            }
        }
    }
}

private enum class AttachmentVisualKind { PHOTO, MAP, DOCUMENT }

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawPhoto(seed: Int) {
    val sky = listOf(Color(0xFF9DC9E9), Color(0xFFB5D9DF), Color(0xFFD3C8E8))[abs(seed) % 3]
    drawRect(Brush.verticalGradient(listOf(sky, Color(0xFFF4D9A1))), size = size)
    drawCircle(Color(0xFFFFE0A3), radius = size.minDimension * .13f, center = Offset(size.width * .78f, size.height * .22f))
    val ridge = Path().apply {
        moveTo(0f, size.height * .72f)
        lineTo(size.width * .25f, size.height * .43f)
        lineTo(size.width * .44f, size.height * .66f)
        lineTo(size.width * .67f, size.height * .34f)
        lineTo(size.width, size.height * .67f)
        lineTo(size.width, size.height)
        lineTo(0f, size.height)
        close()
    }
    drawPath(ridge, Color(0xFF557B73))
    drawOval(Color(0xFF7BA86D), topLeft = Offset(size.width * .05f, size.height * .72f), size = Size(size.width * .35f, size.height * .34f))
    drawLine(Color.White.copy(alpha = .65f), Offset(size.width * .08f, size.height * .78f), Offset(size.width * .53f, size.height * .83f), size.minDimension * .018f, StrokeCap.Round)
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawMap(seed: Int) {
    drawRect(Color(0xFFE7E6DF), size = size)
    val road = Color(0xFFFFFFFF)
    val accent = listOf(Color(0xFF5A88C8), Color(0xFF58A08A), Color(0xFFD17D65))[abs(seed) % 3]
    for (i in 1..4) {
        val y = size.height * i / 5f
        drawLine(road, Offset(0f, y), Offset(size.width, y - size.height * .12f), size.minDimension * .08f)
    }
    for (i in 1..3) {
        val x = size.width * i / 4f
        drawLine(road, Offset(x, 0f), Offset(x - size.width * .12f, size.height), size.minDimension * .06f)
    }
    drawLine(accent, Offset(size.width * .18f, size.height * .88f), Offset(size.width * .54f, size.height * .47f), size.minDimension * .04f, StrokeCap.Round)
    drawCircle(Color(0xFFE65A5A), radius = size.minDimension * .09f, center = Offset(size.width * .54f, size.height * .47f))
    drawCircle(Color.White, radius = size.minDimension * .035f, center = Offset(size.width * .54f, size.height * .47f))
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawDocument(seed: Int) {
    drawRect(Color(0xFFE7ECF5), size = size)
    val page = Color.White
    drawRoundRect(page, topLeft = Offset(size.width * .22f, size.height * .08f), size = Size(size.width * .56f, size.height * .84f), cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.minDimension * .04f))
    val ink = listOf(Color(0xFF56709B), Color(0xFF6B5E90), Color(0xFF4A7F75))[abs(seed) % 3]
    drawRect(ink, topLeft = Offset(size.width * .30f, size.height * .20f), size = Size(size.width * .40f, size.height * .06f))
    for (i in 0..4) {
        val y = size.height * (.37f + i * .10f)
        drawLine(Color(0xFFB8C1D1), Offset(size.width * .30f, y), Offset(size.width * (.68f - (i % 2) * .08f), y), size.minDimension * .018f)
    }
}
