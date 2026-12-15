package com.webbookarchiver.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.FrameLayout
import com.webbookarchiver.core.avatar.AvatarKind
import com.webbookarchiver.core.avatar.AvatarSpec
import com.webbookarchiver.core.avatar.Box
import com.webbookarchiver.core.avatar.Expression
import com.webbookarchiver.core.avatar.MouthShape
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * Dibuja el avatar y lo anima en 2D, sin modelos pesados: respiración, balanceo
 * de la cabeza, parpadeo, cejas, sonrisa y la boca siguiendo a la voz.
 *
 * - Cara (foto, dibujo, animal): la imagen se deforma con una malla
 *   (drawBitmapMesh): baja la mandíbula, se estiran o redondean los labios, se
 *   levantan las cejas; encima se pinta el interior de la boca y los párpados
 *   con el color de la propia piel.
 * - Objeto (o el personaje integrado, un libro): la imagen se estira y encoge
 *   al hablar y lleva ojos y boca de dibujo animado.
 */
class AvatarView(context: Context) : FrameLayout(context) {

    init { setWillNotDraw(false) }

    /** Avatar animado de Infinito Avatares (clips por estado), si lo es. */
    private var muse: MusePlayer? = null

    /** Forma de la boca en cada instante (la da la voz). */
    var mouth: (Long) -> MouthShape = { MouthShape.REST }
    var expression: Expression = Expression.NEUTRAL
        set(v) {
            if (field != v) {
                field = v
                exprSince = SystemClock.uptimeMillis()
                muse?.setState(when (v) {
                    Expression.THINKING -> "waiting_for_subagents"
                    Expression.NEUTRAL, Expression.SORRY -> "idle"
                    else -> "working"
                })
            }
        }

    /** Una frase que dice el avatar (los animados cambian de clip con sus palabras clave). */
    fun speaking(text: String) { muse?.speaking(text) }

    /** Fin de una respuesta o de un libro: «¡hecho!» en los avatares animados. */
    fun milestone() { muse?.setState("milestone_level_up") }

    /** Modo de colocación: imagen entera, sin animar, y cada toque devuelve un punto (0..1). */
    var editMode = false
        set(v) { field = v; rebuild() }
    var onPick: ((Float, Float) -> Unit)? = null
    /** Puntos ya colocados a mano, para dibujarlos en el modo de colocación. */
    var marks: List<Pair<Float, Float>> = emptyList()
        set(v) { field = v; invalidate() }

    private var spec = AvatarSpec()
    private var dir: File? = null
    private var source: Bitmap? = null
    private var crop: Bitmap? = null
    /** Recorte mostrado, en coordenadas 0..1 de la imagen. */
    private var cropBox = Box(0f, 0f, 1f, 1f)
    private val dst = RectF()
    private var exprSince = 0L

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val path = Path()

    private val mesh = 20
    private val verts = FloatArray((mesh + 1) * (mesh + 1) * 2)

    // Parpadeo y mirada.
    private var nextBlink = 0L
    private var blinkStart = -1L
    private var nextGlance = 0L
    private var gazeX = 0f
    private var gazeY = 0f
    private var skinLeft = Color.rgb(200, 160, 140)
    private var skinRight = Color.rgb(200, 160, 140)
    private var lipColor = Color.rgb(150, 70, 70)

    fun setAvatar(spec: AvatarSpec, dir: File) {
        this.spec = spec
        this.dir = dir
        muse?.dispose()
        muse = spec.muse?.let { MusePlayer(this, it, dir) }
        source?.recycle()
        source = if (muse == null) spec.image?.let { loadBitmap(File(dir, it)) } else null
        rebuild()
    }

    val currentSpec: AvatarSpec get() = spec

