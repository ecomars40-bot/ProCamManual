package app.procam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

object Guides {
    val ASPECT_NAMES = listOf("Off", "2.39:1", "2:1", "1.85:1", "4:3", "1:1")
    val ASPECT_VALUES = floatArrayOf(0f, 2.39f, 2f, 1.85f, 4f / 3f, 1f)
}

/** Histogram / waveform / vectorscope drawn from a 160x90 copy of the processed image. */
class ScopeView(ctx: Context) : View(ctx) {
    var mode = 0                // 1 histogram, 2 waveform, 3 vectorscope
    var meanLuma = 0f           // 0..1
    private var px = ByteArray(0)
    private var w = 0
    private var h = 0
    private var pts = FloatArray(0)
    private val bg = Paint().apply { color = Color.argb(180, 0, 0, 0) }
    private val fill = Paint()
    private val grat = Paint().apply { color = Color.argb(70, 255, 255, 255); strokeWidth = 1f; style = Paint.Style.STROKE }
    private val dot = Paint().apply { strokeWidth = 2f; color = Color.argb(110, 90, 255, 130) }

    fun update(data: ByteArray, w: Int, h: Int) {
        px = data; this.w = w; this.h = h
        var s = 0L
        var i = 0
        while (i + 3 < data.size) {
            s += ((data[i].toInt() and 255) * 54 + (data[i + 1].toInt() and 255) * 183 + (data[i + 2].toInt() and 255) * 19) shr 8
            i += 4
        }
        meanLuma = if (w * h > 0) s / (w * h).toFloat() / 255f else 0f
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        if (mode == 0 || px.isEmpty()) return
        val vw = width.toFloat(); val vh = height.toFloat()
        c.drawRoundRect(0f, 0f, vw, vh, 12f, 12f, bg)
        when (mode) { 1 -> histogram(c, vw, vh); 2 -> waveform(c, vw, vh); 3 -> vector(c, vw, vh) }
    }

    private fun drawBins(c: Canvas, bins: IntArray, vw: Float, vh: Float, cap: Float, color: Int, solid: Boolean) {
        val p = Path()
        p.moveTo(0f, vh)
        for (i in bins.indices) {
            val x = vw * i / (bins.size - 1)
            val y = vh - vh * 0.92f * min(1f, bins[i] / cap)
            p.lineTo(x, y)
        }
        p.lineTo(vw, vh)
        p.close()
        fill.color = color
        fill.style = if (solid) Paint.Style.FILL else Paint.Style.STROKE
        fill.strokeWidth = 2f
        c.drawPath(p, fill)
    }

    private fun histogram(c: Canvas, vw: Float, vh: Float) {
        val n = 64
        val hl = IntArray(n); val hr = IntArray(n); val hg = IntArray(n); val hb = IntArray(n)
        var i = 0
        while (i + 3 < px.size) {
            val r = px[i].toInt() and 255; val g = px[i + 1].toInt() and 255; val b = px[i + 2].toInt() and 255
            hr[r * n / 256]++; hg[g * n / 256]++; hb[b * n / 256]++
            hl[((r * 54 + g * 183 + b * 19) shr 8) * n / 256]++
            i += 4
        }
        val cap = w * h * 0.06f
        drawBins(c, hl, vw, vh, cap, Color.argb(90, 255, 255, 255), true)
        drawBins(c, hr, vw, vh, cap, Color.argb(210, 255, 70, 70), false)
        drawBins(c, hg, vw, vh, cap, Color.argb(210, 70, 255, 70), false)
        drawBins(c, hb, vw, vh, cap, Color.argb(210, 90, 130, 255), false)
        for (k in 1..3) c.drawLine(vw * k / 4, 0f, vw * k / 4, vh, grat)
    }

    private fun waveform(c: Canvas, vw: Float, vh: Float) {
        if (pts.size != w * h * 2) pts = FloatArray(w * h * 2)
        var k = 0
        for (y in 0 until h) for (x in 0 until w) {
            val o = (y * w + x) * 4
            val l = (((px[o].toInt() and 255) * 54 + (px[o + 1].toInt() and 255) * 183 + (px[o + 2].toInt() and 255) * 19) shr 8)
            pts[k++] = vw * x / w
            pts[k++] = vh - vh * l / 255f
        }
        c.drawPoints(pts, 0, k, dot)
        for (q in 1..3) c.drawLine(0f, vh * q / 4, vw, vh * q / 4, grat)
    }

