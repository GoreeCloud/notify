package com.goreecloud.notify.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.goreecloud.notify.R

// The colors of the official Notify icon in GoreeCloud/brand-assets. They stay the same in the dark.
private val INK = Color(0xFF2A1A4A)
private val SCREEN = Color(0xFF7A5BC7)
private val SOFT = Color(0xFFB9A9DD)
private val PAPER = Color(0xFFF7F7F7)
private val RED = Color(0xFFE2432F)
private val YELLOW = Color(0xFFFFB72B)
private val GREEN = Color(0xFF166B4B)
private val ASLEEP = Color(0xFF413467)
internal val NIGHT = INK
internal val MOONLIGHT = Color(0xFFCDBDF7)

/** One picture of the setup guide, in the units of the approved drawing: where it starts, and how large it is. */
enum class Scene(val top: Float, val width: Float, val height: Float) {
    Welcome(96f, 390f, 412f), Connect(104f, 390f, 188f), NoServer(104f, 390f, 188f), Allow(96f, 390f, 204f), Refused(96f, 390f, 204f),
    Quiet(100f, 390f, 248f), Ready(76f, 390f, 344f), Small(0f, 126f, 206f), SmallTrouble(0f, 126f, 206f), Help(40f, 390f, 222f),
}

/** Decoration only: the words next to it say the same. It fits the room, and stands on its lower edge. */
@Composable
fun SetupArt(scene: Scene, modifier: Modifier) {
    val line = MaterialTheme.colorScheme.primary
    val trouble = MaterialTheme.colorScheme.error
    val ground = colorResource(R.color.quiet_ground)
    val icon = painterResource(R.drawable.notify_launcher_foreground)
    val behind = colorResource(R.color.notify_launcher_background)
    Canvas(modifier.clipToBounds()) {
        val fit = minOf(size.width / scene.width, size.height / scene.height)
        withTransform({
            translate((size.width - scene.width * fit) / 2, size.height - scene.height * fit)
            scale(fit, fit, Offset.Zero)
            translate(0f, -scene.top)
        }) {
            when (scene) {
                Scene.Welcome -> {
                    phone(91f, 104f, 208f, 480f, 13f)
                    drawLine(SOFT, Offset(141f, 292f), Offset(141f, 508f), 4f)
                    listOf(Triple(338f, 92f, 58f), Triple(400f, 76f, 88f), Triple(462f, 88f, 50f)).forEachIndexed { place, (y, title, text) ->
                        drawCircle(PAPER, 11f, Offset(141f, y))
                        if (place > 0) drawCircle(SCREEN, 7f, Offset(141f, y))
                        bar(PAPER, 166f, y - 13, title, 11f)
                        bar(SOFT, 166f, y + 5, text, 9f)
                    }
                    largeAlert(184f, done = false)
                }
                Scene.Ready -> {
                    phone(107f, 84f, 176f, 480f, 11f)
                    largeAlert(176f, done = true)
                }
                Scene.Connect, Scene.NoServer -> {
                    if (scene == Scene.Connect) {
                        drawLine(line, Offset(146f, 191f), Offset(262f, 191f), 5f)
                        drawCircle(line, 13.5f, Offset(206f, 191f))
                        drawCircle(ground, 8.5f, Offset(206f, 191f))
                    } else {
                        for (from in listOf(158f, 232f)) drawLine(trouble, Offset(from, 191f), Offset(from + 26, 191f), 5f, StrokeCap.Round, PathEffect.dashPathEffect(floatArrayOf(0.01f, 11f)))
                        drawCircle(trouble, 18f, Offset(206f, 191f))
                        for (way in listOf(1f, -1f)) drawLine(ground, Offset(199f, 191f - 7 * way), Offset(213f, 191f + 7 * way), 4f, StrokeCap.Round)
                    }
                    server(40f, 125f)
                    phone(254f, 112f, 96f, 280f, 8f)
                    appIcon(icon, behind, Offset(272f, 163f), 60f)
                }
                Scene.Allow, Scene.Refused -> {
                    phone(135f, 104f, 120f, 300f, 8f, ASLEEP)
                    drawPath(shape("M206 146a11 11 0 1 1-13-13a9 9 0 0 0 13 13z"), MOONLIGHT)
                    if (scene == Scene.Allow) alert(87f, 176f, 216f)
                    else drawRoundRect(line, Offset(87f, 176f), Size(216f, 66f), CornerRadius(25f), Stroke(4f, cap = StrokeCap.Round, pathEffect = PathEffect.dashPathEffect(floatArrayOf(2f, 10f))))
                }
                Scene.Quiet -> night()
                Scene.Help -> {
                    phone(135f, 64f, 120f, 300f, 8f)
                    question(87f, 126f)
                }
                Scene.Small, Scene.SmallTrouble -> {
                    phone(20f, 0f, 86f, 206f, 8f)
                    drawRoundRect(INK, Offset(0f, 44f), Size(126f, 56f), CornerRadius(22f))
                    drawRoundRect(Color.White, Offset(7f, 51f), Size(112f, 42f), CornerRadius(15f))
                    drawCircle(if (scene == Scene.Small) RED else YELLOW, 11f, Offset(30f, 72f))
                    bar(INK, 50f, 62f, 54f, 8f)
                    bar(SOFT, 50f, 76f, 34f, 7f)
                }
            }
        }
    }
}

