package com.example.ui.stats

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.domain.EloHistogramBucket
import com.example.domain.EloHistoryPoint
import com.example.domain.EraStatsRow
import com.example.domain.QuadrantTrackPoint
import com.example.domain.TasteQuadrant
import com.example.domain.WeeklyActivityBucket
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import com.example.ui.theme.StudioExtendedColors
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt

private fun tierColor(tier: Int, studio: StudioExtendedColors): Color = when (tier) {
    1 -> studio.emerald
    2 -> studio.sky
    3 -> studio.violet
    else -> studio.amber
}

@Composable
fun EloDistributionHistogramChart(
    buckets: List<EloHistogramBucket>,
    tierCutoffs: List<Int>,
    medianElo: Double,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    if (buckets.isEmpty()) return

    var selectedIdx by remember(buckets) { mutableStateOf<Int?>(null) }
    val selected = selectedIdx?.let { buckets.getOrNull(it) }
    val maxCount = remember(buckets) { buckets.maxOfOrNull { it.totalCount }?.coerceAtLeast(1) ?: 1 }
    val minRange = buckets.first().minElo.toFloat()
    val maxRange = buckets.last().maxElo.toFloat()
    val rangeSpan = (maxRange - minRange).coerceAtLeast(50f)

    Column(modifier = modifier.fillMaxWidth()) {
        if (selected != null) {
            Surface(
                color = studio.surfaceElevated,
                border = BorderStroke(1.dp, tierColor(selected.dominantTier, studio).copy(alpha = 0.55f)),
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${selected.minElo}–${selected.maxElo} Elo",
                        style = MonoTabularStyle.copy(
                            fontSize = MaterialTheme.typography.labelMedium.fontSize,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = tierColor(selected.dominantTier, studio),
                    )
                    Text(
                        text = "${selected.totalCount} ${if (selected.totalCount == 1) "song" else "songs"} (${String.format(Locale.US, "%.1f", selected.sharePct)}%)",
                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
        }

        val gridColor = studio.border
        val cutoffColor = studio.muted.copy(alpha = 0.65f)
        val dashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(8f, 6f), 0f) }

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(152.dp)
                .pointerInput(buckets) {
                    detectTapGestures { offset ->
                        if (size.width <= 0 || buckets.isEmpty()) return@detectTapGestures
                        val idx = ((offset.x / size.width.toFloat()) * buckets.size)
                            .toInt()
                            .coerceIn(0, buckets.lastIndex)
                        selectedIdx = if (selectedIdx == idx) null else idx
                    }
                }
                .testTag("stats_elo_histogram_canvas"),
        ) {
            val topPad = 10.dp.toPx()
            val bottomPad = 4.dp.toPx()
            val chartHeight = (size.height - topPad - bottomPad).coerceAtLeast(1f)

            // Subtle horizontal reference lines
            for (step in 1..3) {
                val y = topPad + chartHeight * (1f - step / 3f)
                drawLine(
                    color = gridColor,
                    start = Offset(0f, y),
                    end = Offset(size.width, y),
                    strokeWidth = 1.dp.toPx(),
                )
            }

            // Bars
            val slotW = size.width / buckets.size.toFloat()
            val gap = (slotW * 0.16f).coerceIn(1.5.dp.toPx(), 5.dp.toPx())
            val barW = (slotW - gap).coerceAtLeast(2.dp.toPx())
            val radius = CornerRadius(4.dp.toPx(), 4.dp.toPx())

            buckets.forEachIndexed { idx, bucket ->
                val fraction = bucket.totalCount.toFloat() / maxCount.toFloat()
                val barH = if (bucket.totalCount > 0) max(4.dp.toPx(), chartHeight * fraction) else 0f
                val x = idx * slotW + gap / 2f
                val y = topPad + chartHeight - barH
                val baseColor = tierColor(bucket.dominantTier, studio)
                val alpha = when {
                    selectedIdx == null -> 0.88f
                    selectedIdx == idx -> 1.0f
                    else -> 0.28f
                }
                if (barH > 0f) {
                    drawRoundRect(
                        color = baseColor.copy(alpha = alpha),
                        topLeft = Offset(x, y),
                        size = Size(barW, barH),
                        cornerRadius = radius,
                    )
                }
            }

            // Tier cutoff dashed vertical lines
            for (cutoff in tierCutoffs) {
                if (cutoff.toFloat() in minRange..maxRange) {
                    val x = ((cutoff.toFloat() - minRange) / rangeSpan) * size.width
                    drawLine(
                        color = cutoffColor,
                        start = Offset(x, 0f),
                        end = Offset(x, size.height),
                        strokeWidth = 1.25.dp.toPx(),
                        pathEffect = dashEffect,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "${buckets.first().minElo}",
                style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                color = studio.muted,
            )
            Text(
                text = "Median ${medianElo.roundToInt()} · Tap bar to inspect",
                style = MaterialTheme.typography.labelSmall,
                color = studio.muted,
            )
            Text(
                text = "${buckets.last().maxElo}",
                style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                color = studio.muted,
            )
        }
    }
}

@Composable
fun TasteQuadrantScatterChart(
    points: List<QuadrantTrackPoint>,
    medianElo: Double,
    medianPlays: Double,
    highlightedQuadrant: TasteQuadrant,
    onSelectPoint: (QuadrantTrackPoint) -> Unit,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    if (points.isEmpty()) return

    val minElo = remember(points) { (points.minOf { it.elo } - 25.0).coerceAtLeast(800.0) }
    val maxElo = remember(points) { (points.maxOf { it.elo } + 25.0).coerceAtLeast(minElo + 100.0) }
    val maxLogPlays = remember(points) {
        val maxP = points.maxOf { it.playCount }.coerceAtLeast(4)
        ln(1.0 + maxP.toDouble()).coerceAtLeast(1.0)
    }
    val medianLogPlays = remember(medianPlays) { ln(1.0 + medianPlays.coerceAtLeast(0.0)) }

    // Cap rendered dots to keep 10k+ libraries 60fps while preserving extremes & highlighted songs
    val visiblePoints = remember(points, highlightedQuadrant) {
        if (points.size <= 350) {
            points
        } else {
            val prioritized = points.filter { it.quadrant == highlightedQuadrant }.take(180)
            val others = points.filter { it.quadrant != highlightedQuadrant }
            val step = (others.size / 170).coerceAtLeast(1)
            val sampledOthers = others.filterIndexed { idx, _ -> idx % step == 0 }.take(170)
            sampledOthers + prioritized
        }
    }

    val quadrantColors = mapOf(
        TasteQuadrant.HIDDEN_GEMS to studio.emerald,
        TasteQuadrant.CROWN_JEWELS to studio.sky,
        TasteQuadrant.COMFORT_LOOPS to studio.amber,
        TasteQuadrant.DEEP_CUTS to studio.muted,
    )
    val dashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(8f, 6f), 0f) }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Hidden Gems",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = studio.emerald,
            )
            Text(
                text = "Crown Jewels",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = studio.sky,
            )
        }
        Spacer(modifier = Modifier.height(4.dp))

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(172.dp)
                .pointerInput(visiblePoints, minElo, maxElo, maxLogPlays) {
                    detectTapGestures { tap ->
                        val pad = 10.dp.toPx()
                        val w = (size.width - pad * 2f).coerceAtLeast(1f)
                        val h = (size.height - pad * 2f).coerceAtLeast(1f)
                        var nearest: QuadrantTrackPoint? = null
                        var bestDist = 28.dp.toPx()
                        for (pt in visiblePoints) {
                            val xNorm = (ln(1.0 + pt.playCount.toDouble()) / maxLogPlays).toFloat().coerceIn(0f, 1f)
                            val yNorm = ((pt.elo - minElo) / (maxElo - minElo)).toFloat().coerceIn(0f, 1f)
                            val px = pad + xNorm * w
                            val py = pad + (1f - yNorm) * h
                            val d = hypot(tap.x - px, tap.y - py)
                            if (d < bestDist) {
                                bestDist = d
                                nearest = pt
                            }
                        }
                        if (nearest != null) onSelectPoint(nearest)
                    }
                }
                .testTag("stats_quadrant_scatter_canvas"),
        ) {
            val pad = 10.dp.toPx()
            val w = (size.width - pad * 2f).coerceAtLeast(1f)
            val h = (size.height - pad * 2f).coerceAtLeast(1f)

            // Outer frame
            drawRoundRect(
                color = studio.surfaceElevated.copy(alpha = 0.55f),
                topLeft = Offset.Zero,
                size = size,
                cornerRadius = CornerRadius(10.dp.toPx(), 10.dp.toPx()),
            )

            // Median crosshairs
            val medX = pad + (medianLogPlays / maxLogPlays).toFloat().coerceIn(0.08f, 0.92f) * w
            val medY = pad + (1f - ((medianElo - minElo) / (maxElo - minElo)).toFloat().coerceIn(0.08f, 0.92f)) * h

            drawLine(
                color = studio.borderStrong,
                start = Offset(medX, pad),
                end = Offset(medX, size.height - pad),
                strokeWidth = 1.dp.toPx(),
                pathEffect = dashEffect,
            )
            drawLine(
                color = studio.borderStrong,
                start = Offset(pad, medY),
                end = Offset(size.width - pad, medY),
                strokeWidth = 1.dp.toPx(),
                pathEffect = dashEffect,
            )

            // Scatter points (dim non-highlighted quadrants slightly so selected quadrant pops)
            for (pt in visiblePoints) {
                val xNorm = (ln(1.0 + pt.playCount.toDouble()) / maxLogPlays).toFloat().coerceIn(0f, 1f)
                val yNorm = ((pt.elo - minElo) / (maxElo - minElo)).toFloat().coerceIn(0f, 1f)
                val px = pad + xNorm * w
                val py = pad + (1f - yNorm) * h
                val isSelectedQuad = pt.quadrant == highlightedQuadrant
                val base = quadrantColors[pt.quadrant] ?: studio.muted
                drawCircle(
                    color = base.copy(alpha = if (isSelectedQuad) 0.92f else 0.24f),
                    radius = if (isSelectedQuad) 3.6.dp.toPx() else 2.4.dp.toPx(),
                    center = Offset(px, py),
                )
            }
        }

        Spacer(modifier = Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Deep Cuts",
                style = MaterialTheme.typography.labelSmall,
                color = studio.muted,
            )
            Text(
                text = "Plays →  ·  Tap any dot",
                style = MaterialTheme.typography.labelSmall,
                color = studio.muted,
            )
            Text(
                text = "Overplayed",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = studio.amber,
            )
        }
    }
}

