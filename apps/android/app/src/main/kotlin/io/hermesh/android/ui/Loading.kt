package io.hermesh.android.ui

import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hermesh.android.LocalModel
import io.hermesh.android.Sync
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

// Waiting, in the brand's motion (Loading.swift, as packages/ui's mark.tsx and brand.css): motion only says what is
// happening, it uses the mark (or, in a card read for the first time, the card's own shapes: skeleton), and every
// animation is the mark's locked shape at rest. A wait under 400 ms shows nothing; once shown, a loader stays at
// least 500 ms; with animations off in the system's settings nothing moves, the mark breathes instead.

/** Animations off in the system's settings (Android's stand-in for Reduce Motion). */
@Composable
fun reduceMotion(): Boolean {
    val context = LocalContext.current
    return remember { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
}

/**
 * Seconds on one clock for every moving part, so that parts showing the same loop are in step (iOS's syncedBeginTime).
 * Read in a draw block, it redraws only that; it stops while the app is not on screen, as the frame clock does.
 */
@Composable
fun clockSeconds(running: Boolean = true): State<Double> {
    val t = remember { mutableDoubleStateOf(now()) }
    if (running) {
        LaunchedEffect(Unit) {
            while (true) withFrameNanos { t.doubleValue = now() }
        }
    }
    return t
}

private fun now(): Double = System.nanoTime() / 1e9

/** How the mark moves: pulse, loading; seq, busy at small sizes (the beams light up in turn); wait, waiting for the other side. */
enum class MarkMotion { PULSE, SEQ, WAIT }

/** The mark's drawing (MarkDrawing): at a time, in a square. */
object MarkDrawing {
    private class Beam(val p0: Offset, val p1: Offset, val n: Offset)

    // The beams: at 0°, 60° and 120°, each 10 units off the centre, 74 long, 12 wide.
    private val beams = (0 until 3).map { i ->
        val a = i * PI / 3
        val d = Offset(cos(a).toFloat(), sin(a).toFloat())
        val n = Offset(-d.y, d.x)
        val m = n * 10f
        Beam(m - d * 37f, m + d * 37f, n)
    }

    // The Aurora gradient's nine stops (--aurora-g0..8), on light and on dark.
    val light = listOf(0x0891b2, 0x008cc2, 0x0084d3, 0x0079e3, 0x2f6bf0, 0x4361f2, 0x5356f3, 0x614af2, 0x6d3cf0).map { Color(0xFF000000 or it.toLong()) }
    val dark = listOf(0x22e1c9, 0x00d0de, 0x00b9f1, 0x009cfe, 0x3e7bff, 0x5175ff, 0x616eff, 0x6e68ff, 0x7b61ff).map { Color(0xFF000000 or it.toLong()) }

    /** The mark at t seconds. mono draws it in color alone. */
    fun draw(s: DrawScope, motion: MarkMotion, mono: Color?, dark: Boolean, still: Boolean, t: Double) = with(s) {
        val side = size.minDimension
        val pad = if (motion == MarkMotion.WAIT) 20f else 0f // room for the beams to move apart
        val k = side / (104 + 2 * pad)
        val base = if (mono != null) 1f else if (dark) 0.6f else 0.72f
        val blend = if (mono != null) BlendMode.SrcOver else if (dark) BlendMode.Plus else BlendMode.Multiply
        val stops = if (dark) this@MarkDrawing.dark else light
        translate(size.width / 2, size.height / 2) {
            scale(k, k, Offset.Zero) {
                beams.forEachIndexed { i, b ->
                    fun stroke(from: Float, to: Float, opacity: Float, shift: Float = 0f) {
                        val d = b.p1 - b.p0
                        val o = b.n * shift
                        val brush = if (mono != null) Brush.linearGradient(listOf(mono, mono))
                        else Brush.linearGradient(stops, b.p0 + o, b.p1 + o)
                        drawLine(brush, b.p0 + d * from + o, b.p0 + d * to + o, 12f, StrokeCap.Round, alpha = opacity.coerceIn(0f, 1f), blendMode = blend)
                    }
                    when {
                        still -> stroke(0f, 1f, base) // the whole mark fades in and out (the caller's alpha)
                        motion == MarkMotion.PULSE -> {
                            stroke(0f, 1f, if (mono != null) 0.28f else 0.26f)
                            // A dash 26% of the beam long, from before its tail to past its head.
                            val start = (-0.28 + 1.3 * ease((t / 1.6) % 1.0)).toFloat()
                            val from = max(0f, start)
                            val to = min(1f, start + 0.26f)
                            if (to > from) stroke(from, to, 1f)
                        }
                        motion == MarkMotion.SEQ -> {
                            var p = ((t - 0.4 * i) / 1.2) % 1.0
                            if (p < 0) p += 1
                            val lit = if (p < 0.3) p / 0.3 else if (p < 0.6) (0.6 - p) / 0.3 else 0.0
                            stroke(0f, 1f, ((0.28 + 0.72 * max(0.0, lit)) * (if (mono != null) 1f else base / 0.72f)).toFloat())
                        }
                        else -> {
                            val e = ease(alternate(t, 2.4)).toFloat()
                            stroke(0f, 1f, base * (0.6f + 0.4f * e), 9 * (1 - 0.65f * e))
                        }
                    }
                }
            }
        }
    }

    /** 0 → 1 → 0 over twice period seconds. */
    private fun alternate(t: Double, period: Double): Double {
        val p = (t / period) % 2
        return if (p > 1) 2 - p else p
    }

    /** The brand's ease-in-out, cubic-bezier(0.45, 0, 0.55, 1), near enough. */
    fun ease(x: Double): Double = if (x < 0.5) 4 * x * x * x else 1 - (-2 * x + 2).pow(3) / 2
}

/** The mark, moving. mono: in the colour in effect, as in buttons and small inline waits. */
@Composable
fun MovingMark(size: Dp = 32.dp, motion: MarkMotion = MarkMotion.PULSE, mono: Boolean = false, modifier: Modifier = Modifier) {
    val still = reduceMotion()
    val dark = colors.dark
    val ink = LocalContentColor.current.takeIf { it != Color.Unspecified } ?: colors.label
    val t by clockSeconds()
    // Still: the whole mark breathes between 0.35 and 1 over 2 s each way.
    val breathe = if (still) {
        val e = MarkDrawing.ease(((t / 2) % 2).let { if (it > 1) 2 - it else it }).toFloat()
        0.35f + 0.65f * e
    } else 1f
    Canvas(
        modifier
            .size(size)
            .graphicsLayer { alpha = breathe }
            .clearAndSetSemantics {},
    ) {
        MarkDrawing.draw(this, motion, if (mono) ink else null, dark, still, t)
    }
}

/** Waiting for the other side (another device, a machine to connect): the beams hover apart and breathe. */
@Composable
fun WaitingMark(size: Dp = 64.dp) = MovingMark(size, MarkMotion.WAIT)

/**
 * A wait the page has the room for: the mark, pulsing, and what is being done ("Reading the conversation…", never
 * just "Loading…"); bare, the mark alone, which says it to TalkBack only, in the middle of the screen.
 */
@Composable
fun PageLoader(text: String, bare: Boolean = false, modifier: Modifier = Modifier) {
    Box(modifier.then(if (bare) Modifier.fillMaxHeight() else Modifier).fillMaxWidth(), contentAlignment = Alignment.Center) {
        Delayed(true) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = if (bare) 0.dp else 34.dp)
                    .clearAndSetSemantics { contentDescription = text }
                    .testTag("loading"),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                MovingMark(40.dp)
                if (!bare) T(text, style = Type.subheadline, color = colors.secondaryLabel, align = TextAlign.Center)
            }
        }
    }
}