private fun shape(path: String): Path = PathParser().parsePathString(path).toPath()

private fun DrawScope.bar(color: Color, x: Float, y: Float, width: Float, height: Float) =
    drawRoundRect(color, Offset(x, y), Size(width, height), CornerRadius(height / 2))

private fun DrawScope.phone(x: Float, y: Float, width: Float, height: Float, frame: Float, screen: Color = SCREEN) {
    drawRoundRect(INK, Offset(x, y), Size(width, height), CornerRadius(width * 0.22f))
    drawRoundRect(screen, Offset(x + frame, y + frame), Size(width - 2 * frame, height - 2 * frame), CornerRadius(width * 0.16f))
    val camera = width * 0.25f
    bar(INK, x + (width - camera) / 2, y + frame * 2, camera, camera * 0.3f)
}

private fun DrawScope.server(x: Float, y: Float) = repeat(3) {
    val top = y + it * 46
    drawRoundRect(INK, Offset(x, top), Size(112f, 40f), CornerRadius(13f))
    drawRoundRect(SCREEN, Offset(x + 7, top + 7), Size(98f, 26f), CornerRadius(7f))
    drawCircle(PAPER, 5f, Offset(x + 22, top + 20))
    bar(INK, x + 58, top + 17, 36f, 6f)
}

private fun DrawScope.alert(x: Float, y: Float, width: Float) {
    drawRoundRect(INK, Offset(x, y), Size(width, 66f), CornerRadius(25f))
    drawRoundRect(Color.White, Offset(x + 7, y + 7), Size(width - 14, 52f), CornerRadius(18f))
    drawCircle(RED, 13f, Offset(x + 33, y + 33))
    bar(INK, x + 56, y + 19, width - 82, 11f)
    bar(SOFT, x + 56, y + 38, (width - 82) * 0.6f, 9f)
}

private fun DrawScope.question(x: Float, y: Float) {
    drawRoundRect(INK, Offset(x, y), Size(216f, 76f), CornerRadius(28f))
    drawRoundRect(Color.White, Offset(x + 7, y + 7), Size(202f, 62f), CornerRadius(21f))
    drawCircle(YELLOW, 20f, Offset(x + 40, y + 38))
    translate(x, y) { drawPath(shape("M33.500 33.500a6.500 6.500 0 1 1 10.200 5.300c-2.300 1.600-3.700 2.500-3.700 4.700"), INK, style = Stroke(4f, cap = StrokeCap.Round)) }
    drawCircle(INK, 2.6f, Offset(x + 40, y + 50))
    bar(INK, x + 73, y + 24, 116f, 11f)
    bar(SOFT, x + 73, y + 43, 70f, 9f)
}

