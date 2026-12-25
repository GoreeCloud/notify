package com.goreecloud.notify.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.goreecloud.notify.R
import com.goreecloud.notify.data.Session
import com.goreecloud.ui.material3.GoreeButtonVariant
import com.goreecloud.ui.material3.GoreeCloudExpressiveTheme
import com.goreecloud.ui.material3.GoreeExpressiveButton
import kotlin.math.roundToInt

/** One thing worth knowing, shown once, where it helps. The order is the order in which they appear. */
enum class Tip(@param:StringRes val title: Int, @param:StringRes val text: Int) {
    Open(R.string.tip_open_title, R.string.tip_open_text),
    ReadAll(R.string.tip_read_title, R.string.tip_read_text),
    Night(R.string.tip_night_title, R.string.tip_night_text),
}

/** Where a tip's control is on the screen, and from where the line leads to the words. */
data class TipPlace(val bounds: Rect, val line: Float)

/** Which tips this person has had, and which one can be shown now. */
class Tips(private val session: Session) {
    private var seen by mutableStateOf(session.tipsSeen)
    private val places = mutableStateMapOf<Tip, TipPlace>()

    val current: Pair<Tip, TipPlace>? get() = Tip.entries.firstOrNull { it.name !in seen && it in places }?.let { it to places.getValue(it) }

    /** Read, or used, which says more than reading it. */
    fun done(tip: Tip) = keep(seen + tip.name)
    fun stop() = keep(Tip.entries.map { it.name }.toSet())
    fun again() = keep(emptySet())

    internal fun place(tip: Tip, at: TipPlace) { if (places[tip] != at) places[tip] = at }
    internal fun leave(tip: Tip) { places.remove(tip) }

    private fun keep(now: Set<String>) {
        if (now == seen) return
        seen = now
        session.setTipsSeen(now)
    }
}

/** The real control that a tip is about. [line] says where in its bounds the line to the words begins, in pixels. */
fun Modifier.tipTarget(tips: Tips, tip: Tip, line: (Rect) -> Float): Modifier = composed {
    DisposableEffect(tips, tip) { onDispose { tips.leave(tip) } }
    onGloballyPositioned {
        val bounds = it.boundsInRoot()
        // Half a control is not worth pointing at.
        if (bounds.height >= it.size.height * 0.9f && it.size.height > 0) tips.place(tip, TipPlace(bounds, line(bounds))) else tips.leave(tip)
    }
}

/** Light icons in the status bar while the top of the screen is dark. */
@Composable
internal fun LightStatusBar(alsoBelow: Boolean = false) {
    val window = LocalActivity.current?.window ?: return
    val view = LocalView.current
    val dark = isSystemInDarkTheme()
    DisposableEffect(window, view, dark, alsoBelow) {
        val bars = WindowCompat.getInsetsController(window, view)
        bars.isAppearanceLightStatusBars = false
        if (alsoBelow) bars.isAppearanceLightNavigationBars = false
        onDispose {
            bars.isAppearanceLightStatusBars = !dark
            bars.isAppearanceLightNavigationBars = !dark
        }
    }
}

/**
 * Everything goes dark except the real control, and a line leads from it to the words. The control
 * keeps working: using it is the best way to finish a tip.
 */
