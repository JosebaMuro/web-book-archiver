package com.webbookarchiver.app

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.webbookarchiver.core.avatar.AvatarSpec
import com.webbookarchiver.core.avatar.AvatarStore
import com.webbookarchiver.core.avatar.Expression
import com.webbookarchiver.core.avatar.SentenceChunker
import com.webbookarchiver.core.avatar.ViewMode
import com.webbookarchiver.core.llm.Reasoning
import java.io.File

/**
 * El avatar dentro de una pantalla con IA («Leer con IA», «Probar»): recibe la
 * respuesta según se genera, la trocea en frases y el avatar las va diciendo
 * con la boca y la expresión sincronizadas. Tres vistas, como en Muse: solo voz,
 * avatar junto a la conversación o pantalla completa.
 */
class AvatarSession(private val activity: Activity, private val container: LinearLayout) : AvatarSpeaker.Listener {

    companion object {
        fun store(context: Context) = AvatarStore(File(context.filesDir, "avatares"))
    }

    private val store = store(activity)
    private var spec: AvatarSpec
    private var dir: File
    private var speaker: AvatarSpeaker
    private var chunker = SentenceChunker()
    private var filter: Reasoning.StreamFilter? = null
    private val view = AvatarView(activity)
    private val caption = TextView(activity)
    private var full: Dialog? = null
    private var fullView: AvatarView? = null
    private var fullCaption: TextView? = null
    private lateinit var muteButton: Button
    private var answering = false

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), activity.resources.displayMetrics).toInt()

    init {
        val (s, d) = store.activeSpec()
        spec = s
        dir = d
        speaker = AvatarSpeaker(activity, spec).also { it.listener = this }
        build()
    }

    private fun small(text: String, action: () -> Unit) = Button(activity, null, android.R.attr.buttonStyleSmall).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { action() }
    }

    private fun build() {
        container.removeAllViews()
        view.setAvatar(spec, dir)
        view.mouth = { speaker.mouthAt(it) }
        if (spec.view != ViewMode.VOICE) {
            container.addView(view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(220)))
            caption.textSize = 13f
            caption.gravity = Gravity.CENTER_HORIZONTAL
            container.addView(caption)
        }
        muteButton = small(if (spec.speak) "Silenciar" else "Hablar") { toggleSpeak() }
        container.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(small("Pantalla completa") { openFull() })
            addView(muteButton)
            addView(small("Avatar…") { activity.startActivity(Intent(activity, AvatarActivity::class.java)) })
        })
    }

    /** Volver a leer el avatar activo (al volver de «Avatar…»). */
    fun reload() {
        val (s, d) = store.activeSpec()
        if (s == spec && d == dir) return
        spec = s
        dir = d
        speaker.applySpec(s)
        build()
    }

    private fun toggleSpeak() {
        spec = spec.copy(speak = !spec.speak)
        if (dir != store.root) store.save(dir, spec)
        if (!spec.speak) speaker.stop()
        muteButton.text = if (spec.speak) "Silenciar" else "Hablar"
    }

    private fun setExpression(e: Expression) {
        view.expression = e
        fullView?.expression = e
    }

    private fun speaking(text: String) {
        view.speaking(text)
        fullView?.speaking(text)
        pendingMilestone = true
    }

    /** Al terminar de hablar una respuesta: «¡hecho!» (solo en los avatares animados). */
    private fun milestone() {
        if (!pendingMilestone) return
        pendingMilestone = false
        view.milestone()
        fullView?.milestone()
    }

    private var pendingMilestone = false

    private fun setCaption(text: String) {
        caption.text = text
        fullCaption?.text = text
    }

    /** Empieza una respuesta: el avatar se pone a pensar. */
    fun begin() {
        speaker.stop()
        chunker = SentenceChunker()
        filter = Reasoning.StreamFilter { piece ->
            for (s in chunker.feed(piece)) say(s)
            true
        }
        answering = true
        setExpression(Expression.THINKING)
        setCaption("")
        if (spec.view == ViewMode.FULL) openFull()
    }

    /** Un trozo de la respuesta (desde cualquier hilo). */
    fun token(piece: String) {
        activity.runOnUiThread { filter?.onToken(piece) }
    }

    /** Fin de la respuesta. [fullText] se usa si no llegó nada en streaming. */
    fun end(fullText: String?, streamed: Boolean) {
        activity.runOnUiThread {
            filter?.finish()
            filter = null
            if (!streamed && fullText != null) {
                for (s in chunker.feed(Reasoning.strip(fullText) + "\n\n")) say(s)
            }
            for (s in chunker.flush()) say(s)
            answering = false
            if (!speaker.speaking) { setExpression(Expression.NEUTRAL); milestone() }
        }
    }

    fun fail() = activity.runOnUiThread {
        answering = false
        setExpression(Expression.SORRY)
    }

    private fun say(sentence: String) {
        if (spec.speak) speaker.say(sentence)
        else {
            setCaption(sentence)
            setExpression(com.webbookarchiver.core.avatar.Expressions.of(sentence))
            speaking(sentence)
        }
    }

    override fun onSentence(text: String, expression: Expression) {
        setCaption(text)
        setExpression(expression)
        speaking(text)
    }

    override fun onIdle() {
        if (!answering) { setExpression(Expression.NEUTRAL); milestone() }
    }

    fun stop() {
        speaker.stop()
        answering = false
        setExpression(Expression.NEUTRAL)
    }

    private fun openFull() {
        if (full?.isShowing == true) return
        val d = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val box = FrameLayout(activity).apply { setBackgroundColor(Color.rgb(24, 26, 32)) }
        val av = AvatarView(activity).apply {
            setAvatar(spec, dir)
            mouth = { speaker.mouthAt(it) }
            expression = view.expression
        }
        box.addView(av, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val bottom = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(24))
            setBackgroundColor(Color.argb(150, 0, 0, 0))
        }
        val cap = TextView(activity).apply {
            setTextColor(Color.WHITE)
            textSize = 17f
            gravity = Gravity.CENTER_HORIZONTAL
            text = caption.text
        }
        bottom.addView(cap)
        bottom.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(small("Detener voz") { speaker.stop() })
            addView(small("Cerrar") { d.dismiss() })
        })
        box.addView(bottom, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        d.setContentView(box)
        d.setOnDismissListener {
            full = null
            fullView = null
            fullCaption = null
        }
        full = d
        fullView = av
        fullCaption = cap
        d.show()
    }

    fun release() {
        full?.dismiss()
        speaker.shutdown()
    }

}
