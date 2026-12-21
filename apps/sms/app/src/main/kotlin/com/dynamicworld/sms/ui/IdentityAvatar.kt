package com.dynamicworld.sms.ui

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.dynamicworld.sms.contacts.SystemContact
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Deterministic synthetic portrait, deliberately not a copied person/photo.
 * A stable identity gets a recognizable visual mark without inventing a
 * network-backed avatar or shipping an unlicensed commercial screenshot.
 */
@Composable
internal fun SyntheticIdentityAvatar(
    identity: String,
    size: Dp = 54.dp,
    group: Boolean = false,
) {
    val seed = stableIdentitySeed(identity)
    val background = portraitPalette[abs(seed) % portraitPalette.size]
    Box(
        modifier = Modifier.size(size).clip(CircleShape).background(background),
    ) {
        Canvas(Modifier.size(size)) {
            val w = size.toPx()
            val center = w / 2f
            val skin = skinPalette[abs(seed / 7) % skinPalette.size]
            val hair = hairPalette[abs(seed / 13) % hairPalette.size]
            if (group) {
                drawCircle(Color.White.copy(alpha = 0.16f), radius = w * 0.34f, center = Offset(center * 0.66f, center * 0.68f))
                drawCircle(Color.White.copy(alpha = 0.16f), radius = w * 0.34f, center = Offset(center * 1.34f, center * 0.68f))
                drawCircle(Color.White.copy(alpha = 0.16f), radius = w * 0.34f, center = Offset(center, center * 1.28f))
                drawCircle(Color.White, radius = w * 0.19f, center = Offset(center * 0.66f, center * 0.68f))
                drawCircle(Color.White, radius = w * 0.19f, center = Offset(center * 1.34f, center * 0.68f))
                drawCircle(Color.White, radius = w * 0.19f, center = Offset(center, center * 1.28f))
                return@Canvas
            }
            drawOval(
                color = skin,
                topLeft = Offset(w * 0.30f, w * 0.26f),
                size = Size(w * 0.40f, w * 0.47f),
            )
            drawArc(
                color = hair,
                startAngle = 180f,
                sweepAngle = 180f,
                useCenter = true,
                topLeft = Offset(w * 0.26f, w * 0.18f),
                size = Size(w * 0.48f, w * 0.36f),
            )
            drawLine(Color(0xFF273248), Offset(w * 0.40f, w * 0.48f), Offset(w * 0.44f, w * 0.48f), w * 0.025f, StrokeCap.Round)
            drawLine(Color(0xFF273248), Offset(w * 0.56f, w * 0.48f), Offset(w * 0.60f, w * 0.48f), w * 0.025f, StrokeCap.Round)
            drawArc(Color(0xFF9A4F5B), 25f, 130f, false, Offset(w * 0.43f, w * 0.53f), Size(w * 0.14f, w * 0.08f), style = Stroke(w * 0.02f))
            val shoulders = Path().apply {
                moveTo(w * 0.20f, w)
                quadraticBezierTo(w * 0.24f, w * 0.68f, center, w * 0.68f)
                quadraticBezierTo(w * 0.76f, w * 0.68f, w * 0.80f, w)
                close()
            }
            drawPath(shoulders, Color.White.copy(alpha = 0.86f))
        }
    }
}

/**
 * Prefer the photo owned by Android ContactsProvider. A missing, unreadable,
 * or revoked thumbnail falls back to the deterministic identity mark without
 * inventing a remote avatar or copying a commercial App asset.
 */
@Composable
internal fun ContactIdentityAvatar(
    contact: SystemContact?,
    identity: String,
    size: Dp = 54.dp,
    group: Boolean = false,
) {
    if (group || contact?.photoThumbnailUri.isNullOrBlank()) {
        SyntheticIdentityAvatar(identity = identity, size = size, group = group)
        return
    }
    val context = LocalContext.current
    val photoUri = contact.photoThumbnailUri
    val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(
        initialValue = null,
        key1 = photoUri,
    ) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.openInputStream(Uri.parse(photoUri))?.use { stream ->
                    BitmapFactory.decodeStream(stream)?.asImageBitmap()
                }
            }.getOrNull()
        }
    }
    if (bitmap == null) {
        SyntheticIdentityAvatar(identity = identity, size = size)
    } else {
        Image(
            bitmap = bitmap!!,
            contentDescription = "Android contact photo for ${contact.displayName}",
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(size).clip(CircleShape)
                .testTag("android_contact_photo_${contact.contactId}"),
        )
    }
}

private val portraitPalette = listOf(
    Color(0xFFBDD8F4), Color(0xFFD8C7EE), Color(0xFFF3C7B7),
    Color(0xFFBDE3D2), Color(0xFFF1D99C), Color(0xFFC8D4E8),
)
private val skinPalette = listOf(Color(0xFFF4C7A1), Color(0xFFE7A978), Color(0xFFB86F4C), Color(0xFF8A523E))
private val hairPalette = listOf(Color(0xFF263548), Color(0xFF512D25), Color(0xFF8A5A35), Color(0xFF31313C))

internal fun stableIdentitySeed(value: String): Int = value.fold(17) { acc, char -> acc * 31 + char.code }
