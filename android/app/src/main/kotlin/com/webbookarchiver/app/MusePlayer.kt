package com.webbookarchiver.app

import android.annotation.SuppressLint
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Movie
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.drawable.Animatable2
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.graphics.ImageDecoder
import android.media.MediaPlayer
import android.os.Build
import android.os.SystemClock
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import com.webbookarchiver.core.avatar.Muse
import com.webbookarchiver.core.avatar.MusePack
import java.io.File
import kotlin.math.min

/**
 * Reproduce un avatar de Infinito Avatares dentro de [AvatarView]: un clip por
 * estado, como en Muse. GIF y WebP animados se pintan en el lienzo
 * (AnimatedImageDrawable desde Android 9; antes, Movie para los GIF); los MP4
 * van en un TextureView hijo con MediaPlayer.
 *
 * Estados: «idle» en reposo, «waiting_for_subagents» mientras la IA piensa,
 * «working» mientras habla, los propios («x-<id>») cuando la frase dice sus
 * palabras clave, «waking» al aparecer y «milestone_level_up» al terminar.
 * Los de una sola vez vuelven solos al estado de fondo.
 */
class MusePlayer(private val host: FrameLayout, private val pack: MusePack, private val dir: File) {
    private var base = "idle"
    private var state = "waking"
    private var since = SystemClock.uptimeMillis()
    private var rel: String? = null
    private var drawable: Drawable? = null
    private var movie: Movie? = null
    private var still: Bitmap? = pack.still?.let { decodeStill(File(dir, it)) }
    private var video: TextureView? = null
    private var player: MediaPlayer? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()