private fun DrawScope.largeAlert(y: Float, done: Boolean) {
    drawRoundRect(INK, Offset(37f, y), Size(316f, 108f), CornerRadius(42f))
    drawRoundRect(Color.White, Offset(50f, y + 13), Size(290f, 82f), CornerRadius(30f))
    drawCircle(if (done) GREEN else RED, 22f, Offset(93f, y + 54))
    if (done) translate(82.5f, y + 47) { drawPath(shape("M0 7.500l7.500 7.500 14-15"), Color.White, style = Stroke(5f, cap = StrokeCap.Round, join = StrokeJoin.Round)) }
    bar(INK, 131f, y + 31, 172f, 18f)
    bar(SOFT, 131f, y + 61, 104f, 16f)
}

/** The official icon, cut out of its layers as Android does it. */
private fun DrawScope.appIcon(icon: Painter, behind: Color, at: Offset, side: Float) = translate(at.x, at.y) {
    clipPath(Path().apply { addRoundRect(RoundRect(0f, 0f, side, side, CornerRadius(side * 0.27f))) }) {
        drawRect(behind, size = Size(side, side))
        val whole = side * 116 / 72
        translate((side - whole) / 2, (side - whole) / 2) { with(icon) { draw(Size(whole, whole)) } }
    }
}

/** One night, from the evening to the morning. */
private fun DrawScope.night() {
    listOf(
        Triple(62f, 128f, 2f), Triple(108f, 196f, 1.6f), Triple(150f, 118f, 1.8f), Triple(262f, 112f, 2.2f),
        Triple(318f, 150f, 1.7f), Triple(344f, 214f, 2f), Triple(96f, 150f, 1.4f), Triple(286f, 196f, 1.5f),
    ).forEach { (x, y, radius) -> drawCircle(MOONLIGHT, radius, Offset(x, y)) }
    val corner = Offset(195f - 171.6f, 403.6f - 171.6f)
    val round = Size(343.2f, 343.2f)
    drawArc(SCREEN, 205.4f, 129.2f, false, corner, round, style = Stroke(4f))
    drawArc(MOONLIGHT, 221.3f, 97.4f, false, corner, round, style = Stroke(6f))
    drawPath(shape("M222 196a34 34 0 1 1-41-41a27 27 0 0 0 41 41z"), Color(0xFFF4F0FF))
    drawCircle(MOONLIGHT, 16f, Offset(66f, 290f))
    drawCircle(NIGHT, 10f, Offset(66f, 290f))
    drawCircle(Color(0xFFFFC77D), 13f, Offset(324f, 290f))
}

/** Where the person is: done, now, still to come. The line is the one of the inbox. */
@Composable
internal fun Progress(step: Int, description: String, modifier: Modifier, color: Color, onColor: Color, rail: Color, ground: Color) {
    Canvas(modifier.fillMaxWidth().height(24.dp).semantics { contentDescription = description }) {
        val radius = 11.dp.toPx()
        val y = size.height / 2
        // It leads the way that people read.
        val forward = layoutDirection == LayoutDirection.Ltr
        fun x(place: Int) = (radius + (size.width - 2 * radius) * (place - 1) / 3).let { if (forward) it else size.width - it }
        for (place in 1..3) drawLine(if (place < step) color else rail, Offset(x(place), y), Offset(x(place + 1), y), 3.dp.toPx())
        for (place in 1..4) {
            val at = Offset(x(place), y)
            when {
                place < step -> {
                    drawCircle(color, radius, at)
                    val unit = 14.dp.toPx() / 24
                    val check = Path().apply { moveTo(at.x - 7 * unit, at.y + 0.5f * unit); lineTo(at.x - 2.5f * unit, at.y + 5 * unit); lineTo(at.x + 7 * unit, at.y - 4.5f * unit) }
                    drawPath(check, onColor, style = Stroke(3.2f * unit, cap = StrokeCap.Round, join = StrokeJoin.Round))
                }
                place == step -> { drawCircle(color, radius, at); drawCircle(ground, 5.dp.toPx(), at) }
                else -> { drawCircle(rail, 7.dp.toPx(), at); drawCircle(ground, 4.dp.toPx(), at) }
            }
        }
    }
}
