package com.webbookarchiver.app

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.speech.RecognizerIntent
import android.text.InputType
import android.util.TypedValue
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import com.webbookarchiver.core.Page
import com.webbookarchiver.core.llm.Reader
import java.io.File

/**
 * "Leer con IA": resumen del libro, preguntas sobre su contenido y explicación de
 * capítulos. Usa el enrutador FreeLLMAPI integrado con el perfil preconfigurado
 * "auto:lectura" (modelos ordenados por razonamiento, el local como reserva).
 */
class ReaderActivity : Activity() {
    companion object {
        const val EXTRA_DIR = "carpeta"
        const val EXTRA_TITLE = "titulo"
        private const val REQ_SPEECH = 50

        fun open(activity: Activity, siteDir: File, title: String) {
            activity.startActivity(
                Intent(activity, ReaderActivity::class.java).putExtra(EXTRA_DIR, siteDir.absolutePath).putExtra(EXTRA_TITLE, title),
            )
        }
    }

    private lateinit var engine: AiEngine
    private var pages: List<Page> = emptyList()
    private var reader: Reader? = null
    private lateinit var output: TextView
    private lateinit var info: TextView
    private lateinit var question: EditText
    private lateinit var chapters: Spinner
    private val buttons = mutableListOf<Button>()
    private lateinit var avatar: AvatarSession
    @Volatile private var cancel = false
    @Volatile private var busy = false

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun label(text: String, bold: Boolean = false, size: Float = 14f) = TextView(this).apply {
        this.text = text
        textSize = size
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(8), 0, dp(2))
    }

    private fun button(text: String, action: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { action() }
        buttons += this
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        engine = AiEngine.init(this)
        val dir = File(intent.getStringExtra(EXTRA_DIR) ?: "")
        title = "Leer con IA · " + (intent.getStringExtra(EXTRA_TITLE) ?: dir.name)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(24)) }
        info = label("Cargando el libro…").apply { textSize = 12f }
        root.addView(info)

        root.addView(label("Resumen", bold = true, size = 16f))
        root.addView(button("Resumen general y conceptos clave") { run { r, sink -> r.summarizeBook(sink) } })

        root.addView(label("Preguntar al libro", bold = true, size = 16f))
        question = EditText(this).apply {
            hint = "Por ejemplo: ¿cómo se configura el puerto?"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        root.addView(question)
        val askRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        askRow.addView(button("Preguntar") { askQuestion() })
        askRow.addView(button("🎤 Hablar") { listen() })
        root.addView(askRow)

        root.addView(label("Explicar un capítulo", bold = true, size = 16f))
        chapters = Spinner(this)
        root.addView(chapters)
        root.addView(button("Explicar con palabras sencillas") {
            val n = chapters.selectedItemPosition + 1
            if (n >= 1) run { r, sink -> r.explain(n, sink) }
        })

        root.addView(Button(this).apply { text = "Detener"; isAllCaps = false; setOnClickListener { stop() } })
        // Avatar que lee las respuestas (como Muse): se elige en «Avatar…».
        val avatarBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(avatarBox)
        avatar = AvatarSession(this, avatarBox)
        output = TextView(this).apply {
            setTextIsSelectable(true)
            textSize = 15f
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setBackgroundColor(0x14888888)
        }
        root.addView(output, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        root.addView(Button(this).apply {
            text = "Ajustes de IA"; isAllCaps = false
            setOnClickListener { startActivity(Intent(this@ReaderActivity, AiActivity::class.java)) }
        })
        setContentView(ScrollView(this).apply { addView(root) })
        Insets.apply(this)
        setBusy(true)

        Thread {
            // Las páginas se leen del disco según hacen falta (pages.jsonl); aquí solo los títulos.
            val loaded = try { Reader.loadPages(dir) } catch (_: Exception) { emptyList() } catch (_: OutOfMemoryError) { emptyList() }
            val titles = try { loaded.mapIndexed { i, p -> "${i + 1}. ${p.title}" } } catch (_: Throwable) { emptyList() }
            runOnUiThread {
                pages = loaded
                if (loaded.isEmpty()) {
                    info.text = "No se encuentra el contenido de este libro (crawl_state.json). Vuelve a archivar la web."
                    return@runOnUiThread
                }
                reader = Reader(
                    engine.router, loaded, engine.config.readingModel,
                    siteDir = dir, vision = engine.local.supportsVision(),
                )
                chapters.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
                    titles)
                updateInfo()
                setBusy(false)
            }
        }.start()
    }

    private fun askQuestion() {
        val q = question.text.toString().trim()
        if (q.isNotEmpty()) run { r, sink -> r.ask(q, sink) }
    }

    /** Preguntar hablando: el reconocimiento de voz del sistema escribe la pregunta. */
    private fun listen() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-ES")
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Pregunta al libro")
        try {
            avatar.stop()
            startActivityForResult(i, REQ_SPEECH)
        } catch (_: Exception) {
            android.widget.Toast.makeText(this, "Este móvil no tiene reconocimiento de voz.", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("API de actividades clásica")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_SPEECH || resultCode != RESULT_OK) return
        val text = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim() ?: return
        if (text.isEmpty()) return
        question.setText(text)
        askQuestion()
    }

    override fun onResume() {
        super.onResume()
        if (::avatar.isInitialized) avatar.reload()
    }

    private fun updateInfo() {
        val first = try { engine.router.candidatesFor(engine.config.readingModel).firstOrNull()?.publicId } catch (_: Exception) { null }
        info.text = "${pages.size} capítulos. IA: FreeLLMAPI integrado, perfil «${engine.config.readingModel}» " +
            "(modelos ordenados por razonamiento)." +
            (if (first != null) " Primero se prueba: $first." else " ⚠ No hay ningún modelo: descarga uno local o añade una clave en Ajustes de IA.")
    }

    private fun setBusy(b: Boolean) {
        busy = b
        buttons.forEach { it.isEnabled = !b }
    }

    private fun stop() {
        cancel = true
        engine.local.cancel()
        if (::avatar.isInitialized) avatar.stop()
    }

    private fun run(task: (Reader, com.webbookarchiver.core.llm.TokenSink) -> Reader.Answer) {
        val r = reader ?: return
        if (busy) return
        setBusy(true)
        cancel = false
        output.text = "Pensando…"
        avatar.begin()
        val t0 = System.currentTimeMillis()
        Thread({
            var first = true
            var streamed = false
            val tail = try {
                val a = task(r) { piece ->
                    streamed = true
                    avatar.token(piece)
                    runOnUiThread {
                        if (first) { output.text = ""; first = false }
                        output.append(piece)
                    }
                    !cancel
                }
                runOnUiThread { if (first) output.text = a.text } // proveedor sin streaming
                avatar.end(a.text, streamed)
                val secs = (System.currentTimeMillis() - t0) / 1000.0
                val src = if (a.sources.isNotEmpty()) "\nFragmentos usados: " + a.sources.map { it.chapter }.distinct().joinToString(", ") { "cap. $it" } else ""
                "\n\n— ${a.model} · %.1f s$src".format(secs)
            } catch (e: Exception) {
                avatar.fail()
                "\n\n✗ ${e.message}"
            } catch (e: OutOfMemoryError) {
                avatar.fail()
                "\n\n✗ El libro es demasiado grande para la memoria del móvil."
            }
            runOnUiThread {
                if (first && output.text == "Pensando…") output.text = ""
                output.append(tail)
                setBusy(false)
                updateInfo()
            }
        }, "lectura-ia").start()
    }

    override fun onDestroy() {
        stop()
        if (::avatar.isInitialized) avatar.release()
        super.onDestroy()
    }
}