@Composable
fun TipLayer(tips: Tips) {
    val (tip, place) = tips.current ?: return
    BackHandler { tips.done(tip) }
    LightStatusBar(alsoBelow = true)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val wide = constraints.maxWidth.toFloat()
        val tall = constraints.maxHeight.toFloat()
        fun px(value: Int) = with(density) { value.dp.toPx() }
        val hole = with(place.bounds) {
            when (tip) {
                Tip.Open -> Rect(px(8), top - px(4), wide - px(8), bottom - px(8))
                Tip.ReadAll -> Rect(maxOf(px(4), left - px(8)), top - px(8), minOf(wide - px(4), right + px(8)), bottom + px(8))
                Tip.Night -> Rect(maxOf(px(8), left - px(16)), top - px(2), minOf(wide - px(8), right + px(16)), bottom + px(2))
            }
        }
        val round = if (tip == Tip.ReadAll) hole.height / 2 else px(28)
        // The words stand where there is more room.
        val below = hole.bottom < tall - hole.top
        val edge = if (below) hole.bottom else hole.top
        val end = if (below) edge + px(62) else edge - px(62)
        Canvas(Modifier.fillMaxSize()) {
            val around = Path().apply {
                fillType = PathFillType.EvenOdd
                addRect(Rect(0f, 0f, wide, tall))
                addRoundRect(RoundRect(hole, CornerRadius(round)))
            }
            val thin = VEIL.copy(alpha = 0.94f)
            val from = ((edge + (if (below) -px(60) else px(60))) / tall).coerceIn(0.01f, 0.99f)
            val to = ((edge + (if (below) px(30) else -px(30))) / tall).coerceIn(0.01f, 0.99f)
            drawPath(around, if (below) Brush.verticalGradient(0f to thin, minOf(from, to) to thin, maxOf(from, to) to VEIL, 1f to VEIL) else Brush.verticalGradient(0f to VEIL, minOf(from, to) to VEIL, maxOf(from, to) to thin, 1f to thin))
            drawRoundRect(MOONLIGHT, hole.topLeft, hole.size, CornerRadius(round), Stroke(3.dp.toPx()))
            drawLine(MOONLIGHT, Offset(place.line, edge), Offset(place.line, end), 3.dp.toPx())
            drawCircle(MOONLIGHT, 11.5.dp.toPx(), Offset(place.line, end))
            drawCircle(VEIL, 6.5.dp.toPx(), Offset(place.line, end))
        }
        // Nothing but the control and the tip itself can be tapped.
        Shut(Rect(0f, 0f, wide, hole.top))
        Shut(Rect(0f, hole.bottom, wide, tall))
        Shut(Rect(0f, hole.top, hole.left, hole.bottom))
        Shut(Rect(hole.right, hole.top, wide, hole.bottom))
        val away = with(density) { (if (below) hole.bottom else tall - hole.top).toDp() } + 90.dp
        val pane = stringResource(R.string.tip)
        Box(
            Modifier.fillMaxSize().padding(top = if (below) away else 0.dp, bottom = if (below) 0.dp else away)
                .then(if (below) Modifier else Modifier.safeDrawingPadding()),
            contentAlignment = if (below) Alignment.TopStart else Alignment.BottomStart,
        ) {
            // Always on a dark ground, so always in the dark colors.
            GoreeCloudExpressiveTheme(customAccent = MOONLIGHT, darkTheme = true) {
                Column(
                    Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).widthIn(max = 480.dp)
                        .semantics { paneTitle = pane; isTraversalGroup = true; traversalIndex = -1f },
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(stringResource(tip.title), Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite }, color = Color.White, style = MaterialTheme.typography.headlineSmall.copy(fontSize = 26.sp, lineHeight = 33.sp), fontWeight = FontWeight.Bold)
                    Text(stringResource(tip.text), color = Color(0xFFE4DBF8), style = MaterialTheme.typography.bodyLarge.copy(fontSize = 17.sp, lineHeight = 25.sp, letterSpacing = 0.sp))
                    LargeLabels {
                        FlowRow(Modifier.padding(top = 14.dp, bottom = 24.dp), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(4.dp)) {
                            GoreeExpressiveButton(stringResource(R.string.tip_done), { tips.done(tip) }, Modifier.heightIn(min = 52.dp))
                            GoreeExpressiveButton(stringResource(R.string.tip_stop), tips::stop, Modifier.heightIn(min = 52.dp), GoreeButtonVariant.Quiet)
                        }
                    }
                }
            }
        }
    }
}

private val VEIL = Color(0xFF1B1132)

/** Swallows every touch in this part of the screen. */
@Composable
private fun Shut(part: Rect) {
    val density = LocalDensity.current
    if (part.width <= 0f || part.height <= 0f) return
    Box(
        Modifier.offset { IntOffset(part.left.roundToInt(), part.top.roundToInt()) }
            .size(with(density) { part.width.toDp() }, with(density) { part.height.toDp() })
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } } },
    )
}
