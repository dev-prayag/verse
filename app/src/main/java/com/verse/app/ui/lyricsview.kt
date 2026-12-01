package com.verse.app.ui

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import com.verse.app.R
import com.verse.app.data.AnimMode
import com.verse.app.data.LyricLine
import com.verse.app.data.LyricWord
import com.verse.app.data.LyricsState
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

private const val REST_TEXT = "♪ ♪ ♪"
private const val WORD_GAP = 0.26f
private const val LINE_ENTER_MS = 380f
private const val LINE_ENTER_SHIFT_DP = 10f
private const val PLAIN_SCALE = 1.1f
private const val TAU = 6.2831855f

private val GRAY = 0xFF666666.toInt()
private val WHITE = 0xFFFFFFFF.toInt()
private val REST = 0xFF555555.toInt()
private val DIM = 0xFF4A4A4A.toInt()
private val SOFT = 0xFFE8E8E8.toInt()

private val GLOW_RADII = floatArrayOf(40.7f, 21.6f, 7.8f)
private val GLOW_ALPHA = intArrayOf(153, 230, 255)
private val GLOW_RGB = intArrayOf(0x78BEFF, 0x78BEFF, 0xFFFFFF)

private val EASE = PathInterpolator(0.25f, 0.1f, 0.25f, 1f)
private val EASE_OUT = PathInterpolator(0f, 0f, 0.58f, 1f)
private val POP = PathInterpolator(0.34f, 1.8f, 0.64f, 1f)
private val BOUNCE = PathInterpolator(0.3f, 2.2f, 0.5f, 1f)

private class Frag(val w: LyricWord, val width: Float)

class LyricsView(context: Context) : View(context) {

    enum class Kind { CAPSULE, STACK }

    var kind = Kind.CAPSULE
    var mode = AnimMode.SWEEP
        set(v) { if (field != v) { field = v; invalidate() } }
    var animated = true
        set(v) { if (field != v) { field = v; invalidate() } }
    var frameMs = 33L
    var clock: () -> Long = { 0L }
    var staticColor = 0xFFEDEDED.toInt()
    var contextColor = 0xFF7B7B84.toInt()

    var centered = false
        set(v) { if (field != v) { field = v; reset() } }
    var lyrics: LyricsState = LyricsState.Idle
        set(v) { if (field !== v) { field = v; reset(); invalidate() } }
    var playing = false
        set(v) { if (field != v) { field = v; invalidate() } }

    private val d = resources.displayMetrics.density
    private var curSize = 14f * d
    private var ctxSize = 14f * d

    private val loadingText = resources.getString(R.string.lyrics_loading)
    private val unsyncedText = resources.getString(R.string.lyrics_unsynced)
    private val missingText = resources.getString(R.string.lyrics_missing)

