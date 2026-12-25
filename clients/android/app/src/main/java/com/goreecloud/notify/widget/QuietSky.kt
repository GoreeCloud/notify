package com.goreecloud.notify.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import com.goreecloud.notify.R
import com.goreecloud.notify.net.QuietHours
import java.time.LocalTime

/**
 * The picture behind the quiet hours widget: night with a moon while they are on, day with a sun while they
 * are off. It is drawn at the widget's own size, because Android stretches ready-made pictures. All positions
 * come from the approved drawing.
 */
class QuietSky(private val context: Context) {
    private val density = context.resources.displayMetrics.density

    /** With [now], the line from noon to noon shows the quiet time and where the day stands. */
    fun draw(room: Room, shape: Shape, night: Boolean, hours: QuietHours?, now: LocalTime?): Bitmap {
        val w = room.width.coerceIn(60, 700).toFloat()
        val h = room.height.coerceIn(40, 400).toFloat()
        val picture = Bitmap.createBitmap((w * density).toInt(), (h * density).toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(picture)
        canvas.scale(density, density)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        // Android 12 and later round the corners too. Older versions do not.
        canvas.clipPath(Path().apply { addRoundRect(RectF(0f, 0f, w, h), CORNER, CORNER, Path.Direction.CW) })
        canvas.drawColor(context.getColor(if (night) R.color.widget_night else R.color.widget_off))
        if (shape == Shape.Slim) return picture

        val wide = shape != Shape.Small
        val star = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFD6C8F7.toInt() }
        when {
            night && wide -> {
                icon(canvas, R.drawable.widget_moon, w - 90, 18f, 68f)
                // Where it is narrow, the words reach this far.
                if (w >= 300) canvas.drawCircle(w - 112, 36f, 2.5f, star)
                canvas.drawCircle(w - 20, 34f, 3f, star)
                canvas.drawCircle(w - 104, 92f, 2f, star)
            }
            night -> {
                icon(canvas, R.drawable.widget_moon, w - 54, 16f, 42f)
                canvas.drawCircle(w - 14, 66f, 2.5f, star)
                canvas.drawCircle(w - 64, 84f, 2f, star)
            }
            wide -> icon(canvas, R.drawable.widget_sun, w - 104, 8f, 84f)
            else -> icon(canvas, R.drawable.widget_sun, w - 73.5f, 14.5f, 63f)
        }
        // The hill keeps its height above the lower edge, whatever the widget's size.
        val hill = if (wide) floatArrayOf(116f, 60f, 92f, 130f, 116f, 200f, 114f, 300f, 104f, 342f, 92f) else floatArrayOf(114f, 40f, 94f, 84f, 110f, 112f, 112f, 150f, 106f, 164f, 98f)
        val across = w / if (wide) 342f else 164f
        fun x(value: Float) = value * across
        fun y(value: Float) = h - (164f - value)
        paint.color = context.getColor(if (night) R.color.widget_night_hill else R.color.widget_off_hill)
        canvas.drawPath(
            Path().apply {
                moveTo(0f, y(hill[0]))
                cubicTo(x(hill[1]), y(hill[2]), x(hill[3]), y(hill[4]), x(hill[5]), y(hill[6]))
                // A smooth join: the first handle mirrors the last one.
                cubicTo(x(2 * hill[5] - hill[3]), y(2 * hill[6] - hill[4]), x(hill[7]), y(hill[8]), x(hill[9]), y(hill[10]))
                lineTo(w, h)
                lineTo(0f, h)
                close()
            },
            paint,
        )
        if (wide && hours != null && now != null) day(canvas, paint, w, h, hours, now)
        return picture
    }

    private fun day(canvas: Canvas, paint: Paint, w: Float, h: Float, hours: QuietHours, now: LocalTime) {
        val left = 18f
        val length = w - left - 110
        val middle = h - 30
        fun bar(from: Float, to: Float, color: Int) {
            paint.color = color
            canvas.drawRoundRect(left + from * length, middle - 6, left + to * length, middle + 6, 6f, 6f, paint)
        }
        val start = fromNoon(hours.start)
        val end = fromNoon(hours.end)
        val quiet = 0xFFFFB72B.toInt()
        val rest = 0xFF7A5BC7.toInt()
        bar(0f, 1f, if (start < end) rest else quiet)
        // Quiet over noon: then the loud part is the piece in the middle.
        if (start < end) bar(start, end, quiet) else bar(end, start, rest)
        val x = left + 6 + fromNoon(now) * (length - 12)
        paint.color = 0xFF2A1A4A.toInt()
        canvas.drawCircle(x, middle, 10f, paint)
        paint.color = 0xFFFFFFFF.toInt()
        canvas.drawCircle(x, middle, 6f, paint)
    }

    private fun icon(canvas: Canvas, drawable: Int, left: Float, top: Float, size: Float) {
        val picture = context.getDrawable(drawable) ?: return
        canvas.save()
        canvas.translate(left, top)
        // Whole pixels, so that nothing is rounded away at small sizes.
        val pixels = (size * density).toInt()
        canvas.scale(size / pixels, size / pixels)
        picture.setBounds(0, 0, pixels, pixels)
        picture.draw(canvas)
        canvas.restore()
    }

    private companion object {
        const val CORNER = 28f
    }
}
