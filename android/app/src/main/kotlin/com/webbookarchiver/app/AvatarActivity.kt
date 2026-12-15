package com.webbookarchiver.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PointF
import android.media.FaceDetector
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.util.TypedValue
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.webbookarchiver.core.avatar.AvatarKind
import com.webbookarchiver.core.avatar.AvatarSpec
import com.webbookarchiver.core.avatar.AvatarStore
import com.webbookarchiver.core.avatar.Expression
import com.webbookarchiver.core.avatar.Expressions
import com.webbookarchiver.core.avatar.FaceLocator
import com.webbookarchiver.core.avatar.ViewMode
import java.io.File
import kotlin.math.max

/**
 * «Mi avatar»: crear un avatar desde cualquier imagen (la IA con visión, o el
 * detector de caras de Android, localiza ojos y boca; también se pueden tocar a
 * mano), elegir su voz y la vista, y tener varios, importarlos y exportarlos
 * como archivo .wbavatar (el mismo formato que en el escritorio).
 */
class AvatarActivity : Activity(), AvatarSpeaker.Listener {
    companion object {
        private const val REQ_IMAGE = 40
        private const val REQ_IMPORT = 41
        private const val REQ_EXPORT = 42
    }

    private lateinit var store: AvatarStore
    private lateinit var engine: AiEngine
    private lateinit var speaker: AvatarSpeaker
    private lateinit var preview: AvatarView
    private lateinit var picker: Spinner
    private lateinit var info: TextView
    private lateinit var name: EditText
    private lateinit var voice: Spinner
    private lateinit var rate: SeekBar
    private lateinit var pitch: SeekBar
    private lateinit var mode: Spinner
    private lateinit var speak: CheckBox
    private lateinit var placeHint: TextView
    private var entries: List<AvatarStore.Entry> = emptyList()
    private var current: AvatarStore.Entry? = null
    private var spec = AvatarSpec()
    private var loading = false
    private val taps = ArrayList<Pair<Float, Float>>()

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun label(text: String, size: Float = 14f) = TextView(this).apply {
        this.text = text
        textSize = size
        setPadding(0, dp(8), 0, dp(2))
    }

