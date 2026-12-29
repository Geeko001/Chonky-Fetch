package com.dm.app

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.ExperimentalAnimationApi
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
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
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text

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

/** Exact state-to-asset mapping; all art comes from drawable-nodpi. */
private fun chonkuArtFor(status: String, isProbing: Boolean): Pair<Int, String> = when {
    status == "empty" -> R.drawable.chonku_empty_bowl to "Chonku's empty bowl"
    status == "failed" || status == "error" -> R.drawable.chonku_headshake to "Chonku says something went wrong"
    status == "completed" -> R.drawable.chonku_happy to "Happy Chonku, file saved"
    status == "downloading" -> R.drawable.chonku_eating to "Chonku eating chunks"
    status == "paused" -> R.drawable.chonku_loaf to "Chonku loafing, paused"
    status == "interrupted" -> R.drawable.chonku_sleeping to "Chonku waiting for the network"
    isProbing || status == "queued" || status == "pending" -> R.drawable.chonku_sniffing to "Chonku checking the link"
    else -> R.drawable.chonku_sniffing to "Chonku ready"
}

@Composable
fun ChonkuStateArt(
    status: String,
    isProbing: Boolean,
    pausedByLimit: Boolean,
    verifiedDone: Boolean,
    reducedMotion: Boolean,
    size: Dp = 170.dp,
) {
    val effectiveStatus = if (pausedByLimit && status == "downloading") "interrupted" else status
    val (art, description) = chonkuArtFor(effectiveStatus, isProbing)
    val bob = if (reducedMotion) 0f else {
        val transition = rememberInfiniteTransition(label = "chonku bob")
        transition.animateFloat(
            initialValue = -3f,
            targetValue = 3f,
            animationSpec = infiniteRepeatable(tween(1500, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "bob offset",
        ).value
    }
    val scale = if (reducedMotion) 1f else {
        val transition = rememberInfiniteTransition(label = "chonku breath")
        transition.animateFloat(
            initialValue = 1f,
            targetValue = 1.025f,
            animationSpec = infiniteRepeatable(tween(1400, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "breath scale",
        ).value
    }
    Image(
        painter = painterResource(art),
        contentDescription = description,
        modifier = Modifier.size(size).graphicsLayer { translationY = bob; scaleX = scale; scaleY = scale },
    )
}

/** Card-sized Chonku with transform-only float/bob, breathing and bounded scroll parallax. */
@Composable
fun ChonkuCardArt(
    status: String,
    reducedMotion: Boolean,
    parallaxDp: Float = 0f,
    size: Dp = 64.dp,
) {
    val (art, description) = chonkuArtFor(status, false)
    val period = if (status == "downloading") 1100 else 1700
    val bob = if (reducedMotion) 0f else {
        val transition = rememberInfiniteTransition(label = "card bob")
        transition.animateFloat(
            initialValue = -2.5f,
            targetValue = 2.5f,
            animationSpec = infiniteRepeatable(tween(period, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "card bob offset",
        ).value
    }
    val scale = if (reducedMotion) 1f else {
        val transition = rememberInfiniteTransition(label = "card breath")
        transition.animateFloat(
            initialValue = 1f,
            targetValue = 1.02f,
            animationSpec = infiniteRepeatable(tween(1600, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "card breath scale",
        ).value
    }
    val parallaxPx = with(LocalDensity.current) { parallaxDp.coerceIn(-6f, 6f).dp.toPx() }
    Image(
        painter = painterResource(art),
        contentDescription = description,
        modifier = Modifier.size(size).graphicsLayer {
            translationY = bob + parallaxPx
            scaleX = scale
            scaleY = scale
        },
    )
}

/** Text morph: status labels crossfade + softly scale instead of snapping. */
@OptIn(ExperimentalAnimationApi::class)
@Composable
fun MorphingStatusText(text: String, color: Color, style: TextStyle, reducedMotion: Boolean) {
    AnimatedContent(
        targetState = text,
        transitionSpec = {
            (fadeIn(tween(180)) + scaleIn(initialScale = 0.94f, animationSpec = tween(180))) togetherWith
                (fadeOut(tween(140)) + scaleOut(targetScale = 0.96f, animationSpec = tween(140)))
        },
        label = "status morph",
    ) { target ->
        Text(target, color = color, style = style)
    }
}

/** Odometer: changing characters roll vertically digit by digit. */
@OptIn(ExperimentalAnimationApi::class)
@Composable
fun OdometerNumber(text: String, color: Color, style: TextStyle, reducedMotion: Boolean) {
    if (reducedMotion) {
        Text(text, color = color, style = style)
        return
    }
    androidx.compose.foundation.layout.Row {
        text.forEachIndexed { index, ch ->
            AnimatedContent(
                targetState = ch,
                transitionSpec = {
                    (fadeIn(tween(160)) + slideInVertically { it / 2 }) togetherWith
                        (fadeOut(tween(140)) + slideOutVertically { -it / 2 })
                },
                label = "odometer $index",
            ) { char -> Text(char.toString(), color = color, style = style) }
        }
    }
}

/** Ring to checkbox: progress ring closes, then a check scales in on completion. */
@OptIn(ExperimentalAnimationApi::class)
@Composable
fun CompletionRing(progress: Float, done: Boolean, reducedMotion: Boolean, size: Dp = 26.dp) {
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        androidx.compose.material3.CircularProgressIndicator(
            progress = { if (done) 1f else progress.coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxSize(),
            color = if (done) Color(0xFF5FA860) else Color(0xFFFF7A1A),
            strokeWidth = 2.5.dp,
            trackColor = Color(0xFFFF7A1A).copy(alpha = 0.22f),
        )
        AnimatedVisibility(
            visible = done,
            enter = if (reducedMotion) fadeIn() else fadeIn(tween(180)) + scaleIn(initialScale = 0.6f, animationSpec = tween(220)),
        ) {
            Text("✓", color = Color(0xFF5FA860), style = androidx.compose.ui.text.TextStyle(fontSize = 13.sp))
        }
    }
}

/** Squash and stretch on press: transform-only, never changes layout bounds. */
@Composable
fun squashOnPress(interaction: MutableInteractionSource, reducedMotion: Boolean): Modifier {
    val pressed by interaction.collectIsPressedAsState()
    val scale = animateFloatAsState(
        targetValue = if (pressed && !reducedMotion) 0.96f else 1f,
        animationSpec = tween(140, easing = FastOutSlowInEasing),
        label = "squash",
    ).value
    return Modifier.graphicsLayer { scaleX = 2f - scale; scaleY = scale }
}
