package de.trei.cambackup.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.trei.cambackup.ui.theme.LocalSiteColors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/*
 * Bausteine des Industrial-Telemetry-/Baustellen-Looks: sanft anlaufende und auslaufende Warnstreifen,
 * taktile Aufkleber-Karten und -Knöpfe, Dot-Matrix-HUD im Kopf und präziser Fortschrittsring.
 */

/**
 * Liefert eine kontinuierliche Streifen-Phase (0..1), die beim Starten sanft beschleunigt und beim
 * Pausieren/Stoppen ohne Rücksprung sanft ausrollt. Im Ruhezustand laufen keine Frame-Callbacks.
 */
@Composable
fun rememberStripePhase(running: Boolean, cyclesPerSecond: Float = 0.65f): State<Float> {
    val velocityState = animateFloatAsState(
        targetValue = if (running) 1f else 0f,
        animationSpec = tween(durationMillis = 650, easing = FastOutSlowInEasing),
        label = "stripeVelocity",
    )
    val phase = remember { mutableFloatStateOf(0f) }
    val active = velocityState.value > 0.001f
    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        var lastNanos = 0L
        while (true) {
            withFrameNanos { now ->
                if (lastNanos != 0L) {
                    val dt = ((now - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                    phase.floatValue = (phase.floatValue + dt * cyclesPerSecond * velocityState.value) % 1f
                }
                lastNanos = now
            }
        }
    }
    return phase
}

/**
 * Sanft atmender Impuls (0..1) für OLED-Glow und Status-LEDs: blendet beim Ein-/Ausschalten weich
 * ein und aus, ohne zu springen, und stoppt im Ruhezustand komplett.
 */
@Composable
fun rememberSmoothPulse(active: Boolean, cyclesPerSecond: Float = 0.45f): State<Float> {
    val amplitude = animateFloatAsState(
        targetValue = if (active) 1f else 0f,
        animationSpec = tween(durationMillis = 550, easing = FastOutSlowInEasing),
        label = "pulseAmp",
    )
    val value = remember { mutableFloatStateOf(0f) }
    val running = amplitude.value > 0.001f
    LaunchedEffect(running) {
        if (!running) {
            value.floatValue = 0f
            return@LaunchedEffect
        }
        var lastNanos = 0L
        var angle = 0f
        while (true) {
            withFrameNanos { now ->
                if (lastNanos != 0L) {
                    val dt = ((now - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                    angle = (angle + dt * cyclesPerSecond * 2f * PI.toFloat()) % (2f * PI.toFloat())
                }
                lastNanos = now
                value.floatValue = ((sin(angle) + 1f) * 0.5f) * amplitude.value
            }
        }
    }
    return value
}

/** Schräge Warnstreifen (wie Absperrband) als Hintergrund; [phase] (0..1) verschiebt nahtlos. */
fun Modifier.hazardStripes(first: Color, second: Color, stripe: Dp = 12.dp, phase: Float = 0f): Modifier = drawBehind {
    drawRect(second)
    val w = stripe.toPx()
    val period = 2f * w
    val shift = (phase % 1f) * period
    val h = size.height
    clipRect {
        var x = -h - period + shift
        while (x < size.width + h + period) {
            val p = Path().apply {
                moveTo(x, h)
                lineTo(x + w, h)
                lineTo(x + w + h, 0f)
                lineTo(x + h, 0f)
                close()
            }
            drawPath(p, first)
            x += period
        }
    }
}

/** Waagerechter Warnstreifen, z. B. ganz oben in der App; läuft bei [running] sanft an und aus. */
@Composable
fun HazardStripe(modifier: Modifier = Modifier, height: Dp = 10.dp, running: Boolean = false) {
    val site = LocalSiteColors.current
    val phase by rememberStripePhase(running, cyclesPerSecond = 0.55f)
    Box(modifier.fillMaxWidth().height(height).hazardStripes(MaterialTheme.colorScheme.primary, site.stripe, phase = phase))
}

/** Aufkleber: dicker Rand und ein fester, versetzter Schatten statt weicher Schatten. */
fun Modifier.sticker(
    shape: Shape,
    edge: Color,
    fill: Color,
    shadow: Color = edge,
    offset: Dp = 6.dp,
    border: Dp = 2.5.dp,
    radius: Dp = 28.dp,
): Modifier =
    this
        .drawBehind {
            val o = offset.toPx()
            drawRoundRect(shadow, topLeft = Offset(o, o), size = Size(size.width, size.height), cornerRadius = CornerRadius(radius.toPx()))
        }
        .clip(shape)
        .background(fill)
        .border(border, edge, shape)

/** Große Karte im Aufkleber-Stil mit scharf getrenntem Schatten. */
@Composable
fun StickerCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val site = LocalSiteColors.current
    val shape = RoundedCornerShape(28.dp)
    Box(
        modifier
            .padding(end = 6.dp, bottom = 6.dp)
            .fillMaxWidth()
            .sticker(shape, edge = site.stickerEdge, fill = MaterialTheme.colorScheme.surfaceContainer, shadow = site.stickerShadow),
    ) { content() }
}

/**
 * Kopf einer Schritt-Karte: feines Punkt-Raster mit Ecken-Markierungen, technische HUD-Codes,
 * Absperrband quer und darauf ein runder Aufkleber mit scharfer Kontrast-Kontur.
 */
@Composable
fun SymbolBand(
    @DrawableRes icon: Int,
    modifier: Modifier = Modifier,
    done: Boolean = false,
    stepCode: String? = null,
    statusBadge: String? = null,
    running: Boolean = false,
    iconParallaxPx: Float = 0f,
) {
    val site = LocalSiteColors.current
    val badge by animateColorAsState(
        targetValue = if (done) site.yellow else MaterialTheme.colorScheme.primary,
        animationSpec = tween(320, easing = FastOutSlowInEasing),
        label = "badgeFill",
    )
    val iconTint by animateColorAsState(
        targetValue = if (done) site.onYellow else MaterialTheme.colorScheme.onPrimary,
        animationSpec = tween(320, easing = FastOutSlowInEasing),
        label = "badgeIcon",
    )
    val phase by rememberStripePhase(running, cyclesPerSecond = 0.7f)
    val dotColor = site.dotMatrix
    val tickColor = site.stickerEdge.copy(alpha = 0.35f)

    Box(
        modifier
            .fillMaxWidth()
            .height(128.dp)
            .background(site.band)
            .drawBehind {
                // Subtiles Dot-Matrix-Raster
                val spacing = 12.dp.toPx()
                val dotRadius = 1.dp.toPx()
                var y = spacing / 2f
                while (y < size.height) {
                    var x = spacing / 2f
                    while (x < size.width) {
                        drawCircle(dotColor, dotRadius, Offset(x, y))
                        x += spacing
                    }
                    y += spacing
                }
                // Feine Ecken-Fadenkreuze (Industrie-Instrumenten-Look)
                val pad = 12.dp.toPx()
                val arm = 5.dp.toPx()
                val stroke = 1.2.dp.toPx()
                listOf(
                    Offset(pad, pad),
                    Offset(size.width - pad, pad),
                    Offset(pad, size.height - pad),
                    Offset(size.width - pad, size.height - pad),
                ).forEach { c ->
                    drawLine(tickColor, Offset(c.x - arm, c.y), Offset(c.x + arm, c.y), stroke)
                    drawLine(tickColor, Offset(c.x, c.y - arm), Offset(c.x, c.y + arm), stroke)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (stepCode != null) {
            Text(
                stepCode,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace, letterSpacing = 0.8.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.TopStart).padding(start = 24.dp, top = 10.dp),
            )
        }
        if (statusBadge != null) {
            Text(
                statusBadge,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace, letterSpacing = 0.8.sp),
                color = if (done) site.yellow else MaterialTheme.colorScheme.primary,
                modifier = Modifier.align(Alignment.TopEnd).padding(end = 24.dp, top = 10.dp),
            )
        }
        Box(Modifier.fillMaxWidth().height(18.dp).hazardStripes(MaterialTheme.colorScheme.primary, site.stripe, phase = phase))
        Box(
            Modifier
                .graphicsLayer { translationX = iconParallaxPx }
                .size(92.dp)
                .sticker(
                    shape = CircleShape,
                    edge = site.stickerContrast,
                    fill = badge,
                    shadow = site.stickerShadow,
                    offset = 4.dp,
                    border = 3.dp,
                    radius = 46.dp,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(icon), null, tint = iconTint, modifier = Modifier.size(46.dp))
        }
    }
}

/** Hauptknopf im Aufkleber-Stil mit taktilem Push-Down in den eigenen Schatten. */
@Composable
fun StickerButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val site = LocalSiteColors.current
    val haptic = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val offset = 4.dp
    val pressShift by animateDpAsState(
        targetValue = if (pressed && enabled) offset else 0.dp,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessHigh),
        label = "btnPress",
    )
    val shape = RoundedCornerShape(18.dp)
    val fill by animateColorAsState(
        targetValue = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
        animationSpec = tween(220),
        label = "btnFill",
    )
    val edge = if (enabled) site.stickerContrast else MaterialTheme.colorScheme.outlineVariant
    val shadow = if (enabled) site.stickerShadow else MaterialTheme.colorScheme.outlineVariant
    Box(
        modifier
            .padding(end = offset, bottom = offset)
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .drawBehind {
                val o = offset.toPx()
                drawRoundRect(shadow, topLeft = Offset(o, o), size = size, cornerRadius = CornerRadius(18.dp.toPx()))
            },
    ) {
        Box(
            Modifier
                .matchParentSize()
                .graphicsLayer {
                    val shift = pressShift.toPx()
                    translationX = shift
                    translationY = shift
                }
                .clip(shape)
                .background(fill)
                .border(2.5.dp, edge, shape)
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onClick()
                    },
                )
                .padding(horizontal = 16.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text,
                style = MaterialTheme.typography.titleLarge.copy(fontSize = 18.sp),
                color = if (enabled) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** Runder Symbol-Knopf (Pausieren, Abbrechen) mit taktilem Eindrücken. */
@Composable
fun RoundStickerButton(@DrawableRes icon: Int, description: String, onClick: () -> Unit, fill: Color, onFill: Color) {
    val site = LocalSiteColors.current
    val haptic = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val offset = 3.dp
    val pressShift by animateDpAsState(
        targetValue = if (pressed) offset else 0.dp,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessHigh),
        label = "roundPress",
    )
    Box(
        Modifier
            .padding(end = offset, bottom = offset)
            .size(60.dp)
            .drawBehind {
                val o = offset.toPx()
                drawRoundRect(site.stickerShadow, topLeft = Offset(o, o), size = size, cornerRadius = CornerRadius(30.dp.toPx()))
            },
    ) {
        Box(
            Modifier
                .matchParentSize()
                .graphicsLayer {
                    val shift = pressShift.toPx()
                    translationX = shift
                    translationY = shift
                }
                .clip(CircleShape)
                .background(fill)
                .border(2.5.dp, site.stickerContrast, CircleShape)
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    role = Role.Button,
                    onClickLabel = description,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onClick()
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(icon), description, tint = onFill, modifier = Modifier.size(26.dp))
        }
    }
}