@Composable
fun EloSparklineChart(
    points: List<EloHistoryPoint>,
    peakElo: Double,
    currentElo: Double,
    height: Dp = 74.dp,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    val effectivePoints = remember(points, currentElo) {
        when {
            points.size >= 2 -> points
            points.size == 1 -> listOf(points.first(), points.first().copy(elo = currentElo))
            else -> listOf(
                EloHistoryPoint(0L, currentElo),
                EloHistoryPoint(1L, currentElo),
            )
        }
    }
    val minElo = remember(effectivePoints) { effectivePoints.minOf { it.elo } }
    val maxElo = remember(effectivePoints, peakElo) { max(effectivePoints.maxOf { it.elo }, peakElo) }
    val span = (maxElo - minElo).coerceAtLeast(12.0)
    val startElo = effectivePoints.first().elo
    val netGain = currentElo - startElo
    val lineColor = when {
        netGain >= 1.0 -> studio.emerald
        netGain <= -1.0 -> studio.rose
        else -> studio.sky
    }
    val peakColor = studio.amber
    val dashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(6f, 6f), 0f) }

    Column(modifier = modifier.fillMaxWidth()) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(height)
                .testTag("elo_sparkline_canvas"),
        ) {
            val padX = 6.dp.toPx()
            val padY = 8.dp.toPx()
            val w = (size.width - padX * 2f).coerceAtLeast(1f)
            val h = (size.height - padY * 2f).coerceAtLeast(1f)

            val offsets = effectivePoints.mapIndexed { idx, pt ->
                val xFrac = if (effectivePoints.size <= 1) 1f else idx.toFloat() / effectivePoints.lastIndex.toFloat()
                val yFrac = ((pt.elo - minElo) / span).toFloat().coerceIn(0f, 1f)
                Offset(
                    x = padX + xFrac * w,
                    y = padY + (1f - yFrac) * h,
                )
            }

            // Peak dashed ceiling line
            val peakYFrac = ((peakElo - minElo) / span).toFloat().coerceIn(0f, 1f)
            val peakY = padY + (1f - peakYFrac) * h
            drawLine(
                color = peakColor.copy(alpha = 0.35f),
                start = Offset(padX, peakY),
                end = Offset(size.width - padX, peakY),
                strokeWidth = 1.dp.toPx(),
                pathEffect = dashEffect,
            )

            // Gradient fill path
            val linePath = Path().apply {
                moveTo(offsets.first().x, offsets.first().y)
                for (i in 1 until offsets.size) {
                    lineTo(offsets[i].x, offsets[i].y)
                }
            }
            val fillPath = Path().apply {
                addPath(linePath)
                lineTo(offsets.last().x, size.height - padY)
                lineTo(offsets.first().x, size.height - padY)
                close()
            }
            drawPath(
                path = fillPath,
                brush = Brush.verticalGradient(
                    colors = listOf(lineColor.copy(alpha = 0.28f), Color.Transparent),
                    startY = padY,
                    endY = size.height - padY,
                ),
            )
            drawPath(
                path = linePath,
                color = lineColor,
                style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
            )

            // Peak marker dot
            val peakIdx = effectivePoints.indices.maxByOrNull { effectivePoints[it].elo } ?: offsets.lastIndex
            drawCircle(
                color = peakColor,
                radius = 4.dp.toPx(),
                center = offsets[peakIdx],
            )
            // Latest marker dot
            drawCircle(
                color = lineColor,
                radius = 3.5.dp.toPx(),
                center = offsets.last(),
            )
        }

        Spacer(modifier = Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Start ${startElo.roundToInt()}",
                style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                color = studio.muted,
            )
            Text(
                text = "Peak ${peakElo.roundToInt()}",
                style = MonoTabularStyle.copy(
                    fontSize = MaterialTheme.typography.labelSmall.fontSize,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = studio.amber,
            )
            val deltaSign = if (netGain >= 0) "+" else ""
            Text(
                text = "Now ${currentElo.roundToInt()} ($deltaSign${netGain.roundToInt()})",
                style = MonoTabularStyle.copy(
                    fontSize = MaterialTheme.typography.labelSmall.fontSize,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = lineColor,
            )
        }
    }
}