    private fun loadBitmap(f: File): Bitmap? = try {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        var sample = 1
        while (max(o.outWidth, o.outHeight) / sample > 1400) sample *= 2
        BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample })
    } catch (_: Throwable) {
        null
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        muse?.onSizeChanged()
        rebuild()
    }

    private fun rebuild() {
        crop?.let { if (it !== source) it.recycle() }
        crop = null
        val src = source
        if (src == null || width == 0 || height == 0) { invalidate(); return }
        val face = spec.face
        cropBox = if (editMode || spec.kind == AvatarKind.OBJECT || face == null) Box(0f, 0f, 1f, 1f)
        else bust(face, src.width.toFloat() / src.height, width.toFloat() / height)
        val l = (cropBox.x * src.width).toInt().coerceIn(0, src.width - 1)
        val t = (cropBox.y * src.height).toInt().coerceIn(0, src.height - 1)
        val cw = (cropBox.w * src.width).toInt().coerceIn(1, src.width - l)
        val ch = (cropBox.h * src.height).toInt().coerceIn(1, src.height - t)
        crop = if (l == 0 && t == 0 && cw == src.width && ch == src.height) src else Bitmap.createBitmap(src, l, t, cw, ch)
        cropBox = Box(l.toFloat() / src.width, t.toFloat() / src.height, cw.toFloat() / src.width, ch.toFloat() / src.height)
        // La imagen entera cabe en la vista; con la cara, el busto la llena.
        val c = crop!!
        val scale = if (editMode || spec.kind == AvatarKind.OBJECT) min(width.toFloat() / c.width, height.toFloat() / c.height) * 0.92f
        else max(width.toFloat() / c.width, height.toFloat() / c.height)
        val dw = c.width * scale
        val dh = c.height * scale
        dst.set((width - dw) / 2, (height - dh) / 2, (width + dw) / 2, (height + dh) / 2)
        sampleColors(src)
        invalidate()
    }

    /** Recorte tipo busto alrededor de la cara con la forma de la vista. */
    private fun bust(face: Box, imgAspect: Float, viewAspect: Float): Box {
        var w = face.w * 2.2f
        var h = face.h * 2.4f
        // Pasar a la forma de la vista (ancho/alto en píxeles).
        val aspectNorm = viewAspect / imgAspect
        if (w / h > aspectNorm) h = w / aspectNorm else w = h * aspectNorm
        if (w > 1f) { h /= w; w = 1f }
        if (h > 1f) { w /= h; h = 1f }
        val cx = face.cx.coerceIn(w / 2, 1 - w / 2)
        val cy = (face.cy + face.h * 0.2f).coerceIn(h / 2, 1 - h / 2)
        return Box(cx - w / 2, cy - h / 2, w, h)
    }

    private fun sampleColors(src: Bitmap) {
        fun avg(b: Box?): Int? {
            if (b == null) return null
            var r = 0L; var g = 0L; var bl = 0L; var n = 0
            val x0 = (b.x * src.width).toInt(); val x1 = (b.right * src.width).toInt()
            val y0 = (b.y * src.height).toInt(); val y1 = (b.bottom * src.height).toInt()
            val step = max(1, (x1 - x0) / 8)
            var y = y0
            while (y <= y1) {
                var x = x0
                while (x <= x1) {
                    if (x in 0 until src.width && y in 0 until src.height) {
                        val p = src.getPixel(x, y)
                        r += Color.red(p); g += Color.green(p); bl += Color.blue(p); n++
                    }
                    x += step
                }
                y += step
            }
            return if (n == 0) null else Color.rgb((r / n).toInt(), (g / n).toInt(), (bl / n).toInt())
        }
        // Piel: justo encima de cada ojo (entre el ojo y la ceja).
        spec.leftEye?.let { e -> avg(Box(e.x + e.w * 0.2f, e.y - e.h * 0.9f, e.w * 0.6f, e.h * 0.5f))?.let { skinLeft = it } }
        spec.rightEye?.let { e -> avg(Box(e.x + e.w * 0.2f, e.y - e.h * 0.9f, e.w * 0.6f, e.h * 0.5f))?.let { skinRight = it } }
        spec.mouth?.let { m -> avg(Box(m.x + m.w * 0.3f, m.cy - m.h * 0.2f, m.w * 0.4f, m.h * 0.4f))?.let { lipColor = it } }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!editMode || onPick == null) return super.onTouchEvent(e)
        if (e.action == MotionEvent.ACTION_UP && dst.width() > 0) {
            val u = ((e.x - dst.left) / dst.width()).coerceIn(0f, 1f)
            val v = ((e.y - dst.top) / dst.height()).coerceIn(0f, 1f)
            onPick?.invoke(cropBox.x + u * cropBox.w, cropBox.y + v * cropBox.h)
        }
        return true
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        crop?.let { if (it !== source) it.recycle() }
        source?.recycle()
        crop = null
        source = null
        muse?.dispose()
        muse = null
    }

    // ------------------------------------------------------------------ dibujo
    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        muse?.let { m ->
            m.draw(canvas)
            if (isShown) postInvalidateDelayed(33)
            return
        }
        if (editMode) { drawEdit(canvas); return }
        val m = mouth(now)
        val t = now / 1000f
        val talking = m.open > 0.05f
        // Respiración y balanceo de la cabeza; al hablar, un poco más de movimiento.
        val breath = 1f + 0.008f * sin(t * 2 * PI.toFloat() / 4f)
        var tilt = 1.2f * sin(t * 2 * PI.toFloat() / 7f) + if (talking) 1.5f * sin(t * 5.3f) * m.open else 0f
        tilt += when (expression) {
            Expression.CURIOUS -> 5f
            Expression.THINKING -> -4f + 1.5f * sin(t * 1.3f)
            Expression.SORRY -> -3f
            else -> 0f
        }
        val pop = if (expression == Expression.SURPRISED) 1f + 0.04f * exp(-(now - exprSince) / 400f) else 1f
        val pivotX = width / 2f
        val pivotY = height * 0.95f
        canvas.save()
        canvas.rotate(tilt, pivotX, pivotY)
        canvas.scale(breath * pop, breath * pop, pivotX, pivotY)
        val blink = blinkAmount(now)
        updateGaze(now)
        if (spec.kind == AvatarKind.FACE && crop != null && spec.face != null) drawFace(canvas, m, blink)
        else drawCartoon(canvas, m, blink, now)
        canvas.restore()
        if (expression == Expression.THINKING) drawThinking(canvas, t)
        if (isShown) postInvalidateDelayed(33)
    }

    private fun blinkAmount(now: Long): Float {
        if (nextBlink == 0L) nextBlink = now + 1500
        if (blinkStart < 0 && now >= nextBlink) {
            blinkStart = now
            // A veces un parpadeo doble, como las personas.
            nextBlink = now + if (Random.nextFloat() < 0.15f) 350 else (2500 + Random.nextInt(3500)).toLong()
        }
        if (blinkStart < 0) return 0f
        val e = now - blinkStart
        return when {
            e < 70 -> e / 70f
            e < 170 -> 1f - (e - 70) / 100f
            else -> { blinkStart = -1; 0f }
        }
    }

    private fun updateGaze(now: Long) {
        if (now < nextGlance) return
        nextGlance = now + 1200 + Random.nextInt(2500)
        if (expression == Expression.THINKING) { gazeX = 0.35f; gazeY = -0.45f; return }
        gazeX = if (Random.nextFloat() < 0.6f) 0f else Random.nextFloat() * 0.6f - 0.3f
        gazeY = if (Random.nextFloat() < 0.7f) 0f else Random.nextFloat() * 0.3f - 0.15f
    }

    private fun smile(): Float = when (expression) {
        Expression.HAPPY -> 1f
        Expression.SURPRISED -> 0.2f
        Expression.SORRY -> -0.7f
        Expression.CURIOUS -> 0.3f
        else -> 0.15f
    }

    private fun brows(): Float = when (expression) {
        Expression.SURPRISED -> 1f
        Expression.CURIOUS -> 0.6f
        Expression.HAPPY -> 0.35f
        Expression.SORRY -> 0.45f
        else -> 0f
    }

    /** Coordenadas de la imagen (0..1) a la vista. */
    private fun vx(u: Float) = dst.left + (u - cropBox.x) / cropBox.w * dst.width()
    private fun vy(v: Float) = dst.top + (v - cropBox.y) / cropBox.h * dst.height()

    private fun drawFace(canvas: Canvas, m: MouthShape, blink: Float) {
        val c = crop ?: return
        val f = spec.face!!
        val mo = spec.mouth!!
        val le = spec.leftEye!!
        val re = spec.rightEye!!
        val o = m.open.coerceIn(0f, 1f)
        val wide = m.wide - 0.5f
        val s = smile()
        val b = brows()
        val jaw = o * mo.h * 1.25f
        var k = 0
        for (j in 0..mesh) for (i in 0..mesh) {
            // Vértice en coordenadas de la imagen.
            val u = cropBox.x + cropBox.w * i / mesh
            val v = cropBox.y + cropBox.h * j / mesh
            var du = 0f
            var dv = 0f
            val gx = exp(-sq((u - mo.cx) / (f.w * 0.36f)))
            // Mandíbula: baja todo lo que hay bajo la boca hasta la barbilla y se amortigua en el cuello.
            if (v > mo.cy) {
                val chin = f.bottom
                val infl = if (v <= chin) min(1f, (v - mo.cy) / (mo.h * 0.6f)) else max(0f, 1f - (v - chin) / (f.h * 0.35f))
                dv += jaw * gx * infl
            } else if (v > mo.cy - mo.h * 1.5f) {
                dv -= o * mo.h * 0.2f * gx * (1f - (mo.cy - v) / (mo.h * 1.5f))
            }
            // Labios estirados (i, e) o redondeados (o, u).
            val gm = exp(-sq((u - mo.cx) / (mo.w * 0.9f)) - sq((v - mo.cy) / (mo.h * 1.6f)))
            du += (u - mo.cx) * wide * 0.35f * gm
            // Comisuras: sonrisa o pena.
            for (cx in floatArrayOf(mo.x, mo.right)) {
                val gc = exp(-sq((u - cx) / (mo.w * 0.22f)) - sq((v - mo.cy) / (mo.h * 0.9f)))
                dv -= s * mo.h * 0.45f * gc
            }
            // Cejas.
            for (e in arrayOf(le, re)) {
                val ge = exp(-sq((u - e.cx) / (e.w * 0.8f)) - sq((v - (e.y - e.h * 1.3f)) / (e.h * 1.2f)))
                dv -= b * e.h * 0.55f * ge
            }
            verts[k++] = vx(u + du)
            verts[k++] = vy(v + dv)
        }
        canvas.drawBitmapMesh(c, mesh, mesh, verts, 0, null, 0, paint)

        // Interior de la boca: se funde con el color de los labios en el borde.
        if (o > 0.04f) {
            val cx = vx(mo.cx)
            val cy = vy(mo.cy + o * mo.h * 0.55f)
            val hw = (mo.w * (0.42f + 0.35f * (m.wide.coerceIn(0f, 1f))) * (0.75f + 0.25f * o)) / cropBox.w * dst.width() / 2
            val hh = max(1f, (o * mo.h * 1.15f) / cropBox.h * dst.height() / 2)
            fill.shader = RadialGradient(
                cx, cy, max(hw, hh),
                intArrayOf(Color.rgb(40, 12, 14), Color.rgb(60, 18, 20), lipColor),
                floatArrayOf(0f, 0.7f, 1f), Shader.TileMode.CLAMP,
            )
            canvas.save()
            canvas.scale(1f, hh / max(hw, hh), cx, cy)
            canvas.scale(hw / max(hw, hh), 1f, cx, cy)
            canvas.drawCircle(cx, cy, max(hw, hh), fill)
            canvas.restore()
            fill.shader = null
            // Dientes de arriba si la boca está bastante abierta.
            if (o > 0.4f) {
                fill.color = Color.argb((140 * (o - 0.4f) / 0.6f).toInt() + 60, 235, 230, 220)
                canvas.drawRoundRect(cx - hw * 0.6f, cy - hh * 0.95f, cx + hw * 0.6f, cy - hh * 0.55f, hh * 0.2f, hh * 0.2f, fill)
            }
        }
        // Párpados: color de la piel de encima del ojo; al sonreír, los ojos se entornan un poco.
        val squint = if (expression == Expression.HAPPY) 0.25f else 0f
        drawLid(canvas, le, max(blink, squint * 0.5f), skinLeft)
        drawLid(canvas, re, max(blink, squint * 0.5f), skinRight)
    }

    private fun drawLid(canvas: Canvas, e: Box, amount: Float, skin: Int) {
        if (amount <= 0.02f) return
        val l = vx(e.x); val r = vx(e.right); val t = vy(e.y); val bt = vy(e.bottom)
        val edge = t + (bt - t) * amount * 1.1f
        canvas.save()
        path.reset()
        path.addOval(l, t - (bt - t) * 0.15f, r, bt + (bt - t) * 0.1f, Path.Direction.CW)
        canvas.clipPath(path)
        fill.color = skin
        canvas.drawRect(l, t - (bt - t) * 0.2f, r, edge, fill)
        stroke.color = Color.argb(160, Color.red(skin) / 3, Color.green(skin) / 3, Color.blue(skin) / 3)
        stroke.strokeWidth = max(1.5f, (bt - t) * 0.12f)
        canvas.drawLine(l, edge, r, edge, stroke)
        canvas.restore()
    }

    // ------------------------------------------------------------------ personaje de dibujo
    private fun drawCartoon(canvas: Canvas, m: MouthShape, blink: Float, now: Long) {
        val o = m.open.coerceIn(0f, 1f)
        // Estirar y encoger al hablar (como un dibujo animado), con el pie fijo.
        val sy = 1f + 0.05f * o
        val sx = 1f - 0.025f * o
        canvas.save()
        canvas.scale(sx, sy, width / 2f, height * 0.95f)
        val c = crop
        val area: RectF
        if (c != null) {
            canvas.drawBitmap(c, null, dst, paint)
            area = RectF(dst)
        } else {
            area = drawBook(canvas)
        }
        val f = spec.face?.takeIf { c != null } ?: Box(0.2f, 0.22f, 0.6f, 0.56f)
        fun ax(u: Float) = area.left + u * area.width()
        fun ay(v: Float) = area.top + v * area.height()
        val le = spec.leftEye?.takeIf { c != null } ?: Box.centered(f.x + f.w * 0.32f, f.y + f.h * 0.42f, f.w * 0.2f, f.h * 0.1f)
        val re = spec.rightEye?.takeIf { c != null } ?: Box.centered(f.x + f.w * 0.68f, f.y + f.h * 0.42f, f.w * 0.2f, f.h * 0.1f)
        val mo = spec.mouth?.takeIf { c != null } ?: Box.centered(f.cx, f.y + f.h * 0.77f, f.w * 0.36f, f.h * 0.1f)
        val eyeR = max(abs(ax(le.right) - ax(le.x)), abs(ax(re.right) - ax(re.x))) * 0.62f
        for ((i, e) in listOf(le, re).withIndex()) {
            val cx = ax(e.cx)
            val cy = ay(e.cy)
            val open = (1f - blink).coerceAtLeast(0.08f) * if (expression == Expression.HAPPY) 0.75f else 1f
            fill.color = Color.WHITE
            canvas.drawOval(cx - eyeR, cy - eyeR * 1.15f * open, cx + eyeR, cy + eyeR * 1.15f * open, fill)
            stroke.color = Color.rgb(40, 40, 50)
            stroke.strokeWidth = max(2f, eyeR * 0.12f)
            canvas.drawOval(cx - eyeR, cy - eyeR * 1.15f * open, cx + eyeR, cy + eyeR * 1.15f * open, stroke)
            if (open > 0.3f) {
                fill.color = Color.rgb(30, 30, 40)
                val pr = eyeR * 0.45f
                canvas.drawCircle(cx + gazeX * eyeR * 0.5f, cy + gazeY * eyeR * 0.5f * open, pr * open.coerceAtMost(1f), fill)
                fill.color = Color.WHITE
                canvas.drawCircle(cx + gazeX * eyeR * 0.5f - pr * 0.35f, cy + gazeY * eyeR * 0.5f - pr * 0.4f, pr * 0.28f, fill)
            }
            // Cejas.
            val bUp = brows() * eyeR * 0.6f
            val sad = if (expression == Expression.SORRY) eyeR * 0.35f else 0f
            val inner = if (i == 0) cx + eyeR * 0.8f else cx - eyeR * 0.8f
            val outer = if (i == 0) cx - eyeR * 0.8f else cx + eyeR * 0.8f
            stroke.strokeWidth = max(2.5f, eyeR * 0.2f)
            canvas.drawLine(outer, cy - eyeR * 1.55f - bUp + sad, inner, cy - eyeR * 1.55f - bUp - sad, stroke)
        }
        // Boca.
        val mcx = ax(mo.cx)
        val mcy = ay(mo.cy)
        val hw = (ax(mo.right) - ax(mo.x)) / 2 * (0.7f + 0.5f * m.wide.coerceIn(0f, 1f)).coerceAtLeast(0.5f)
        val s = smile()
        stroke.strokeWidth = max(2.5f, eyeR * 0.18f)
        stroke.color = Color.rgb(40, 30, 35)
        if (o < 0.06f) {
            path.reset()
            path.moveTo(mcx - hw, mcy - s * hw * 0.25f)
            path.quadTo(mcx, mcy + s * hw * 0.45f, mcx + hw, mcy - s * hw * 0.25f)
            canvas.drawPath(path, stroke)
        } else {
            val h = o * hw * 1.1f
            path.reset()
            path.moveTo(mcx - hw, mcy - s * hw * 0.2f)
            path.quadTo(mcx, mcy - h * 0.25f + s * hw * 0.1f, mcx + hw, mcy - s * hw * 0.2f)
            path.quadTo(mcx, mcy + h * 1.6f, mcx - hw, mcy - s * hw * 0.2f)
            path.close()
            fill.color = Color.rgb(90, 25, 35)
            canvas.drawPath(path, fill)
            canvas.drawPath(path, stroke)
            // Lengua.
            if (o > 0.35f) {
                fill.color = Color.rgb(220, 100, 110)
                canvas.drawOval(mcx - hw * 0.45f, mcy + h * 0.35f, mcx + hw * 0.45f, mcy + h * 0.75f, fill)
            }
        }
        canvas.restore()
    }

    /** Personaje integrado: un libro con tapas azules. Devuelve el área de la cara. */
    private fun drawBook(canvas: Canvas): RectF {
        val side = min(width, height) * 0.86f
        val l = (width - side) / 2
        val t = (height - side) / 2 + side * 0.04f
        val r = RectF(l + side * 0.08f, t, l + side * 0.92f, t + side * 0.92f)
        val rad = side * 0.07f
        fill.color = Color.rgb(36, 72, 140)
        canvas.drawRoundRect(r.left + side * 0.03f, r.top + side * 0.03f, r.right + side * 0.03f, r.bottom + side * 0.03f, rad, rad, fill)
        fill.color = Color.rgb(250, 246, 235)
        canvas.drawRoundRect(r.left + side * 0.015f, r.top + side * 0.015f, r.right + side * 0.015f, r.bottom + side * 0.015f, rad, rad, fill)
        fill.color = Color.rgb(63, 111, 181)
        canvas.drawRoundRect(r, rad, rad, fill)
        fill.color = Color.rgb(48, 90, 160)
        canvas.drawRoundRect(r.left, r.top, r.left + side * 0.1f, r.bottom, rad, rad, fill)
        fill.color = Color.argb(60, 255, 255, 255)
        canvas.drawRoundRect(r.left + side * 0.18f, r.top + side * 0.07f, r.right - side * 0.08f, r.top + side * 0.15f, rad / 2, rad / 2, fill)
        return r
    }

    private fun drawThinking(canvas: Canvas, t: Float) {
        val r = min(width, height) * 0.025f
        for (i in 0 until 3) {
            val a = 0.35f + 0.65f * ((sin(t * 4f - i * 0.9f) + 1f) / 2f)
            fill.color = Color.argb((a * 255).toInt(), 90, 90, 110)
            canvas.drawCircle(width * 0.78f + i * r * 3f, height * 0.12f, r, fill)
        }
    }

    private fun drawEdit(canvas: Canvas) {
        val c = crop
        if (c == null) { drawBook(canvas); return }
        canvas.drawBitmap(c, null, dst, paint)
        val labels = listOf("1", "2", "3")
        fill.textSize = 14f * resources.displayMetrics.density
        fill.textAlign = Paint.Align.CENTER
        for ((i, p) in marks.withIndex()) {
            val x = vx(p.first); val y = vy(p.second)
            fill.color = Color.argb(200, 230, 40, 60)
            canvas.drawCircle(x, y, 12f * resources.displayMetrics.density, fill)
            fill.color = Color.WHITE
            canvas.drawText(labels.getOrElse(i) { "" }, x, y + fill.textSize * 0.35f, fill)
        }
        if (marks.isEmpty()) {
            stroke.color = Color.argb(200, 40, 160, 90)
            stroke.strokeWidth = 2f * resources.displayMetrics.density
            for (b in listOfNotNull(spec.leftEye, spec.rightEye, spec.mouth)) canvas.drawOval(vx(b.x), vy(b.y), vx(b.right), vy(b.bottom), stroke)
        }
    }

    private fun sq(x: Float) = x * x
}