/** Fortschrittsbalken als Absperrband; [fraction] null = unbestimmt, [running] animiert sanft an/aus. */
@Composable
fun HazardProgressBar(fraction: Float?, modifier: Modifier = Modifier, running: Boolean = true) {
    val site = LocalSiteColors.current
    val f by animateFloatAsState(
        targetValue = (fraction ?: 1f).coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 320, easing = FastOutSlowInEasing),
        label = "band",
    )
    val phase by rememberStripePhase(running, cyclesPerSecond = 0.85f)
    Box(
        modifier
            .fillMaxWidth()
            .height(16.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .border(2.dp, site.stickerEdge, RoundedCornerShape(8.dp)),
    ) {
        Box(
            Modifier
                .fillMaxWidth(f)
                .fillMaxHeight()
                .hazardStripes(
                    MaterialTheme.colorScheme.primary,
                    if (fraction == null) MaterialTheme.colorScheme.surfaceContainerHighest else site.yellow,
                    stripe = 10.dp,
                    phase = phase,
                ),
        )
    }
}

/** Großer Fortschrittsring im Präzisions-Instrumenten-Stil mit äußerer Skala und sanftem Glow. */
@Composable
fun ProgressRing(
    fraction: Float,
    modifier: Modifier = Modifier,
    ringSize: Dp = 220.dp,
    running: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    val track = MaterialTheme.colorScheme.surfaceVariant
    val fill = MaterialTheme.colorScheme.primary
    val mutedTick = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.30f)
    val majorTick = fill.copy(alpha = 0.65f)
    val tick = LocalSiteColors.current.stripe.copy(alpha = 0.20f)
    val f by animateFloatAsState(
        targetValue = fraction.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 350, easing = FastOutSlowInEasing),
        label = "ring",
    )
    val glowPulse by rememberSmoothPulse(running)

    Box(modifier.size(ringSize), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val outerRadius = size.minDimension / 2f - 2.dp.toPx()

            // Äußere Skalenstriche (60 Ticks wie bei einem Präzisionsinstrument)
            repeat(60) { i ->
                val angle = (i * 6f - 90f) * PI.toFloat() / 180f
                val major = i % 5 == 0
                val tickLen = if (major) 7.dp.toPx() else 4.dp.toPx()
                val cosA = cos(angle)
                val sinA = sin(angle)
                val start = Offset(center.x + (outerRadius - tickLen) * cosA, center.y + (outerRadius - tickLen) * sinA)
                val end = Offset(center.x + outerRadius * cosA, center.y + outerRadius * sinA)
                drawLine(
                    color = if (major) majorTick else mutedTick,
                    start = start,
                    end = end,
                    strokeWidth = if (major) 2.dp.toPx() else 1.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }

            val ringInset = 14.dp.toPx()
            val stroke = 18.dp.toPx()
            val inset = ringInset + stroke / 2f
            val arcSize = Size(size.width - inset * 2f, size.height - inset * 2f)
            val topLeft = Offset(inset, inset)

            drawArc(track, 0f, 360f, false, topLeft, arcSize, style = Stroke(stroke))
            // Dezenter pulsierender OLED-Glow hinter dem aktiven Bogen (blendet beim Stoppen weich aus)
            if (glowPulse > 0.01f && f > 0.005f) {
                drawArc(
                    color = fill.copy(alpha = 0.14f + 0.16f * glowPulse),
                    startAngle = -90f,
                    sweepAngle = 360f * f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(stroke + 8.dp.toPx(), cap = StrokeCap.Round),
                )
            }
            drawArc(fill, -90f, 360f * f, false, topLeft, arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
            // Feine Querstriche wie auf einem Absperrband
            val dashes = 40
            repeat(dashes) { i ->
                if (i % 2 == 0) drawArc(tick, -90f + i * 360f / dashes, 4f, false, topLeft, arcSize, style = Stroke(stroke))
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Box(contentAlignment = Alignment.Center, content = content)
        }
    }
}

/** Fortschritt der drei Schritte: aktueller Schritt gestreift (bei [running] sanft animiert), erledigte gefüllt. */
@Composable
fun StepIndicator(
    labels: List<String>,
    current: Int,
    done: Set<Int>,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    running: Boolean = false,
) {
    val site = LocalSiteColors.current
    val phase by rememberStripePhase(running, cyclesPerSecond = 0.7f)
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        labels.forEachIndexed { i, label ->
            val isDone = i in done
            val isCurrent = i == current
            val fillColor by animateColorAsState(
                targetValue = if (isDone) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                animationSpec = tween(280, easing = FastOutSlowInEasing),
                label = "stepBar$i",
            )
            val labelColor by animateColorAsState(
                targetValue = when {
                    isCurrent -> MaterialTheme.colorScheme.onSurface
                    isDone -> MaterialTheme.colorScheme.secondary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                animationSpec = tween(260),
                label = "stepLabel$i",
            )
            Column(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(role = Role.Tab, onClick = { onSelect(i) })
                    .padding(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val bar = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp))
                Box(
                    if (isCurrent) bar.hazardStripes(MaterialTheme.colorScheme.primary, site.stripe, 6.dp, phase = phase)
                    else bar.background(fillColor),
                )
                val prefix = if (isDone && !isCurrent) "✓ " else "0${i + 1} · "
                Text(
                    prefix + label,
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    color = labelColor,
                    maxLines = 1,
                )
            }
        }
    }
}

/** Großer Fortschrittsring für laufende Aufträge: tabulare Prozentzahl, Restzeit und optionale Telemetrie. */
@Composable
fun JobRing(
    fraction: Float,
    caption: String?,
    modifier: Modifier = Modifier,
    running: Boolean = true,
    badge: String? = null,
) {
    val animatedPercent by animateFloatAsState(
        targetValue = (fraction.coerceIn(0f, 1f) * 100f),
        animationSpec = tween(durationMillis = 300, easing = FastOutSlowInEasing),
        label = "percent",
    )
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        ProgressRing(fraction, ringSize = 212.dp, running = running) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "${animatedPercent.toInt()} %",
                    style = MaterialTheme.typography.displayMedium.copy(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.ExtraBold,
                        fontFeatureSettings = "tnum",
                    ),
                )
                if (caption != null) {
                    Text(
                        caption,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontFeatureSettings = "tnum",
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (badge != null) {
                    Text(
                        badge,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = LocalSiteColors.current.ledOnline,
                        modifier = Modifier
                            .padding(top = 4.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(StatusColors.compressed.copy(alpha = 0.18f))
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
            }
        }
    }
}