@Composable
fun EraDistributionChart(
    eras: List<EraStatsRow>,
    selectedDecade: Int?,
    onSelectEra: (EraStatsRow) -> Unit,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    if (eras.isEmpty()) return
    val maxCount = remember(eras) { eras.maxOfOrNull { it.songCount }?.coerceAtLeast(1) ?: 1 }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(148.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            for (era in eras) {
                val isSelected = selectedDecade == era.decadeStart
                val barFraction = (era.songCount.toFloat() / maxCount.toFloat()).coerceIn(0.08f, 1f)
                val barColor = when {
                    era.isGoldenEra -> studio.emerald
                    isSelected -> studio.sky
                    else -> studio.violet.copy(alpha = 0.72f)
                }
                Surface(
                    onClick = { onSelectEra(era) },
                    color = Color.Transparent,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("stats_era_bar_${era.decadeStart}"),
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Bottom,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "${era.roundedAvgElo}",
                            style = MonoTabularStyle.copy(
                                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                fontWeight = if (era.isGoldenEra || isSelected) FontWeight.Bold else FontWeight.Normal,
                            ),
                            color = if (era.isGoldenEra) studio.emerald else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(92.dp),
                            contentAlignment = Alignment.BottomCenter,
                        ) {
                            Canvas(
                                modifier = Modifier
                                    .fillMaxWidth(0.72f)
                                    .height((92f * barFraction).dp),
                            ) {
                                drawRoundRect(
                                    color = barColor,
                                    cornerRadius = CornerRadius(5.dp.toPx(), 5.dp.toPx()),
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = era.label,
                            style = MonoTabularStyle.copy(
                                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            ),
                            color = if (isSelected) studio.sky else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Clip,
                        )
                        Text(
                            text = "${era.songCount}",
                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = studio.muted,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun WeeklyActivityChart(
    buckets: List<WeeklyActivityBucket>,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    if (buckets.isEmpty()) return

    var selectedIdx by remember(buckets) { mutableStateOf<Int?>(null) }
    val selected = selectedIdx?.let { buckets.getOrNull(it) }
    val maxVal = remember(buckets) {
        buckets.maxOfOrNull { max(it.comparisonsCount, it.playsCount) }?.coerceAtLeast(1) ?: 1
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                LegendDot(color = studio.emerald, label = "Matches")
                LegendDot(color = studio.sky, label = "Plays")
            }
            if (selected != null) {
                Text(
                    text = "Wk ${selected.label}: ${selected.comparisonsCount} matches · ${selected.playsCount} plays",
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(116.dp)
                .pointerInput(buckets) {
                    detectTapGestures { offset ->
                        if (size.width <= 0 || buckets.isEmpty()) return@detectTapGestures
                        val idx = ((offset.x / size.width.toFloat()) * buckets.size)
                            .toInt()
                            .coerceIn(0, buckets.lastIndex)
                        selectedIdx = if (selectedIdx == idx) null else idx
                    }
                }
                .testTag("stats_weekly_activity_canvas"),
        ) {
            val topPad = 6.dp.toPx()
            val chartH = (size.height - topPad - 4.dp.toPx()).coerceAtLeast(1f)
            val slotW = size.width / buckets.size.toFloat()
            val pairGap = 2.dp.toPx()
            val outerGap = (slotW * 0.22f).coerceIn(4.dp.toPx(), 12.dp.toPx())
            val singleBarW = ((slotW - outerGap - pairGap) / 2f).coerceAtLeast(3.dp.toPx())
            val corner = CornerRadius(3.dp.toPx(), 3.dp.toPx())

            drawLine(
                color = studio.border,
                start = Offset(0f, topPad + chartH),
                end = Offset(size.width, topPad + chartH),
                strokeWidth = 1.dp.toPx(),
            )

            buckets.forEachIndexed { idx, bucket ->
                val dim = selectedIdx != null && selectedIdx != idx
                val alpha = if (dim) 0.28f else 0.92f
                val baseX = idx * slotW + outerGap / 2f

                val compH = if (bucket.comparisonsCount > 0) {
                    max(4.dp.toPx(), chartH * (bucket.comparisonsCount.toFloat() / maxVal.toFloat()))
                } else {
                    0f
                }
                val playH = if (bucket.playsCount > 0) {
                    max(4.dp.toPx(), chartH * (bucket.playsCount.toFloat() / maxVal.toFloat()))
                } else {
                    0f
                }

                if (compH > 0f) {
                    drawRoundRect(
                        color = studio.emerald.copy(alpha = alpha),
                        topLeft = Offset(baseX, topPad + chartH - compH),
                        size = Size(singleBarW, compH),
                        cornerRadius = corner,
                    )
                }
                if (playH > 0f) {
                    drawRoundRect(
                        color = studio.sky.copy(alpha = alpha),
                        topLeft = Offset(baseX + singleBarW + pairGap, topPad + chartH - playH),
                        size = Size(singleBarW, playH),
                        cornerRadius = corner,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            buckets.forEach { bucket ->
                Text(
                    text = bucket.label,
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = studio.muted,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Surface(
            color = color,
            shape = CircleShape,
            modifier = Modifier.size(8.dp),
            content = {},
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
