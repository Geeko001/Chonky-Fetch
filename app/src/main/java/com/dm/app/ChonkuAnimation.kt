package com.dm.app

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Breathing belly frames driven by transfer progress; isolated so only this box recomposes per frame. */
@Composable
fun ChonkuBelly(progress: Float, reducedMotion: Boolean, size: Dp = 120.dp) {
    val belly = when {
        progress < 0.25f -> R.drawable.chonku_belly_1
        progress < 0.50f -> R.drawable.chonku_belly_2
        progress < 0.75f -> R.drawable.chonku_belly_3
        else -> R.drawable.chonku_belly_4
    }
    val scale = if (reducedMotion) 1f else {
        val transition = rememberInfiniteTransition(label = "belly breathing")
        val animated by transition.animateFloat(
            initialValue = 1f,
            targetValue = 1.03f,
            animationSpec = infiniteRepeatable(
                animation = tween(800, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "belly scale",
        )
        animated
    }
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        Crossfade(targetState = belly, label = "belly frame") { resource ->
            Image(
                painter = painterResource(resource),
                contentDescription = "Chonku growing with progress",
                modifier = Modifier.fillMaxSize().graphicsLayer { scaleX = scale; scaleY = scale },
            )
        }
    }
}

/** 8-12 low-alpha chunk cubes falling with slight rotation and sway behind content. */
@Composable
fun FallingChunks(reducedMotion: Boolean, count: Int = 10) {
    if (reducedMotion) return
    val transition = rememberInfiniteTransition(label = "falling chunks")
    Box(Modifier.fillMaxSize()) {
        repeat(count.coerceIn(8, 12)) { index ->
            val travel by transition.animateFloat(
                initialValue = -0.15f,
                targetValue = 1.15f,
                animationSpec = infiniteRepeatable(
                    animation = tween(2200 + (index % 4) * 320, delayMillis = index * 170, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "chunk fall $index",
            )
            val sway by transition.animateFloat(
                initialValue = -12f,
                targetValue = 12f,
                animationSpec = infiniteRepeatable(
                    animation = tween(1600 + (index % 3) * 250, easing = LinearEasing),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "chunk sway $index",
            )
            val rotation by transition.animateFloat(
                initialValue = -18f,
                targetValue = 18f,
                animationSpec = infiniteRepeatable(
                    animation = tween(1900, easing = LinearEasing),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "chunk rotation $index",
            )
            Image(
                painter = painterResource(R.drawable.chunk_cube),
                contentDescription = null,
                modifier = Modifier
                    .size(22.dp)
                    .align(Alignment.TopCenter)
                    .graphicsLayer {
                        translationY = travel * 900f
                        translationX = sway + (index - count / 2) * 34f
                        rotationZ = rotation
                        alpha = 0.24f
                    },
            )
        }
    }
}

/** Short headshake on an unsupported or refused link (-6 -> 6 -> 0 degrees, 300 ms). */
@Composable
fun ChonkuHeadshake(trigger: Int, reducedMotion: Boolean, size: Dp = 120.dp) {
    val angle = remember { Animatable(0f) }
    LaunchedEffect(trigger, reducedMotion) {
        if (trigger > 0 && !reducedMotion) {
            angle.snapTo(0f)
            angle.animateTo(-6f, tween(100))
            angle.animateTo(6f, tween(120))
            angle.animateTo(0f, tween(80))
        }
    }
    Image(
        painter = painterResource(R.drawable.chonku_headshake),
        contentDescription = "Chonku says this is not a direct file",
        modifier = Modifier.size(size).graphicsLayer { rotationZ = angle.value },
    )
}

/** Single state-to-art mapping used by details and cards; all art from drawable-nodpi. */
@Composable
fun ChonkuStateArt(
    status: String,
    isProbing: Boolean,
    pausedByLimit: Boolean,
    verifiedDone: Boolean,
    reducedMotion: Boolean,
    size: Dp = 170.dp,
) {
    when {
        isProbing -> Image(
            painter = painterResource(R.drawable.chonku_sniffing),
            contentDescription = "Chonku checking the link",
            modifier = Modifier.size(size),
        )
        status == "downloading" -> Image(
            painter = painterResource(R.drawable.chonku_eating),
            contentDescription = "Chonku eating chunks",
            modifier = Modifier.size(size),
        )
        pausedByLimit || status == "empty" -> Image(
            painter = painterResource(R.drawable.chonku_sleeping),
            contentDescription = "Chonku resting",
            modifier = Modifier.size(size),
        )
        status == "paused" -> Image(
            painter = painterResource(R.drawable.chonku_loaf),
            contentDescription = "Chonku loafing, paused",
            modifier = Modifier.size(size),
        )
        status == "interrupted" || status == "failed" -> Image(
            painter = painterResource(R.drawable.chonku_empty_bowl),
            contentDescription = "Chonku's empty bowl",
            modifier = Modifier.size(size),
        )
        status == "completed" && verifiedDone -> Image(
            painter = painterResource(R.drawable.chonku_happy),
            contentDescription = "Happy Chonku, file saved",
            modifier = Modifier.size(size),
        )
        status == "completed" -> Image(
            painter = painterResource(R.drawable.chonku_sniffing),
            contentDescription = "Chonku finishing publication",
            modifier = Modifier.size(size),
        )
        else -> Image(
            painter = painterResource(R.drawable.chonku_header),
            contentDescription = "Chonku ready",
            modifier = Modifier.size(size),
        )
    }
}