    private fun small(text: String, action: () -> Unit) = Button(this, null, android.R.attr.buttonStyleSmall).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { action() }
    }

    private fun row(vararg v: View) = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; v.forEach { addView(it) } }

    private fun onSelected(spinner: Spinner, action: (Int) -> Unit) {
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { if (!loading) action(pos) }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Mi avatar"
        store = AvatarSession.store(this)
        engine = AiEngine.init(this)
        speaker = AvatarSpeaker(this, spec).also { it.listener = this }

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(24)) }
        root.addView(label(
            "Como en Muse, cualquier imagen se convierte en un personaje que te lee las respuestas: una foto, un dibujo, " +
                "un animal o un objeto. Todo se hace en el móvil, sin conexión.",
            13f,
        ))
        picker = Spinner(this)
        root.addView(picker)
        onSelected(picker) { pos -> select(if (pos == 0) null else entries[pos - 1]) }
        preview = AvatarView(this)
        preview.mouth = { speaker.mouthAt(it) }
        preview.onPick = { x, y -> placeTap(x, y) }
        root.addView(preview, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(260)))
        placeHint = label("", 13f)
        root.addView(placeHint)
        info = label("", 12f)
        root.addView(info)
        root.addView(row(small("Nuevo desde imagen…") { pickImage() }, small("Importar…") { importAvatar() }, small("Exportar…") { exportAvatar() }))
        root.addView(row(small("Detectar cara") { redetect() }, small("Colocar a mano") { startPlacing() }, small("Borrar") { deleteAvatar() }))
        root.addView(small("Crear y editar avatares animados (Infinito Avatares)…") { openInfinito() })
        root.addView(small("IA para las poses (local, FreeLLMAPI, Google)…") { imageAi() })

        root.addView(label("Nombre"))
        name = EditText(this).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS }
        root.addView(name)

        root.addView(label("Voz"))
        voice = Spinner(this)
        root.addView(voice)
        onSelected(voice) { pos -> update(spec.copy(voice = if (pos == 0) null else speaker.voices().getOrNull(pos - 1)?.name)) }
        root.addView(label("Velocidad"))
        rate = seek { update(spec.copy(rate = 0.5f + it / 100f)) }
        root.addView(rate)
        root.addView(label("Tono"))
        pitch = seek { update(spec.copy(pitch = 0.5f + it / 100f)) }
        root.addView(pitch)
        root.addView(small("Probar voz") { tryVoice() })

        root.addView(label("Vista en las pantallas con IA"))
        mode = Spinner(this).apply {
            adapter = ArrayAdapter(this@AvatarActivity, android.R.layout.simple_spinner_dropdown_item, ViewMode.entries.map { it.label })
        }
        root.addView(mode)
        onSelected(mode) { pos -> update(spec.copy(view = ViewMode.entries[pos])) }
        speak = CheckBox(this).apply {
            text = "Leer las respuestas en voz alta"
            setOnCheckedChangeListener { _, c -> if (!loading) update(spec.copy(speak = c)) }
        }
        root.addView(speak)
        root.addView(label(
            "Las voces son las del motor de voz de Android (Ajustes › Idioma › Salida de texto a voz); allí se pueden " +
                "descargar más. El archivo .wbavatar guarda la imagen, la cara, la voz y la vista.",
            11f,
        ))
        setContentView(ScrollView(this).apply { addView(root) })
        Insets.apply(this)
        refreshList()
    }

    private fun seek(onChange: (Int) -> Unit) = SeekBar(this).apply {
        max = 150
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) onChange(p) }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
    }

    private var signature: Any? = null

    override fun onResume() {
        super.onResume()
        // Avatares creados o cambiados en Infinito Avatares: recargar la lista.
        val sig = store.signature()
        if (signature != null && sig != signature) refreshList()
        signature = sig
    }

    private fun openInfinito() {
        if (!InfinitoEditorActivity.available(this)) {
            Toast.makeText(this, "Infinito Avatares no está disponible en este dispositivo (solo móviles ARM de 64 bits).", Toast.LENGTH_LONG).show()
            return
        }
        startActivity(Intent(this, InfinitoEditorActivity::class.java))
    }

    /** De dónde saca Infinito Avatares las poses: motor local, tu servidor local, FreeLLMAPI o Google. */
    private fun imageAi() {
        val ai = AiEngine.init(this)
        val sd = ai.localImages
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        val state = label("", 13f)
        val dl = Button(this).apply { text = "Descargar SD-Turbo (2 GB)" }
        val url = EditText(this).apply {
            hint = "Tu servidor local (opcional): http://192.168.1.10:1234"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(ai.config.imagesLocalUrl)
        }
        val first = CheckBox(this).apply { text = "Probar primero lo local"; isChecked = ai.config.imagesPreferLocal }
        fun refresh() {
            state.text = when {
                !sd.installed -> "Este móvil no puede usar el motor integrado (hace falta Android 9 y ARM de 64 bits). Puedes poner tu propio servidor local."
                sd.model.isFile -> "Motor integrado listo (stable-diffusion.cpp · SD-Turbo). La primera pose tarda más mientras carga el modelo."
                sd.downloader != null -> state.text
                else -> "Motor integrado: falta el modelo SD-Turbo (2 GB, se descarga una vez; mejor con wifi)."
            }
            dl.isEnabled = sd.installed && !sd.model.isFile && sd.downloader == null
        }
        dl.setOnClickListener {
            dl.isEnabled = false
            state.text = "Descargando SD-Turbo…"
            Thread({
                var last = 0L
                val err = try {
                    sd.download { done, total ->
                        val now = SystemClock.uptimeMillis()
                        if (now - last > 500) {
                            last = now
                            runOnUiThread { state.text = "Descargando SD-Turbo… ${done * 100 / maxOf(total, 1)} %" }
                        }
                    }
                    null
                } catch (e: Exception) { e.message ?: e.toString() }
                runOnUiThread {
                    if (err != null) Toast.makeText(this, "No se pudo descargar el modelo: $err", Toast.LENGTH_LONG).show()
                    refresh()
                }
            }, "descarga-sd").start()
        }
        box.addView(label("Infinito Avatares usa esta IA para dibujar las poses (botón IA del editor). Orden: lo local, tu FreeLLMAPI y Google AI Studio.", 13f))
        box.addView(state); box.addView(dl); box.addView(url); box.addView(first)
        val sources = ai.images.sources()
        box.addView(label("Disponibles ahora: " + (sources.joinToString(" · ").ifEmpty { "ninguna" }) +
            "\nTu FreeLLMAPI y la clave de Google se ponen en IA › Proveedores.", 12f))
        refresh()
        AlertDialog.Builder(this).setTitle("IA para las poses").setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Guardar") { _, _ ->
                ai.config.imagesLocalUrl = url.text.toString().trim()
                ai.config.imagesPreferLocal = first.isChecked
            }
            .setNegativeButton("Cerrar", null).show()
    }

    override fun onPause() {
        saveName()
        super.onPause()
    }

    override fun onDestroy() {
        speaker.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ colección
    private fun refreshList() {
        entries = store.list()
        current = store.active()
        loading = true
        picker.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Libro (personaje integrado)") + entries.map { it.spec.name })
        picker.setSelection(current?.let { c -> entries.indexOfFirst { it.id == c.id } + 1 } ?: 0)
        loading = false
        show(current?.spec ?: AvatarSpec())
    }

    private fun select(e: AvatarStore.Entry?) {
        saveName()
        store.setActive(e?.id)
        current = e
        show(e?.spec ?: AvatarSpec())
    }

    private fun show(s: AvatarSpec) {
        spec = s
        loading = true
        preview.editMode = false
        taps.clear()
        placeHint.text = ""
        preview.setAvatar(s, current?.dir ?: store.root)
        name.setText(s.name)
        rate.progress = ((s.rate - 0.5f) * 100).toInt()
        pitch.progress = ((s.pitch - 0.5f) * 100).toInt()
        mode.setSelection(s.view.ordinal)
        speak.isChecked = s.speak
        refreshVoices()
        info.text = when {
            s.muse != null -> "Avatar animado de Infinito Avatares (${s.muse!!.animatedCount} estados animados): " +
                "en reposo, pensando, hablando y «¡hecho!» al terminar. Se cambia en «Crear y editar avatares animados»."
            s.isBuiltIn -> "Personaje integrado. Elige «Nuevo desde imagen…» para crear el tuyo."
            s.kind == AvatarKind.FACE -> "Cara detectada" + (if (s.description.isNotBlank()) ": ${s.description}." else ".") +
                " Si la boca o los ojos no están en su sitio, usa «Colocar a mano»."
            else -> "Objeto sin cara" + (if (s.description.isNotBlank()) " (${s.description})" else "") + ": se le dibujan ojos y boca."
        }
        loading = false
    }

    private fun refreshVoices() {
        val vs = speaker.voices()
        val wasLoading = loading
        loading = true
        voice.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Predeterminada (español)") + vs.map { AvatarSpeaker.describe(it) })
        voice.setSelection(spec.voice?.let { n -> vs.indexOfFirst { it.name == n } + 1 } ?: 0)
        loading = wasLoading
    }

    override fun onSentence(text: String, expression: Expression) { preview.expression = expression }
    override fun onIdle() { preview.expression = Expression.NEUTRAL }
    override fun onReady() = refreshVoices()

    /** Guarda un cambio. El personaje integrado pasa a ser un avatar propio para poder guardarlo. */
    private fun update(s: AvatarSpec) {
        spec = s
        var e = current
        if (e == null) {
            val dir = store.newDir(s.name)
            store.save(dir, s)
            store.setActive(dir.name)
            refreshList()
            e = current
        }
        if (e != null) {
            store.save(e.dir, s)
            current = e.copy(spec = s)
        }
        speaker.applySpec(s)
        preview.setAvatar(s, current?.dir ?: store.root)
    }

    private fun saveName() {
        val n = name.text.toString().trim()
        val e = current ?: return
        if (spec.muse != null) return  // el nombre se cambia en Infinito Avatares
        if (n.isNotEmpty() && n != spec.name) {
            spec = spec.copy(name = n)
            store.save(e.dir, spec)
            current = e.copy(spec = spec)
        }
    }

    private fun tryVoice() {
        if (!speaker.isReady) { Toast.makeText(this, "El motor de voz aún se está iniciando…", Toast.LENGTH_SHORT).show(); return }
        refreshVoices()
        speaker.applySpec(spec)
        speaker.stop()
        val n = name.text.toString().trim().ifEmpty { spec.name }
        speaker.say("¡Hola! Soy $n. ¿Qué libro leemos hoy?")
        preview.expression = Expressions.of("¡Hola!")
    }

    private fun deleteAvatar() {
        val e = current ?: return
        AlertDialog.Builder(this)
            .setTitle("Borrar avatar")
            .setMessage("¿Borrar «${e.spec.name}»?")
            .setPositiveButton("Borrar") { _, _ -> store.delete(e.id); store.setActive(null); refreshList() }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ------------------------------------------------------------------ crear desde imagen
    private fun pickImage() = open(Intent.ACTION_OPEN_DOCUMENT, "image/*", REQ_IMAGE)

    private fun importAvatar() = open(Intent.ACTION_OPEN_DOCUMENT, "*/*", REQ_IMPORT)

    private fun exportAvatar() {
        val e = current ?: return Toast.makeText(this, "El personaje integrado no se exporta: crea o elige un avatar.", Toast.LENGTH_LONG).show()
        saveName()
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/octet-stream")
            .putExtra(Intent.EXTRA_TITLE, "${AvatarStore.slug(spec.name)}.${if (spec.muse != null) "zip" else AvatarStore.EXTENSION}")
        try { startActivityForResult(i, REQ_EXPORT) } catch (_: Exception) { share(e) }
    }

    /** Sin selector de archivos: compartir el .wbavatar. */
    private fun share(e: AvatarStore.Entry) {
        val f = File(cacheDir, "${AvatarStore.slug(e.spec.name)}.${if (e.spec.muse != null) "zip" else AvatarStore.EXTENSION}")
        f.outputStream().use { store.export(e.dir, it) }
        Toast.makeText(this, "Avatar exportado en ${f.path}", Toast.LENGTH_LONG).show()
    }

    private fun open(action: String, type: String, req: Int) {
        val i = Intent(action).addCategory(Intent.CATEGORY_OPENABLE).setType(type)
        try { startActivityForResult(i, req) } catch (_: Exception) {
            Toast.makeText(this, "No hay un selector de archivos disponible", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("API de actividades clásica")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_IMAGE -> createFrom(uri)
            REQ_IMPORT -> Thread {
                val msg = try {
                    val e = contentResolver.openInputStream(uri)!!.use { store.import(it, File(cacheDir, "importando")) }
                    store.setActive(e.id)
                    "Avatar «${e.spec.name}» importado."
                } catch (ex: Exception) {
                    "No se pudo importar: ${ex.message}"
                }
                runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show(); refreshList() }
            }.start()
            REQ_EXPORT -> {
                val e = current ?: return
                Thread {
                    val msg = try {
                        contentResolver.openOutputStream(uri)!!.use { store.export(e.dir, it) }
                        "Avatar exportado."
                    } catch (ex: Exception) {
                        "No se pudo exportar: ${ex.message}"
                    }
                    runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
                }.start()
            }
        }
    }

    private fun createFrom(uri: Uri) {
        info.text = "Preparando la imagen…"
        Thread {
            val result = try {
                val bmp = contentResolver.openInputStream(uri)!!.use { decodeScaled(it.readBytes()) }
                    ?: throw IllegalArgumentException("no es una imagen")
                val base = AvatarSpec(name = "Avatar ${store.list().size + 1}")
                val dir = store.newDir(base.name)
                val fileName = if (bmp.hasAlpha()) "imagen.png" else "imagen.jpg"
                File(dir, fileName).outputStream().use {
                    bmp.compress(if (bmp.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 92, it)
                }
                val withImage = base.copy(image = fileName)
                runOnUiThread { info.text = "Buscando la cara…" }
                val spec = detect(File(dir, fileName), bmp, withImage)
                bmp.recycle()
                store.save(dir, spec)
                store.setActive(dir.name)
                null
            } catch (e: Exception) {
                "No se pudo crear el avatar: ${e.message}"
            } catch (_: OutOfMemoryError) {
                "La imagen es demasiado grande."
            }
            runOnUiThread {
                refreshList()
                if (result != null) info.text = result
            }
        }.start()
    }

    private fun decodeScaled(bytes: ByteArray): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        var sample = 1
        while (max(o.outWidth, o.outHeight) / sample > 2048) sample *= 2
        val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val big = max(b.width, b.height)
        if (big <= 1024) return b
        val f = 1024f / big
        return Bitmap.createScaledBitmap(b, (b.width * f).toInt(), (b.height * f).toInt(), true).also { if (it !== b) b.recycle() }
    }

    /**
     * Localiza la cara: primero el modelo local con visión (Gemma 4) si está
     * activo, que además distingue animales, dibujos y objetos; si no, el
     * detector de caras de Android; si no encuentra ninguna, es un objeto.
     */
    private fun detect(file: File, bmp: Bitmap, base: AvatarSpec): AvatarSpec {
        if (engine.activeModel() != null && engine.local.supportsVision()) {
            val t0 = SystemClock.uptimeMillis()
            try {
                val r = FaceLocator(engine.router).locate(file, base)
                AiEngine.log("[Avatar] IA: ${r.spec.kind} en ${(SystemClock.uptimeMillis() - t0) / 1000.0} s")
                return r.spec
            } catch (e: Exception) {
                AiEngine.log("[Avatar] La IA no pudo analizar la imagen: ${e.message}")
            }
        }
        return androidFaces(bmp, base) ?: FaceLocator.objectAvatar(base, null, "")
    }

    private fun androidFaces(src: Bitmap, base: AvatarSpec): AvatarSpec? = try {
        val w = src.width and 1.inv()
        val bmp = Bitmap.createBitmap(src, 0, 0, w, src.height).copy(Bitmap.Config.RGB_565, false)
        val faces = arrayOfNulls<FaceDetector.Face>(3)
        val n = FaceDetector(bmp.width, bmp.height, faces.size).findFaces(bmp, faces)
        bmp.recycle()
        val best = faces.take(n).filterNotNull().maxByOrNull { it.eyesDistance() }
        best?.let { f ->
            val p = PointF().also { f.getMidPoint(it) }
            val d = f.eyesDistance()
            val W = src.width.toFloat()
            val H = src.height.toFloat()
            FaceLocator.manual(base, (p.x - d / 2) / W to p.y / H, (p.x + d / 2) / W to p.y / H, p.x / W to (p.y + d * 1.05f) / H)
        }
    } catch (_: Throwable) {
        null
    }

    private fun redetect() {
        val e = current ?: return
        if (spec.muse != null) return
        val img = spec.image?.let { File(e.dir, it) } ?: return
        info.text = "Buscando la cara…"
        Thread {
            val bmp = BitmapFactory.decodeFile(img.path)
            val s = if (bmp == null) spec else detect(img, bmp, spec).copy(name = spec.name)
            bmp?.recycle()
            runOnUiThread { update(s); show(s) }
        }.start()
    }

    // ------------------------------------------------------------------ colocación a mano
    private fun startPlacing() {
        if (spec.image == null || spec.muse != null) return
        taps.clear()
        preview.marks = emptyList()
        preview.editMode = true
        placeHint.text = "Toca en la imagen: 1) un ojo, 2) el otro ojo, 3) el centro de la boca."
    }

    private fun placeTap(x: Float, y: Float) {
        taps += x to y
        preview.marks = taps.toList()
        if (taps.size < 3) return
        val s = FaceLocator.manual(spec, taps[0], taps[1], taps[2])
        update(s)
        show(s)
        placeHint.text = "Listo. Si no ha quedado bien, vuelve a pulsar «Colocar a mano»."
    }
}
