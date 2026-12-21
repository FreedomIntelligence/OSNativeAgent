package com.phoneuse.mweibo.ui.components

import android.content.res.AssetFileDescriptor
import android.media.MediaPlayer
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.phoneuse.mweibo.ui.theme.WeiboColors
import kotlinx.coroutines.delay

private fun formatTime(ms: Int): String {
    val totalSeconds = ms / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "%02d:%02d".format(minutes, seconds)
}

@Composable
fun WeiboVideoPlayer(
    videoAsset: String = "videos/sample.mp4",
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var isPlaying by remember { mutableStateOf(false) }
    var isPrepared by remember { mutableStateOf(false) }
    var currentPosition by remember { mutableStateOf(0) }
    var duration by remember { mutableStateOf(0) }
    val mediaPlayer = remember { MediaPlayer() }

    LaunchedEffect(isPlaying, isPrepared) {
        while (isPlaying && isPrepared) {
            try {
                currentPosition = mediaPlayer.currentPosition
                duration = mediaPlayer.duration
            } catch (_: Exception) {}
            delay(500L)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            try { mediaPlayer.stop(); mediaPlayer.release() } catch (_: Exception) {}
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .background(Color.Black),
        contentAlignment = Alignment.Center
    ) {
        AndroidView(
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            try {
                                mediaPlayer.reset()
                                val afd: AssetFileDescriptor = ctx.assets.openFd(videoAsset)
                                mediaPlayer.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                                afd.close()
                                mediaPlayer.setDisplay(holder)
                                mediaPlayer.isLooping = true
                                mediaPlayer.setOnPreparedListener {
                                    isPrepared = true
                                    duration = mediaPlayer.duration
                                    mediaPlayer.start()
                                    isPlaying = true
                                }
                                mediaPlayer.prepareAsync()
                            } catch (e: Exception) { e.printStackTrace() }
                        }
                        override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) {}
                        override fun surfaceDestroyed(h: SurfaceHolder) {
                            try { mediaPlayer.setDisplay(null) } catch (_: Exception) {}
                        }
                    })
                }
            },
            modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f)
        )

        // Tap to toggle play/pause
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() }
                ) {
                    if (isPrepared) {
                        if (isPlaying) { mediaPlayer.pause(); isPlaying = false }
                        else { mediaPlayer.start(); isPlaying = true }
                    }
                }
        )

        // Center play icon when paused
        if (!isPlaying && isPrepared) {
            Box(
                modifier = Modifier.size(52.dp).background(Color.Black.copy(alpha = 0.5f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.PlayArrow, "播放", tint = Color.White, modifier = Modifier.size(36.dp))
            }
        }

        // Bottom progress bar
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.5f))
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = {
                    if (isPrepared) {
                        if (isPlaying) { mediaPlayer.pause(); isPlaying = false }
                        else { mediaPlayer.start(); isPlaying = true }
                    }
                },
                modifier = Modifier.size(28.dp)
            ) {
                Icon(
                    if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                    if (isPlaying) "暂停" else "播放",
                    tint = Color.White, modifier = Modifier.size(20.dp)
                )
            }
            Text(formatTime(currentPosition), color = Color.White, fontSize = 10.sp)
            val sliderVal = if (duration > 0) currentPosition.toFloat() / duration else 0f
            Slider(
                value = sliderVal,
                onValueChange = { currentPosition = (it * duration).toInt() },
                onValueChangeFinished = { try { mediaPlayer.seekTo(currentPosition) } catch (_: Exception) {} },
                modifier = Modifier.weight(1f).height(20.dp),
                colors = SliderDefaults.colors(
                    thumbColor = WeiboColors.Primary,
                    activeTrackColor = WeiboColors.Primary,
                    inactiveTrackColor = Color.White.copy(alpha = 0.3f)
                )
            )
            Text(formatTime(duration), color = Color.White, fontSize = 10.sp)
        }
    }
}
