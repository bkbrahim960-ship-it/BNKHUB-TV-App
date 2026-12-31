package com.nuvio.tv.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import com.nuvio.tv.core.audio.BnkHubUiSoundHooks
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.nuvio.tv.R

private val BnkhubBgDark = Color(0xFF000000)
private val BnkhubBgMid = Color(0xFF0A020D)
private val BnkhubMagenta = Color(0xFFD927BC)
private val BnkhubMagentaGlow = Color(0xFFFF5CE1)
private val BnkhubViolet = Color(0xFF9E188B)

@Composable
fun StartupSplashScreen(
    profileColorHex: String?,
    profileBackgroundUrl: String?,
    backgroundCacheKey: String? = null,
    skipGradient: Boolean = false,
    brandWordmarkRes: Int? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        entered = true
        BnkHubUiSoundHooks.startup(context)
    }
    DisposableEffect(Unit) {
        onDispose { BnkHubUiSoundHooks.stopStartup() }
    }

    val transition = rememberInfiniteTransition(label = "bnkhubSplashPulse")
    val glowPulse by transition.animateFloat(
        initialValue = 0.86f,
        targetValue = 1.12f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "glowPulse"
    )
    val barProgress by transition.animateFloat(
        initialValue = -0.55f,
        targetValue = 1.15f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1350, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "barProgress"
    )

    val logoScale by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (entered) 1f else 0.86f,
        animationSpec = tween(durationMillis = 620, easing = FastOutSlowInEasing),
        label = "logoScale"
    )
    val logoAlpha by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = tween(durationMillis = 520, easing = FastOutSlowInEasing),
        label = "logoAlpha"
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(BnkhubBgDark)
    ) {
        if (!profileBackgroundUrl.isNullOrBlank()) {
            val imageData: Any = if (profileBackgroundUrl.startsWith("file:")) {
                java.io.File(java.net.URI(profileBackgroundUrl))
            } else {
                profileBackgroundUrl
            }
            val request = ImageRequest.Builder(LocalContext.current)
                .data(imageData)
                .crossfade(false)
            if (backgroundCacheKey != null) {
                request.memoryCacheKey(backgroundCacheKey)
                    .diskCacheKey(backgroundCacheKey)
                    .placeholderMemoryCacheKey(backgroundCacheKey)
            }
            AsyncImage(
                model = request.build(),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop
            )
            // Keep a soft dark purple veil so the BNKHUB logo stays sharp and glowing
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colorStops = arrayOf(
                                0f to BnkhubBgDark.copy(alpha = 0.65f),
                                0.5f to BnkhubBgMid.copy(alpha = 0.55f),
                                1f to BnkhubBgDark.copy(alpha = 0.85f)
                            )
                        )
                    )
            )
        } else if (!skipGradient) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                    .background(
                        brush = Brush.verticalGradient(
                            colorStops = arrayOf(
                                0f to BnkhubBgDark,
                                0.45f to BnkhubBgMid,
                                1f to BnkhubBgDark
                            )
                        )
                    )
            )
            // Ambient central purple radial glow
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(560.dp)
                    .graphicsLayer {
                        scaleX = glowPulse
                        scaleY = glowPulse
                    }
                    .clip(CircleShape)
                    .background(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                BnkhubMagenta.copy(alpha = 0.34f),
                                BnkhubViolet.copy(alpha = 0.16f),
                                Color.Transparent
                            )
                        )
                    )
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    alpha = logoAlpha
                    scaleX = logoScale
                    scaleY = logoScale
                },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Box(contentAlignment = Alignment.Center) {
                // Soft glow behind the "hub" arc region of the wordmark
                Box(
                    modifier = Modifier
                        .size(210.dp)
                        .offset(x = 42.dp, y = (-26).dp)
                        .graphicsLayer {
                            scaleX = glowPulse
                            scaleY = glowPulse
                        }
                        .clip(CircleShape)
                        .background(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    BnkhubMagentaGlow.copy(alpha = 0.42f),
                                    BnkhubMagenta.copy(alpha = 0.14f),
                                    Color.Transparent
                                )
                            )
                        )
                )
                BrandWordmark(
                    modifier = Modifier.height(118.dp),
                    contentDescription = stringResource(R.string.app_name),
                    drawableOverride = brandWordmarkRes
                )
            }

            Spacer(modifier = Modifier.height(18.dp))

            Text(
                text = "STREAMING SANS LIMITES",
                color = Color.White.copy(alpha = 0.72f),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 3.2.sp,
                modifier = Modifier.alpha(0.9f)
            )

            Spacer(modifier = Modifier.height(34.dp))

            // Sleek glowing magenta indeterminate progress bar
            Box(
                modifier = Modifier
                    .width(200.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color.White.copy(alpha = 0.12f))
            ) {
                Box(
                    modifier = Modifier
                        .width(96.dp)
                        .height(4.dp)
                        .graphicsLayer {
                            translationX = barProgress * 200.dp.toPx()
                        }
                        .clip(RoundedCornerShape(50))
                        .background(
                            Brush.horizontalGradient(
                                listOf(
                                    Color.Transparent,
                                    BnkhubMagenta,
                                    BnkhubMagentaGlow,
                                    BnkhubMagenta,
                                    Color.Transparent
                                )
                            )
                        )
                )
            }
        }
    }
}