    private fun vector(c: Canvas, vw: Float, vh: Float) {
        val cx = vw / 2; val cy = vh / 2; val rad = min(vw, vh) / 2 * 0.9f
        if (pts.size != w * h * 2) pts = FloatArray(w * h * 2)
        var k = 0
        var i = 0
        while (i + 3 < px.size) {
            val r = (px[i].toInt() and 255) / 255f; val g = (px[i + 1].toInt() and 255) / 255f; val b = (px[i + 2].toInt() and 255) / 255f
            val cb = -0.1687f * r - 0.3313f * g + 0.5f * b
            val cr = 0.5f * r - 0.4187f * g - 0.0813f * b
            pts[k++] = cx + cb * 2 * rad
            pts[k++] = cy - cr * 2 * rad
            i += 4
        }
        c.drawCircle(cx, cy, rad, grat)
        c.drawLine(cx - rad, cy, cx + rad, cy, grat)
        c.drawLine(cx, cy - rad, cx, cy + rad, grat)
        c.drawPoints(pts, 0, k, dot)
    }
}

/** Framing overlays (preview only): thirds, centre marker, safe areas, aspect guide, horizon level. */
class GuidesView(ctx: Context) : View(ctx) {
    var contentAspect = 16f / 9f
    var thirds = false
    var center = false
    var safe = false
    var aspectIdx = 0
    var levelDeg: Float? = null

    private val line = Paint().apply { color = Color.argb(160, 255, 255, 255); strokeWidth = 2f; style = Paint.Style.STROKE }
    private val shade = Paint().apply { color = Color.argb(140, 0, 0, 0); style = Paint.Style.FILL }
    private val lvl = Paint().apply { strokeWidth = 4f; style = Paint.Style.STROKE }

    override fun onDraw(c: Canvas) {
        val vw = width.toFloat(); val vh = height.toFloat()
        var w = vw; var h = vh
        if (vw / vh > contentAspect) w = vh * contentAspect else h = vw / contentAspect
        val l = (vw - w) / 2; val t = (vh - h) / 2
        if (thirds) {
            for (i in 1..2) {
                c.drawLine(l + w * i / 3, t, l + w * i / 3, t + h, line)
                c.drawLine(l, t + h * i / 3, l + w, t + h * i / 3, line)
            }
        }
        if (center) {
            val cx = l + w / 2; val cy = t + h / 2
            c.drawLine(cx - 24f, cy, cx + 24f, cy, line)
            c.drawLine(cx, cy - 24f, cx, cy + 24f, line)
        }
        if (safe) {
            for (f in floatArrayOf(0.9f, 0.8f)) {
                val iw = w * f; val ih = h * f
                c.drawRect(l + (w - iw) / 2, t + (h - ih) / 2, l + (w + iw) / 2, t + (h + ih) / 2, line)
            }
        }
        val r = Guides.ASPECT_VALUES.getOrElse(aspectIdx) { 0f }
        if (r > 0f) {
            var gw = w; var gh = h
            if (r > w / h) gh = w / r else gw = h * r
            val gl = l + (w - gw) / 2; val gt = t + (h - gh) / 2
            c.drawRect(l, t, l + w, gt, shade); c.drawRect(l, gt + gh, l + w, t + h, shade)
            c.drawRect(l, gt, gl, gt + gh, shade); c.drawRect(gl + gw, gt, l + w, gt + gh, shade)
            c.drawRect(gl, gt, gl + gw, gt + gh, line)
        }
        levelDeg?.let { d ->
            val cx = vw / 2; val cy = vh / 2; val half = vw * 0.12f
            val a = Math.toRadians(-d.toDouble())
            val dx = (Math.cos(a) * half).toFloat(); val dy = (Math.sin(a) * half).toFloat()
            lvl.color = if (abs(d) < 1f) Color.rgb(60, 220, 120) else Color.rgb(255, 196, 0)
            c.drawLine(cx - dx, cy - dy, cx + dx, cy + dy, lvl)
            c.drawLine(cx - half * 1.4f, cy, cx - half * 1.15f, cy, line)
            c.drawLine(cx + half * 1.15f, cy, cx + half * 1.4f, cy, line)
        }
    }
}

/** Audio level meter fed by the recorder's real peak amplitude. */
class LevelBar(ctx: Context) : View(ctx) {
    private var level = 0f
    private var peak = 0f
    private var clip = false
    private val bg = Paint().apply { color = Color.argb(140, 0, 0, 0) }
    private val bar = Paint()
    private val pk = Paint().apply { color = Color.WHITE }

    fun setLevel(amp: Int) {
        val db = if (amp <= 0) -90.0 else 20.0 * log10(amp / 32767.0)
        level = ((db + 60.0) / 60.0).toFloat().coerceIn(0f, 1f)
        peak = max(level, peak - 0.015f)
        clip = db > -1.0
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        c.drawRect(0f, 0f, w, h, bg)
        bar.color = if (clip) Color.RED else if (level > 0.85f) Color.rgb(255, 196, 0) else Color.rgb(60, 200, 120)
        c.drawRect(0f, 0f, w * level, h, bar)
        c.drawRect(w * peak - 2f, 0f, w * peak, h, pk)
    }
}