    private val night: Boolean
        get() = (host.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    init { apply() }

    private fun once(s: String) = s in Muse.ONCE || s.startsWith("x-")

    /** Cambia de estado. Los de una vez se ven y vuelven al de fondo. */
    fun setState(s: String) {
        if (once(s)) {
            state = s
        } else {
            base = s
            if (once(state)) return
            state = s
        }
        since = SystemClock.uptimeMillis()
        apply()
    }

    /** Una frase dicha: «working» y, si dice sus palabras clave, un estado propio. */
    fun speaking(text: String) {
        setState("working")
        pack.moodFor(text)?.let { setState(it) }
    }

    private fun backToBase() {
        if (state == base) return
        state = base
        since = SystemClock.uptimeMillis()
        apply()
    }

    private fun apply() {
        val r = pack.clip(state, night)
        if (r == null && state != base) { backToBase(); return }
        if (r == rel && r != null) {
            restart()
            return
        }
        release()
        rel = r
        if (r == null) { host.invalidate(); return }
        val f = File(dir, r)
        curLoop = !once(state)
        if (Muse.isVideo(r)) startVideo(f) else startImage(f)
        host.invalidate()
    }

    /** Mismo clip para otro estado (p. ej. respaldo): vuelve a empezar si es de una vez. */
    private var curLoop = false

    private fun restart() {
        val loop = !once(state)
        if (loop && curLoop) return
        curLoop = loop
        player?.let { it.isLooping = loop; if (!loop) it.seekTo(0); if (!it.isPlaying) it.start() }
        if (Build.VERSION.SDK_INT >= 28) (drawable as? AnimatedImageDrawable)?.let {
            it.repeatCount = if (loop) AnimatedImageDrawable.REPEAT_INFINITE else 0
            it.stop(); it.start()
        }
    }

    private fun startImage(f: File) {
        val loop = !once(state)
        if (Build.VERSION.SDK_INT >= 28) {
            val d = runCatching { ImageDecoder.decodeDrawable(ImageDecoder.createSource(f)) }.getOrNull()
            if (d is AnimatedImageDrawable) {
                d.repeatCount = if (loop) AnimatedImageDrawable.REPEAT_INFINITE else 0
                d.registerAnimationCallback(object : Animatable2.AnimationCallback() {
                    override fun onAnimationEnd(drawable: Drawable?) { host.post { if (drawable === this@MusePlayer.drawable) backToBase() } }
                })
                d.start()
            }
            drawable = d
            return
        }
        @Suppress("DEPRECATION")
        movie = if (f.extension.lowercase() == "gif") runCatching { Movie.decodeFile(f.path) }.getOrNull() else null
        if (movie == null) drawable = decodeStill(f)?.let { android.graphics.drawable.BitmapDrawable(host.resources, it) }
    }

    @SuppressLint("Recycle")
    private fun startVideo(f: File) {
        val loop = !once(state)
        val tv = TextureView(host.context)
        val side = min(host.width, host.height).takeIf { it > 0 } ?: FrameLayout.LayoutParams.MATCH_PARENT
        host.addView(tv, FrameLayout.LayoutParams(side, side, Gravity.CENTER))
        video = tv
        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                if (video !== tv) return
                val mp = MediaPlayer()
                try {
                    mp.setDataSource(f.path)
                    mp.setSurface(Surface(st))
                    mp.isLooping = loop
                    mp.setVolume(0f, 0f)
                    mp.setOnPreparedListener { it.start() }
                    mp.setOnCompletionListener { host.post { if (player === mp) backToBase() } }
                    mp.setOnErrorListener { _, _, _ -> host.post { if (player === mp) { release(); host.invalidate() } }; true }
                    mp.prepareAsync()
                    player = mp
                } catch (_: Exception) {
                    mp.release()
                }
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    fun onSizeChanged() {
        video?.let { v ->
            val side = min(host.width, host.height)
            v.layoutParams = FrameLayout.LayoutParams(side, side, Gravity.CENTER)
        }
    }

    /** Pinta el fotograma actual (los vídeos se pintan solos en su TextureView). */
    fun draw(canvas: Canvas) {
        val side = min(host.width, host.height).toFloat()
        box.set((host.width - side) / 2, (host.height - side) / 2, (host.width + side) / 2, (host.height + side) / 2)
        if (player != null) return
        val d = drawable
        val m = movie
        when {
            d != null -> {
                val w = d.intrinsicWidth.coerceAtLeast(1).toFloat()
                val h = d.intrinsicHeight.coerceAtLeast(1).toFloat()
                val s = min(box.width() / w, box.height() / h)
                val l = (box.centerX() - w * s / 2).toInt()
                val t = (box.centerY() - h * s / 2).toInt()
                d.setBounds(l, t, (l + w * s).toInt(), (t + h * s).toInt())
                d.draw(canvas)
            }
            m != null -> {
                val dur = m.duration().takeIf { it > 0 } ?: 1000
                val e = (SystemClock.uptimeMillis() - since).toInt()
                if (once(state) && e >= dur) { host.post { backToBase() } }
                m.setTime(e % dur)
                val s = min(box.width() / m.width().coerceAtLeast(1), box.height() / m.height().coerceAtLeast(1))
                canvas.save()
                canvas.translate(box.centerX() - m.width() * s / 2, box.centerY() - m.height() * s / 2)
                canvas.scale(s, s)
                m.draw(canvas, 0f, 0f)
                canvas.restore()
            }
            else -> still?.let { canvas.drawBitmap(it, null, fitted(it), paint) }
        }
    }

    private fun fitted(b: Bitmap): RectF {
        val s = min(box.width() / b.width, box.height() / b.height)
        return RectF(box.centerX() - b.width * s / 2, box.centerY() - b.height * s / 2, box.centerX() + b.width * s / 2, box.centerY() + b.height * s / 2)
    }

    private fun release() {
        player?.let { runCatching { it.stop() }; it.release() }
        player = null
        video?.let { host.removeView(it) }
        video = null
        if (Build.VERSION.SDK_INT >= 28) (drawable as? AnimatedImageDrawable)?.let { it.clearAnimationCallbacks(); it.stop() }
        drawable = null
        movie = null
    }

    fun dispose() {
        release()
        still?.recycle()
        still = null
    }

    private fun decodeStill(f: File): Bitmap? = try {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        var sample = 1
        while (maxOf(o.outWidth, o.outHeight) / sample > 1200) sample *= 2
        BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample })
    } catch (_: Throwable) {
        null
    }
}
