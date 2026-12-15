package fr.amnconseil.vigilis

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.*
import android.view.MotionEvent
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

enum class Tool { CROP, PEN, HIGHLIGHT, ARROW, RECT, BLUR }

/** Zone d'édition : rognage, dessin, surlignage, flèche, cadre, floutage, annulation. */
class EditCanvas(ctx: Context) : View(ctx) {
    var bmp: Bitmap? = null
        set(v) { field = v; resetCrop(); invalidate() }
    var tool = Tool.CROP
        set(v) { if (field != v) { field = v; resetCrop(); invalidate() } }
    var color = Color.RED
    var onChange: () -> Unit = {}
    private val undo = ArrayDeque<Bitmap>()
    val canUndo get() = undo.isNotEmpty()
    var dirty = false; private set

    private val m = Matrix(); private val inv = Matrix()
    private var path: Path? = null
    private var start: PointF? = null; private var cur: PointF? = null
    private var crop = RectF(); private var cropMode = -1
    private var last = PointF()
    private val density = resources.displayMetrics.density

    private fun resetCrop() { bmp?.let { crop = RectF(0f, 0f, it.width.toFloat(), it.height.toFloat()) } }
    val cropChanged get() = bmp?.let { crop.left > 1 || crop.top > 1 || crop.right < it.width - 1 || crop.bottom < it.height - 1 } ?: false

    private fun scale(): Float = bmp?.let { min((width - 32 * density) / it.width, (height - 32 * density) / it.height) } ?: 1f

    private fun updateMatrix() {
        val b = bmp ?: return
        val s = scale()
        m.reset(); m.postScale(s, s); m.postTranslate((width - b.width * s) / 2, (height - b.height * s) / 2)
        m.invert(inv)
    }