    private val curPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textSize = curSize
    }
    private val ctxPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textSize = ctxSize
    }
    private val plainPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textSize = ctxSize * PLAIN_SCALE
    }
    private val msgPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val fm = Paint.FontMetrics()
    private val fadeMatrix = Matrix()
    private val blurs = HashMap<Int, BlurMaskFilter>()
    private var barShader: LinearGradient? = null
    private var fadeShader: LinearGradient? = null
    private var fadeColor = 0

    private class Placed(val w: LyricWord, val x: Float, val row: Int, val width: Float)

    private val placed = ArrayList<Placed>()
    private val ctxLayouts = HashMap<Int, StaticLayout>()
    private var plainLayout: StaticLayout? = null
    private var plainFor: List<String>? = null
    private var plainY = Float.NaN
    private var rowsCount = 1
    private var lineH = 0f
    private var totalW = 0f
    private var restLine = false
    private var curIdx = Int.MIN_VALUE
    private var placedFor: List<LyricLine>? = null
    private var changedAt = 0L
    private var scrollX = 0f
    private var lastDrawAt = 0L
    private var frameDt = 16f
    private val tick = Runnable { invalidate() }

    fun setSizes(current: Float, context: Float) {
        if (current == curSize && context == ctxSize) return
        curSize = current
        ctxSize = context
        curPaint.textSize = current
        ctxPaint.textSize = context
        plainPaint.textSize = context * PLAIN_SCALE
        reset()
        invalidate()
    }

    private fun reset() {
        curIdx = Int.MIN_VALUE
        placedFor = null
        ctxLayouts.clear()
        plainLayout = null
        plainFor = null
        plainY = Float.NaN
        barShader = null
        fadeShader = null
        scrollX = 0f
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        reset()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) invalidate() else removeCallbacks(tick)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    override fun onDraw(c: Canvas) {
        if (width == 0 || height == 0) return
        val now = SystemClock.uptimeMillis()
        frameDt = (now - lastDrawAt).coerceIn(1L, 100L).toFloat()
        lastDrawAt = now
        var next = -1L
        when (val st = lyrics) {
            is LyricsState.Ready -> next = drawReady(c, st.lines, clock(), now)
            is LyricsState.Unsynced -> {
                if (kind == Kind.CAPSULE) drawMessage(c, unsyncedText)
                else next = drawPlain(c, st, clock())
            }
            is LyricsState.Loading -> {
                drawLoading(c, now)
                next = if (kind == Kind.CAPSULE) 50L else 80L
            }
            is LyricsState.Missing -> drawMessage(c, if (kind == Kind.CAPSULE) unsyncedText else missingText)
            is LyricsState.Idle -> Unit
        }
        removeCallbacks(tick)
        if (next >= 0L) postDelayed(tick, next)
    }

    private fun drawReady(c: Canvas, lines: List<LyricLine>, t: Long, now: Long): Long {
        val idx = lineIndex(lines, t)
        if (idx != curIdx || placedFor !== lines) {
            if (placedFor !== lines) ctxLayouts.clear()
            curIdx = idx
            placedFor = lines
            buildCurrent(lines, idx)
            changedAt = now
        }
        curPaint.getFontMetrics(fm)

        val e = if (animated) ((now - changedAt) / LINE_ENTER_MS).coerceIn(0f, 1f) else 1f
        val ease = EASE_OUT.getInterpolation(e)
        val shift = (1f - ease) * LINE_ENTER_SHIFT_DP * d
        var busy = e < 1f
        val pl = paddingLeft.toFloat()
        val availW = (width - paddingLeft - paddingRight).toFloat()

        if (kind == Kind.CAPSULE) {
            val top = (height - lineH) / 2f + shift
            c.save()
            c.clipRect(pl, 0f, pl + availW, height.toFloat())
            if (restLine) {
                curPaint.color = withAlpha(REST, ease)
                c.drawText(REST_TEXT, pl, baseOf(top, 0), curPaint)
            } else {
                var target = 0f
                if (totalW > availW && placed.isNotEmpty()) {
                    val p = placed[activeIndex(t)]
                    target = (p.x + p.width / 2f - availW * 0.45f).coerceIn(0f, totalW - availW)
                }
                if (abs(target - scrollX) > 0.5f) {
                    scrollX += (target - scrollX) * (1f - exp(-frameDt / 160f))
                    busy = true
                } else {
                    scrollX = target
                }
                for (p in placed) {
                    busy = drawWord(c, p, pl + p.x - scrollX, baseOf(top, p.row), t, ease) or busy
                }
            }
            c.restore()
        } else {
            val blockH = rowsCount * lineH
            val top = (height - blockH) / 2f + shift
            val gap = ctxSize * 0.45f

            var y = top - gap
            for (k in 1..2) {
                val i = idx - k
                if (i < 0) break
                val sl = ctxLayout(lines, i, availW)
                y -= sl.height
                drawCtx(c, sl, pl, y, if (k == 1) 0.55f else 0.28f)
                y -= gap
            }
            y = top + blockH + gap
            for (k in 1..3) {
                val i = idx + k
                if (i >= lines.size) break
                val sl = ctxLayout(lines, i, availW)
                drawCtx(c, sl, pl, y, when (k) { 1 -> 0.6f; 2 -> 0.38f; else -> 0.2f })
                y += sl.height + gap
            }

            if (restLine) {
                curPaint.color = withAlpha(REST, ease)
                curPaint.textAlign = if (centered) Paint.Align.CENTER else Paint.Align.LEFT
                c.drawText(REST_TEXT, if (centered) pl + availW / 2f else pl, baseOf(top, 0), curPaint)
                curPaint.textAlign = Paint.Align.LEFT
            } else {
                for (p in placed) {
                    busy = drawWord(c, p, pl + p.x, baseOf(top, p.row), t, ease) or busy
                }
            }
        }

        if (busy) return frameMs
        if (!playing) return -1L

        var nextAt = lines.getOrNull(idx + 1)?.startMs ?: Long.MAX_VALUE
        if (animated) {
            val cur = lines.getOrNull(idx)
            if (cur != null) for (w in cur.words) if (w.startMs > t && w.startMs < nextAt) nextAt = w.startMs
        }
        val wait = if (nextAt == Long.MAX_VALUE) 5000L else nextAt - t
        return if (animated) wait.coerceIn(16L, 2000L) else wait.coerceIn(100L, 15000L)
    }

    private fun drawWord(c: Canvas, p: Placed, x: Float, base: Float, t: Long, am: Float): Boolean {
        val w = p.w
        val tp = curPaint
        tp.maskFilter = null
        if (!animated) {
            tp.color = withAlpha(staticColor, am)
            c.drawText(w.text, x, base, tp)
            return false
        }
        val since = (t - w.startMs).toFloat()
        val on = since >= 0f
        var busy = false

        when (mode) {
            AnimMode.SWEEP -> {
                tp.color = withAlpha(GRAY, am)
                c.drawText(w.text, x, base, tp)
                if (on) {
                    val prog = (since / max(1L, w.endMs - w.startMs)).coerceIn(0f, 1f)
                    c.save()
                    c.clipRect(x, base + fm.ascent - 4f, x + p.width * prog, base + fm.descent + 4f)
                    tp.color = withAlpha(WHITE, am)
                    c.drawText(w.text, x, base, tp)
                    c.restore()
                    busy = prog < 1f
                }
            }
            AnimMode.POP -> if (on) {
                val a = ramp(since, 200f, EASE)
                val s = 0.55f + 0.45f * ramp(since, 350f, POP)
                tp.color = withAlpha(WHITE, a * am)
                c.save()
                c.scale(s, s, x + p.width / 2f, base + (fm.ascent + fm.descent) / 2f)
                c.drawText(w.text, x, base, tp)
                c.restore()
                busy = since < 350f
            }
            AnimMode.GLOW -> {
                val held = (w.endMs - w.startMs).toFloat()
                val color: Int
                val glow: Float
                if (t < w.endMs) {
                    color = lerpColor(DIM, WHITE, ramp(since, 350f, EASE))
                    glow = ramp(since, 500f, EASE)
                } else {
                    val after = (t - w.endMs).toFloat()
                    val peak = lerpColor(DIM, WHITE, ramp(held, 350f, EASE))
                    color = lerpColor(peak, SOFT, ramp(after, 350f, EASE))
                    glow = ramp(held, 500f, EASE) * (1f - ramp(after, 500f, EASE))
                }
                if (glow > 0.02f) {
                    for (i in GLOW_RADII.indices) {
                        val a = (GLOW_ALPHA[i] * glow * am).toInt()
                        if (a < 3) continue
                        tp.maskFilter = blur(GLOW_RADII[i] * d)
                        tp.color = (a shl 24) or GLOW_RGB[i]
                        c.drawText(w.text, x, base, tp)
                    }
                    tp.maskFilter = null
                }
                tp.color = withAlpha(color, am)
                c.drawText(w.text, x, base, tp)
                busy = on && since < held + 500f
            }
            AnimMode.BOUNCE -> {
                val a = 0.18f + 0.82f * ramp(since, 200f, EASE)
                val rise = ramp(since, 500f, BOUNCE)
                tp.color = withAlpha(WHITE, a * am)
                c.drawText(w.text, x, base + (1f - rise) * curSize * 0.6f, tp)
                busy = on && since < 500f
            }
            AnimMode.BLUR -> if (on) {
                val e = ramp(since, 550f, EASE)
                val radius = (1f - e) * 16.5f * d
                tp.color = withAlpha(WHITE, e * am)
                if (radius >= 0.5f) tp.maskFilter = blur(radius)
                c.drawText(w.text, x, base + (1f - e) * 5f * d, tp)
                tp.maskFilter = null
                busy = since < 550f
            }
        }
        return busy
    }

    private fun drawCtx(c: Canvas, sl: StaticLayout, x: Float, y: Float, alpha: Float) {
        ctxPaint.color = withAlpha(contextColor, alpha)
        c.save()
        c.translate(x, y)
        sl.draw(c)
        c.restore()
    }

    private fun drawPlain(c: Canvas, st: LyricsState.Unsynced, t: Long): Long {
        val pl = paddingLeft.toFloat()
        val availW = (width - paddingLeft - paddingRight).toFloat()
        val layout = plainLayoutFor(st.lines, availW)
        val h = layout.height.toFloat()
        val progress = if (st.durationMs > 0L) (t.toFloat() / st.durationMs).coerceIn(0f, 1f) else 0f
        val target = if (h <= height * 0.8f) (height - h) / 2f
        else height * 0.4f + (height * 0.2f - h) * progress

        plainY = if (plainY.isNaN() || !animated) target
        else plainY + (target - plainY) * (1f - exp(-frameDt / 300f))
        val settled = abs(target - plainY) < 1f

        val shader = fadeFor()
        fadeMatrix.setTranslate(-pl, -plainY)
        shader.setLocalMatrix(fadeMatrix)
        plainPaint.shader = shader

        c.save()
        c.clipRect(pl, 0f, pl + availW, height.toFloat())
        c.translate(pl, plainY)
        layout.draw(c)
        c.restore()

        return when {
            !settled -> frameMs
            !playing -> -1L
            animated -> 120L
            else -> 1000L
        }
    }

    private fun drawLoading(c: Canvas, now: Long) {
        val pl = paddingLeft.toFloat()
        val availW = (width - paddingLeft - paddingRight).toFloat()
        if (kind == Kind.CAPSULE) {
            msgPaint.textSize = curSize * 0.86f
            msgPaint.color = 0xFFCFCFCF.toInt()
            msgPaint.textAlign = Paint.Align.LEFT
            msgPaint.getFontMetrics(fm)
            val th = fm.descent - fm.ascent
            val barH = max(2f, 2f * d)
            val gap = 5f * d
            val top = (height - (th + gap + barH)) / 2f
            c.drawText(loadingText, pl, top - fm.ascent, msgPaint)

            val by = top + th + gap
            rect.set(pl, by, pl + availW, by + barH)
            barPaint.shader = null
            barPaint.color = 0xFF1C1C1C.toInt()
            c.drawRoundRect(rect, barH, barH, barPaint)

            val bw = availW * 0.4f
            val shader = barShader ?: LinearGradient(
                0f, 0f, bw, 0f, intArrayOf(0x00FFFFFF, 0xFFFFFFFF.toInt(), 0x00FFFFFF), null, Shader.TileMode.CLAMP
            ).also { barShader = it }
            val phase = (now % 1200L) / 1200f
            c.save()
            c.clipRect(rect)
            c.translate(pl - bw + (availW + bw) * phase, by)
            barPaint.shader = shader
            c.drawRect(0f, 0f, bw, barH, barPaint)
            barPaint.shader = null
            c.restore()
        } else {
            val pulse = 0.65f + 0.35f * sin(now / 1400f * TAU)
            drawText(c, loadingText, withAlpha(0xFF8A8A92.toInt(), pulse), curSize * 0.8f)
        }
    }

    private fun drawMessage(c: Canvas, text: String) {
        if (kind == Kind.CAPSULE) drawText(c, text, 0xFF7A7A7A.toInt(), curSize * 0.86f)
        else drawText(c, text, withAlpha(contextColor, 0.8f), curSize * 0.8f)
    }

    private fun drawText(c: Canvas, text: String, color: Int, size: Float) {
        val pl = paddingLeft.toFloat()
        val availW = (width - paddingLeft - paddingRight).toFloat()
        msgPaint.textSize = size
        msgPaint.color = color
        msgPaint.getFontMetrics(fm)
        val centeredText = kind == Kind.STACK && centered
        msgPaint.textAlign = if (centeredText) Paint.Align.CENTER else Paint.Align.LEFT
        val x = if (centeredText) pl + availW / 2f else pl
        c.drawText(text, x, height / 2f - (fm.ascent + fm.descent) / 2f, msgPaint)
        msgPaint.textAlign = Paint.Align.LEFT
    }

    private fun buildCurrent(lines: List<LyricLine>, idx: Int) {
        placed.clear()
        curPaint.getFontMetrics(fm)
        lineH = if (kind == Kind.STACK) curSize * 1.15f else fm.descent - fm.ascent
        scrollX = 0f
        val line = lines.getOrNull(idx)
        if (line == null || line.words.isEmpty()) {
            restLine = true
            rowsCount = 1
            totalW = curPaint.measureText(REST_TEXT)
            return
        }
        restLine = false
        val availW = (width - paddingLeft - paddingRight).toFloat()
        val gap = curSize * WORD_GAP

        val groups = ArrayList<List<Frag>>()
        var group = ArrayList<Frag>()
        for (w in line.words) {
            group.add(Frag(w, curPaint.measureText(w.text)))
            if (!w.joined) {
                groups.add(group)
                group = ArrayList()
            }
        }
        if (group.isNotEmpty()) groups.add(group)

        val rows = ArrayList<ArrayList<List<Frag>>>()
        var row = ArrayList<List<Frag>>()
        var rowX = 0f
        for (g in groups) {
            var gw = 0f
            for (f in g) gw += f.width
            if (kind == Kind.STACK && row.isNotEmpty() && rowX + gw > availW) {
                rows.add(row)
                row = ArrayList()
                rowX = 0f
            }
            row.add(g)
            rowX += gw + gap
        }
        rows.add(row)
        rowsCount = rows.size

        var widest = 0f
        rows.forEachIndexed { r, gs ->
            var rowW = gap * (gs.size - 1)
            for (g in gs) for (f in g) rowW += f.width
            widest = max(widest, rowW)
            var x = if (kind == Kind.STACK && centered) (availW - rowW) / 2f else 0f
            for (g in gs) {
                for (f in g) {
                    placed.add(Placed(f.w, x, r, f.width))
                    x += f.width
                }
                x += gap
            }
        }
        totalW = widest
    }

    private fun baseOf(top: Float, row: Int): Float =
        top + row * lineH + (lineH - (fm.descent - fm.ascent)) / 2f - fm.ascent

    private fun activeIndex(t: Long): Int {
        var a = 0
        for (i in placed.indices) if (placed[i].w.startMs <= t) a = i
        return a
    }

    private fun ctxLayout(lines: List<LyricLine>, i: Int, availW: Float): StaticLayout =
        ctxLayouts.getOrPut(i) {
            val txt = lines[i].text.ifBlank { "♪" }
            StaticLayout.Builder.obtain(txt, 0, txt.length, ctxPaint, availW.toInt().coerceAtLeast(1))
                .setAlignment(if (centered) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL)
                .setMaxLines(2)
                .setEllipsize(TextUtils.TruncateAt.END)
                .setLineSpacing(0f, 1.1f)
                .build()
        }

    private fun plainLayoutFor(lines: List<String>, availW: Float): StaticLayout {
        val cached = plainLayout
        if (cached != null && plainFor === lines) return cached
        val text = lines.joinToString("\n")
        return StaticLayout.Builder.obtain(text, 0, text.length, plainPaint, availW.toInt().coerceAtLeast(1))
            .setAlignment(if (centered) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 1.3f)
            .setIncludePad(false)
            .build()
            .also {
                plainLayout = it
                plainFor = lines
            }
    }

    private fun fadeFor(): LinearGradient {
        val color = withAlpha(staticColor, 0.9f)
        val cached = fadeShader
        if (cached != null && fadeColor == color) return cached
        fadeColor = color
        return LinearGradient(
            0f, 0f, 0f, height.toFloat(),
            intArrayOf(withAlpha(color, 0f), color, color, withAlpha(color, 0f)),
            floatArrayOf(0f, 0.2f, 0.8f, 1f),
            Shader.TileMode.CLAMP
        ).also { fadeShader = it }
    }

    private fun lineIndex(lines: List<LyricLine>, t: Long): Int {
        var lo = 0
        var hi = lines.size - 1
        var ans = -1
        while (lo <= hi) {
            val m = (lo + hi) ushr 1
            if (lines[m].startMs <= t) { ans = m; lo = m + 1 } else hi = m - 1
        }
        return ans
    }

    private fun blur(radius: Float): BlurMaskFilter {
        val key = max(1, (radius * 2f).roundToInt())
        return blurs.getOrPut(key) { BlurMaskFilter(key / 2f, BlurMaskFilter.Blur.NORMAL) }
    }

    private fun ramp(since: Float, duration: Float, curve: Interpolator): Float =
        curve.getInterpolation((since / duration).coerceIn(0f, 1f))

    private fun withAlpha(color: Int, a: Float): Int =
        Color.argb(
            (Color.alpha(color) * a.coerceIn(0f, 1f)).toInt(),
            Color.red(color), Color.green(color), Color.blue(color)
        )

    private fun lerpColor(a: Int, b: Int, t: Float): Int = Color.argb(
        (Color.alpha(a) + (Color.alpha(b) - Color.alpha(a)) * t).toInt(),
        (Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt()
    )
}
