@file:OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.stream

import androidx.tv.material3.Text
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage

@Composable
internal fun TitleFillLoading(
    logo: String?,
    title: String,
    detail: String,
    status: String?,
    starting: Boolean,
) {
    val fill = remember(title) { Animatable(0.08f) }
    LaunchedEffect(title, starting) {
        fill.animateTo(if (starting) 1f else 0.92f, tween(if (starting) 350 else 14000))
    }
    var logoReady by remember(logo) { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
            listOf(Color.Black.copy(alpha = .64f), Color.Black.copy(alpha = .88f))
        )))
        val logoHeight = minOf(maxHeight * .19f, 112.dp)
        val reveal = Modifier.graphicsLayer {
            compositingStrategy = CompositingStrategy.Offscreen
        }.drawWithContent {
            drawContent()
            val edge = size.width * fill.value
            drawRect(
                Color.Black.copy(alpha = .27f), Offset(edge, 0f),
                Size(size.width - edge, size.height), blendMode = BlendMode.DstIn
            )
        }
        Column(
            Modifier.fillMaxWidth(.84f),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                if (!logoReady) Text(
                    title, modifier = reveal, color = Color.White, fontSize = 32.sp,
                    lineHeight = 38.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                if (!logo.isNullOrBlank()) AsyncImage(
                    model = logo, contentDescription = title, contentScale = ContentScale.Fit,
                    modifier = Modifier.widthIn(max = 340.dp).fillMaxWidth().height(logoHeight).then(reveal),
                    onSuccess = { logoReady = true },
                    onError = { logoReady = false },
                )
            }
            if (detail.isNotBlank()) Text(
                detail, color = Color.White.copy(alpha = .86f), fontSize = 15.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (!status.isNullOrBlank()) Text(
                status, color = Color.White.copy(alpha = .68f), fontSize = 13.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