    private fun paint(t: Tool): Paint {
        val bw = bmp?.width ?: 1000
        return Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
            color = this@EditCanvas.color
            strokeWidth = when (t) { Tool.HIGHLIGHT -> bw * 0.035f; else -> bw * 0.009f }
            if (t == Tool.HIGHLIGHT) alpha = 95
        }
    }

    override fun onDraw(c: Canvas) {
        val b = bmp ?: return
        updateMatrix()
        c.save(); c.concat(m)
        c.drawBitmap(b, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
        val s = start; val e = cur
        when (tool) {
            Tool.PEN, Tool.HIGHLIGHT -> path?.let { c.drawPath(it, paint(tool)) }
            Tool.ARROW -> if (s != null && e != null) drawArrow(c, s, e, paint(tool))
            Tool.RECT -> if (s != null && e != null) c.drawRect(rect(s, e), paint(tool))
            Tool.BLUR -> if (s != null && e != null) c.drawRect(rect(s, e), Paint().apply {
                style = Paint.Style.FILL; color = Color.argb(110, 255, 255, 255) })
            Tool.CROP -> {
                val dim = Paint().apply { color = Color.argb(150, 0, 0, 0) }
                c.drawRect(0f, 0f, b.width.toFloat(), crop.top, dim)
                c.drawRect(0f, crop.bottom, b.width.toFloat(), b.height.toFloat(), dim)
                c.drawRect(0f, crop.top, crop.left, crop.bottom, dim)
                c.drawRect(crop.right, crop.top, b.width.toFloat(), crop.bottom, dim)
                val sw = 2.5f * density / scale()
                c.drawRect(crop, Paint().apply { style = Paint.Style.STROKE; color = Color.WHITE; strokeWidth = sw })
                val hp = Paint().apply { color = Color.parseColor("#2AA39C") }
                val r = 9 * density / scale()
                listOf(crop.left to crop.top, crop.right to crop.top, crop.left to crop.bottom, crop.right to crop.bottom)
                    .forEach { (x, y) -> c.drawCircle(x, y, r, hp) }
            }
        }
        c.restore()
    }

    private fun rect(a: PointF, b: PointF) = RectF(min(a.x, b.x), min(a.y, b.y), max(a.x, b.x), max(a.y, b.y))

    private fun drawArrow(c: Canvas, a: PointF, b: PointF, p: Paint) {
        c.drawLine(a.x, a.y, b.x, b.y, p)
        val ang = atan2((b.y - a.y).toDouble(), (b.x - a.x).toDouble())
        val len = p.strokeWidth * 4.5f
        for (d in listOf(Math.PI * 0.82, -Math.PI * 0.82)) {
            c.drawLine(b.x, b.y, (b.x + len * cos(ang + d)).toFloat(), (b.y + len * sin(ang + d)).toFloat(), p)
        }
    }

    private fun toImg(e: MotionEvent): PointF {
        val pts = floatArrayOf(e.x, e.y); inv.mapPoints(pts)
        val b = bmp!!
        return PointF(pts[0].coerceIn(0f, b.width.toFloat()), pts[1].coerceIn(0f, b.height.toFloat()))
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val b = bmp ?: return false
        updateMatrix()
        val p = toImg(e)
        when (tool) {
            Tool.CROP -> when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val thr = 32 * density / scale()
                    val corners = listOf(crop.left to crop.top, crop.right to crop.top, crop.left to crop.bottom, crop.right to crop.bottom)
                    cropMode = corners.indexOfFirst { (x, y) -> hypot(x - p.x, y - p.y) < thr }
                    if (cropMode < 0 && crop.contains(p.x, p.y)) cropMode = 4
                    last = p
                }
                MotionEvent.ACTION_MOVE -> {
                    val minS = 40 * density / scale()
                    when (cropMode) {
                        0 -> { crop.left = min(p.x, crop.right - minS); crop.top = min(p.y, crop.bottom - minS) }
                        1 -> { crop.right = max(p.x, crop.left + minS); crop.top = min(p.y, crop.bottom - minS) }
                        2 -> { crop.left = min(p.x, crop.right - minS); crop.bottom = max(p.y, crop.top + minS) }
                        3 -> { crop.right = max(p.x, crop.left + minS); crop.bottom = max(p.y, crop.top + minS) }
                        4 -> {
                            val dx = (p.x - last.x).coerceIn(-crop.left, b.width - crop.right)
                            val dy = (p.y - last.y).coerceIn(-crop.top, b.height - crop.bottom)
                            crop.offset(dx, dy); last = p
                        }
                    }
                    invalidate(); onChange()
                }
            }
            Tool.PEN, Tool.HIGHLIGHT -> when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { path = Path().apply { moveTo(p.x, p.y) } }
                MotionEvent.ACTION_MOVE -> { path?.lineTo(p.x, p.y); invalidate() }
                MotionEvent.ACTION_UP -> { val pp = path; path = null; if (pp != null) commit { it.drawPath(pp, paint(tool)) } }
            }
            else -> when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { start = p; cur = p }
                MotionEvent.ACTION_MOVE -> { cur = p; invalidate() }
                MotionEvent.ACTION_UP -> {
                    val s = start; start = null; cur = null
                    if (s != null && hypot(s.x - p.x, s.y - p.y) > 8) when (tool) {
                        Tool.ARROW -> commit { drawArrow(it, s, p, paint(Tool.ARROW)) }
                        Tool.RECT -> commit { it.drawRect(rect(s, p), paint(Tool.RECT)) }
                        Tool.BLUR -> pixelate(rect(s, p))
                        else -> {}
                    } else invalidate()
                }
            }
        }
        return true
    }

    private fun pushUndo() {
        val b = bmp ?: return
        undo.addLast(b.copy(Bitmap.Config.ARGB_8888, true))
        while (undo.size > 10) undo.removeFirst().recycle()
    }

    private fun commit(block: (Canvas) -> Unit) {
        val b = bmp ?: return
        pushUndo(); block(Canvas(b)); dirty = true; invalidate(); onChange()
    }

    private fun pixelate(r: RectF) {
        val b = bmp ?: return
        val rr = Rect(r.left.toInt(), r.top.toInt(), r.right.toInt(), r.bottom.toInt())
        if (rr.width() < 2 || rr.height() < 2) { invalidate(); return }
        val cell = max(8, b.width / 45)
        val sub = Bitmap.createBitmap(b, rr.left, rr.top, rr.width(), rr.height())
        val small = Bitmap.createScaledBitmap(sub, max(1, rr.width() / cell), max(1, rr.height() / cell), true)
        val big = Bitmap.createScaledBitmap(small, rr.width(), rr.height(), false)
        commit { it.drawBitmap(big, rr.left.toFloat(), rr.top.toFloat(), null) }
    }

    fun applyCrop() {
        val b = bmp ?: return
        if (!cropChanged) return
        pushUndo()
        val r = Rect(crop.left.toInt(), crop.top.toInt(), crop.right.toInt(), crop.bottom.toInt())
        val nb = Bitmap.createBitmap(b, r.left, r.top, r.width(), r.height()).copy(Bitmap.Config.ARGB_8888, true)
        field_set(nb); dirty = true; onChange()
    }

    private fun field_set(nb: Bitmap) { bmp = nb }

    fun undo() {
        if (undo.isEmpty()) return
        bmp = undo.removeLast(); dirty = true; onChange()
    }
}