/** A wait in a line: the small mark in the text colour, its beams lighting up in turn, and what is being done. */
@Composable
fun InlineLoader(text: String, modifier: Modifier = Modifier) {
    Styled(color = colors.secondaryLabel) {
        Row(modifier.semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            MovingMark(15.dp, MarkMotion.SEQ, mono = true)
            T(text)
        }
    }
}

/**
 * What a card shows while it is read for the first time: its shapes, in placeholder grey, a soft light sweeping across
 * them every 1.5 s; with animations off they breathe instead. Shapes are drawn by the caller in skeletonGrey.
 */
fun Modifier.skeleton(active: Boolean = true): Modifier = if (!active) this else composed {
    val still = reduceMotion()
    val dark = colors.dark
    val t by clockSeconds()
    if (still) {
        val p = ((t / 1.2) % 2).let { if (it > 1) 2 - it else it }.toFloat()
        graphicsLayer { alpha = 0.55f + 0.45f * p }
    } else {
        graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen).drawWithContent {
            drawContent()
            // A band half the width, from -0.5 to 1 of it across in 1.5 s.
            val u = ((t % 1.5) / 1.5).toFloat()
            val x0 = size.width * (-0.5f + 1.5f * u)
            val band = size.width * 0.5f
            val light = Color.White.copy(alpha = if (dark) 0.12f else 0.75f)
            drawRect(Brush.horizontalGradient(listOf(Color.Transparent, light, Color.Transparent), x0, x0 + band), blendMode = BlendMode.SrcAtop)
        }
    }
}

/** The grey a skeleton's shapes are drawn in (systemGray5). */
val skeletonGrey: Color
    @Composable get() = colors.gray5

/** Its content once active has lasted 400 ms, and then for at least 500 ms, so that a short wait never flashes. */
@Composable
fun Delayed(active: Boolean, content: @Composable () -> Unit) {
    var shown by remember { mutableStateOf(false) }
    var since by remember { mutableLongStateOf(0L) }
    LaunchedEffect(active) {
        if (active) {
            delay(400)
            since = System.currentTimeMillis()
            shown = true
        } else if (shown) {
            val left = 500 - (System.currentTimeMillis() - since)
            if (left > 0) delay(left)
            shown = false
        }
    }
    AnimatedVisibility(shown, enter = fadeIn(tween(200)), exit = fadeOut(tween(200))) { content() }
}

/**
 * While what a page shows is not current yet (the app is connecting, or reading a machine again after a while away):
 * a quiet line saying so, in the navigation bar, never over the page. small: under a page's own title.
 */
@Composable
fun SyncLine(small: Boolean = false, modifier: Modifier = Modifier) {
    val sync = LocalModel.current.shownSync ?: return
    Styled(style = if (small) Type.caption2 else Type.subheadline, color = colors.secondaryLabel) {
        Row(
            modifier.semantics(mergeDescendants = true) {}.testTag("sync-line"),
            horizontalArrangement = Arrangement.spacedBy(if (small) 5.dp else 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (sync is Sync.Offline) {
                Mark(if (small) 11.dp else 15.dp, Modifier.alpha(0.4f)) // offline: the mark at rest, faint
            } else {
                MovingMark(if (small) 11.dp else 15.dp, MarkMotion.SEQ, mono = true)
            }
            T(sync.text, maxLines = 1)
        }
    }
}
