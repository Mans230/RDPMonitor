package io.github.mans230.rdpmonitor.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.mans230.rdpmonitor.ui.theme.*

/**
 * A finite shimmer sweep. It deliberately stops after three passes: repeated loading still shows
 * a skeleton, while Compose tests and reduced-motion sessions never wait on an endless clock.
 */
@Composable fun ShimmerBox(modifier: Modifier = Modifier, shape: Shape = RoundedCornerShape(LiquidRadius.Field)) {
    val motion = LocalMotionEnabled.current
    val dark = LocalDarkAppearance.current
    val phase = remember { Animatable(0f) }
    LaunchedEffect(motion) {
        if (!motion) { phase.snapTo(0f); return@LaunchedEffect }
        repeat(3) {
            phase.snapTo(0f)
            phase.animateTo(1f, tween(900, easing = LinearEasing))
        }
    }
    val base = if (dark) Color.White.copy(alpha = .06f) else Color(0xFF1A1D1B).copy(alpha = .06f)
    val shine = if (dark) Color.White.copy(alpha = .13f) else Color.White.copy(alpha = .72f)
    Box(modifier.clip(shape).background(base)) {
        Canvas(Modifier.matchParentSize()) {
            val progress = phase.value
            if (progress <= 0f) return@Canvas
            val band = size.width * .55f
            val start = -band + (size.width + band * 2f) * progress
            drawRect(Brush.linearGradient(
                colors = listOf(Color.Transparent, shine, Color.Transparent),
                start = Offset(start, 0f), end = Offset(start + band, 0f)))
        }
    }
}

@Composable fun SkeletonLine(modifier: Modifier = Modifier, width: Float = 1f, height: Dp = 12.dp) {
    Box(Modifier.fillMaxWidth()) {
        ShimmerBox(Modifier.fillMaxWidth(width.coerceIn(0f, 1f)).height(height))
    }
}

/** The shared loading placeholder for a document or list that has no readings yet. */
@Composable fun LoadingSkeleton(modifier: Modifier = Modifier, lines: Int = 3) {
    val widths = listOf(1f, .86f, .62f, .74f)
    Column(modifier.fillMaxWidth().semantics {
        contentDescription = "Loading"
        stateDescription = "Loading"
    }.testTag("loading-skeleton"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        repeat(lines.coerceAtLeast(1)) { index ->
            SkeletonLine(width = widths[index % widths.size], height = if (index == 0) 14.dp else 11.dp)
        }
    }
}

/** Replaces the old 2dp indeterminate line while a page-level document list is loading. */
@Composable fun LoadingStrip(modifier: Modifier = Modifier) {
    ShimmerBox(modifier.fillMaxWidth().height(6.dp).semantics {
        progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
        stateDescription = "Loading"
    }.testTag("loading-strip"), shape = RoundedCornerShape(50))
}

@Composable fun SkeletonRow(modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        ShimmerBox(Modifier.size(32.dp), shape = RoundedCornerShape(LiquidRadius.Field))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SkeletonLine(width = .72f, height = 12.dp)
            SkeletonLine(width = .46f, height = 9.dp)
        }
    }
}

@Composable fun LoadingList(modifier: Modifier = Modifier, rows: Int = 4) {
    Column(modifier.fillMaxWidth().semantics { contentDescription = "Loading" }.testTag("loading-list")) {
        repeat(rows.coerceAtLeast(1)) { SkeletonRow() }
    }
}
