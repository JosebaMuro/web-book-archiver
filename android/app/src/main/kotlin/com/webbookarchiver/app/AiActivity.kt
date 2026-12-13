package com.webbookarchiver.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.webbookarchiver.core.llm.ChatMessage
import com.webbookarchiver.core.llm.ChatRequest
import com.webbookarchiver.core.llm.Credential
import com.webbookarchiver.core.llm.ModelCatalog
import com.webbookarchiver.core.llm.ModelDownloader
import com.webbookarchiver.core.llm.OpenAiClient
import com.webbookarchiver.core.llm.Providers
import com.webbookarchiver.core.llm.Reasoning
import com.webbookarchiver.core.llm.RoutingStrategy
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Pantalla "Inteligencia artificial": modelos locales, servidor API compatible
 * con OpenAI (tipo FreeLLMAPI), claves de proveedores gratuitos y chat de prueba.
 */
class AiActivity : Activity(), AiEngine.Listener {

    private lateinit var engine: AiEngine
    private lateinit var modelsBox: LinearLayout
    private lateinit var activeText: TextView
    private lateinit var apiBox: LinearLayout
    private lateinit var providersBox: LinearLayout
    private lateinit var chainText: TextView
    private lateinit var chatModel: Spinner
    private lateinit var chatInput: EditText
    private lateinit var chatOutput: TextView
    private lateinit var chatSend: Button
    private lateinit var logText: TextView
    @Volatile private var chatThread: Thread? = null
    @Volatile private var chatCancel = false
    /** Imagen adjunta a la pregunta de prueba (copiada a la caché). */
    @Volatile private var chatImage: File? = null
    private lateinit var chatImageText: TextView
    private lateinit var avatar: AvatarSession

    companion object {
        private const val REQ_IMPORT = 30
        private const val REQ_IMAGE = 31
    }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun label(text: String, bold: Boolean = false, size: Float = 14f) = TextView(this).apply {
        this.text = text
        textSize = size
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(6), 0, dp(2))
    }

    private fun section(title: String) = label(title, bold = true, size = 18f).apply { setPadding(0, dp(18), 0, dp(4)) }

    private fun small(text: String, action: () -> Unit) = Button(this, null, android.R.attr.buttonStyleSmall).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { action() }
    }

    private fun hrow(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEach { addView(it) }
    }

    private fun mb(bytes: Long) = if (bytes >= 1_000_000_000) "%.1f GB".format(bytes / 1e9) else "%d MB".format(bytes / 1_000_000)

    // ------------------------------------------------------------------ ciclo de vida
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Inteligencia artificial"
        engine = AiEngine.init(this)
        setContentView(buildUi())
        Insets.apply(this)
        refreshAll()
    }

    override fun onStart() {
        super.onStart()
        AiEngine.addListener(this)
        refreshAll()
    }

    override fun onStop() {
        AiEngine.removeListener(this)
        super.onStop()
    }

    override fun onAiChanged() = refreshAll()

    override fun onAiLog(line: String) {
        logText.append(line + "\n")
    }

    private fun refreshAll() {
        refreshModels()
        refreshApi()
        refreshProviders()
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(24))
        }
        root.addView(label(
            "La app puede usar un modelo de lenguaje que se ejecuta en el propio móvil (sin Internet) y, si añades " +
                "claves gratuitas, modelos en la nube. Todo se ofrece como una API compatible con OpenAI para otras apps.",
        ))

        // --- Modelo local
        root.addView(section("Modelo local"))
        root.addView(label("Chip: ${LocalEngine.chipLabel()}").apply { textSize = 12f })
        activeText = label("")
        root.addView(activeText)
        modelsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(modelsBox)
        root.addView(hrow(
            small("Importar .gguf/.litertlm") { importModel() },
            small("Descargar desde URL") { downloadFromUrl() },
            small("Ajustes") { localSettings() },
        ))

        // --- API
        root.addView(section("Servidor API (tipo FreeLLMAPI)"))
        apiBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(apiBox)

        // --- Proveedores
        root.addView(section("Proveedores gratuitos en la nube"))
        root.addView(label("Opcional. Con una clave, \"auto\" usa el mejor modelo disponible y salta al siguiente si uno agota su cuota."))
        root.addView(label("Orden de \"auto\" (como las estrategias de FreeLLMAPI):"))
        val strategies = RoutingStrategy.entries
        root.addView(Spinner(this).apply {
            adapter = ArrayAdapter(this@AiActivity, android.R.layout.simple_spinner_dropdown_item, strategies.map { it.label })
            setSelection(strategies.indexOf(engine.config.strategy()))
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    if (strategies[pos] != engine.config.strategy()) {
                        engine.config.setStrategy(strategies[pos])
                        refreshProviders()
                    }
                }
                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            }
        })
        providersBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(providersBox)
        chainText = label("").apply { textSize = 12f }
        root.addView(chainText)

        // --- Lectura
        root.addView(section("Lectura y comprensión"))
        root.addView(label(
            "Los resúmenes al archivar y «Leer con IA» (menú Mis libros › un libro) usan esta API FreeLLMAPI " +
                "con el perfil preconfigurado «auto:lectura»: los modelos que mejor razonan primero, los de poco contexto " +
                "al final y el modelo local como reserva. Otras apps pueden pedir el mismo perfil con model=\"auto:lectura\".",
        ).apply { textSize = 12f })

        // --- Chat de prueba
        root.addView(section("Probar"))
        chatModel = Spinner(this)
        root.addView(chatModel)
        chatInput = EditText(this).apply {
            hint = "Escribe una pregunta…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 2
        }
        root.addView(chatInput)
        chatSend = small("Enviar") { sendChat() }
        root.addView(hrow(chatSend, small("Detener") { stopChat() }, small("Adjuntar imagen") { pickImage() }))
        chatImageText = label("").apply { textSize = 12f }
        root.addView(chatImageText)
        chatOutput = TextView(this).apply {
            setTextIsSelectable(true)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setBackgroundColor(0x14888888)
        }
        root.addView(chatOutput)
        val avatarBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(avatarBox)
        avatar = AvatarSession(this, avatarBox)

        // --- Avatar
        root.addView(section("Avatar"))
        root.addView(label(
            "Un personaje que lee las respuestas en voz alta, creado a partir de cualquier imagen (foto, dibujo, animal u objeto).",
        ).apply { textSize = 12f })
        root.addView(small("Mi avatar…") { startActivity(Intent(this, AvatarActivity::class.java)) })

        root.addView(section("Registro"))
        logText = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
        }
        root.addView(logText)

        root.addView(label(
            "El enrutador está basado en la idea de FreeLLMAPI (licencia MIT, © Tashfeen Ahmed), reescrito en Kotlin. " +
                "Motores locales: LiteRT-LM de Google (Apache 2.0) en la GPU/NPU para Gemma 4, y llama.cpp (MIT) en la CPU " +
                "para los modelos GGUF. Cada modelo tiene su propia licencia.",
        ).apply { textSize = 11f })

        return ScrollView(this).apply { addView(root) }
    }

    // ------------------------------------------------------------------ modelos locales
    private fun refreshModels() {
        val active = engine.activeModel()
        val ram = engine.totalRamMb()
        val chip = LocalEngine.chip()
        val best = ModelCatalog.recommended(chip, ram)
        activeText.text = if (active != null) {
            val motor = ModelCatalog.engineOf(active.name)
            "Activo: ${active.name} (${mb(active.length())}) · motor $motor" +
                (engine.local.acceleratorInUse?.let { " · cargado en $it" } ?: "")
        } else {
            "Ningún modelo local activo. Se recomienda ${best.name}. Tu móvil tiene ${ram / 1024.0} GB de RAM."
                .replace(Regex("(\\d+\\.\\d)\\d+ GB"), "$1 GB")
        }
        modelsBox.removeAllViews()
        val d = AiEngine.download
        val downloaded = engine.downloadedModels()
        for (m in ModelCatalog.forDevice(chip)) {
            val file = File(engine.modelsDir(), m.fileName)
            val isDownloading = d != null && !d.finished && d.fileName == m.fileName
            val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, 0) }
            box.addView(label((if (m.id == best.id) "★ " else "") + m.name, bold = true))
            val warn = if (ram in 1 until m.minRamMb) " ⚠ puede ir muy lento o no caber en la memoria de este móvil." else ""
            box.addView(label("${m.description} ${mb(m.sizeBytes)} · licencia ${m.license}.$warn").apply { textSize = 12f })
            val buttons = hrow()
            when {
                isDownloading -> {
                    val pct = if (d!!.total > 0) d.done * 100 / d.total else 0
                    buttons.addView(label("Descargando… $pct % (${mb(d.done)})"))
                    buttons.addView(small("Cancelar") { AiService.cancelDownload(this) })
                }
                file.isFile -> {
                    if (active?.name != file.name) buttons.addView(small("Usar") { engine.setActiveModel(file) })
                    else buttons.addView(label("✓ En uso  "))
                    buttons.addView(small("Borrar") { confirmDelete(file) })
                }
                else -> {
                    val partial = File(file.path + ".part").takeIf { it.isFile }?.length() ?: 0
                    val text = if (partial > 0) "Continuar descarga (${mb(partial)})" else "Descargar"
                    buttons.addView(small(text) { AiService.downloadModel(this, m.id) })
                }
            }
            box.addView(buttons)
            modelsBox.addView(box)
        }
        // Modelos importados o descargados desde una URL.
        val others = downloaded.filter { f -> ModelCatalog.ALL.none { it.fileName == f.name } }
        for (f in others) {
            val row = hrow(label("${f.name} (${mb(f.length())})  "))
            if (active?.name != f.name) row.addView(small("Usar") { engine.setActiveModel(f) })
            row.addView(small("Borrar") { confirmDelete(f) })
            modelsBox.addView(row)
        }
        if (d != null && !d.finished && ModelCatalog.ALL.none { it.fileName == d.fileName }) {
            modelsBox.addView(hrow(label("Descargando ${d.fileName}… ${mb(d.done)}  "), small("Cancelar") { AiService.cancelDownload(this) }))
        }
        if (d != null && d.finished && d.error != null) modelsBox.addView(label("Última descarga: ${d.error}"))
        refreshChatModels()
    }

    private fun confirmDelete(f: File) {
        AlertDialog.Builder(this)
            .setTitle("Borrar modelo")
            .setMessage("¿Borrar ${f.name} (${mb(f.length())})?")
            .setPositiveButton("Borrar") { _, _ ->
                if (engine.activeModel()?.name == f.name) engine.setActiveModel(null)
                Thread {
                    engine.local.unload()
                    f.delete()
                    AiEngine.changed()
                }.start()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun importModel() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        try {
            startActivityForResult(i, REQ_IMPORT)
        } catch (_: Exception) {
            Toast.makeText(this, "No hay un selector de archivos disponible", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("API de actividades clásica")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if ((requestCode != REQ_IMPORT && requestCode != REQ_IMAGE) || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        if (requestCode == REQ_IMAGE) return attachImage(uri)
        val name = (queryName(uri) ?: "importado.gguf").replace(Regex("[^A-Za-z0-9._-]"), "_")
            .let { if (ModelCatalog.isModelFile(it)) it else "$it.gguf" }
        Toast.makeText(this, "Copiando $name…", Toast.LENGTH_SHORT).show()
        Thread {
            val dest = File(engine.modelsDir(), name)
            try {
                contentResolver.openInputStream(uri)!!.use { input -> dest.outputStream().use { input.copyTo(it, 1 shl 20) } }
                if (dest.name.endsWith(".gguf") && !ModelDownloader.isGguf(dest)) {
                    dest.delete()
                    AiEngine.log("[IA] $name no es un modelo GGUF.")
                } else {
                    if (engine.activeModel() == null) engine.setActiveModel(dest)
                    AiEngine.log("[IA] Modelo importado: $name")
                }
            } catch (e: Exception) {
                dest.delete()
                AiEngine.log("[IA] No se pudo importar: ${e.message}")
            }
            AiEngine.changed()
        }.start()
    }

    private fun queryName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (_: Exception) {
        null
    }

    private fun downloadFromUrl() {
        val input = EditText(this).apply {
            hint = "https://huggingface.co/…/resolve/main/modelo.gguf"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        AlertDialog.Builder(this)
            .setTitle("Descargar modelo GGUF")
            .setMessage("Enlace directo a un archivo .gguf (en Hugging Face, el enlace \"resolve/main\").")
            .setView(input)
            .setPositiveButton("Descargar") { _, _ ->
                val url = input.text.toString().trim()
                if (url.startsWith("http")) AiService.downloadUrl(this, url)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun localSettings() {
        val cfg = engine.config
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), 0) }
        val ctxValues = listOf(1024, 2048, 4096, 8192)
        val ctx = Spinner(this).apply {
            adapter = ArrayAdapter(this@AiActivity, android.R.layout.simple_spinner_dropdown_item, ctxValues.map { "$it tokens" })
            setSelection(ctxValues.indexOf(cfg.contextSize).coerceAtLeast(0))
        }
        val threads = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "automático"
            setText(cfg.threads.takeIf { it > 0 }?.toString() ?: "")
        }
        val preferLocal = CheckBox(this).apply {
            text = "Usar primero el modelo local en \"auto\" (si no, solo como reserva)"
            isChecked = cfg.preferLocal()
        }
        val localInAuto = CheckBox(this).apply { text = "Permitir el modelo local en \"auto\""; isChecked = cfg.localInAuto }
        val accValues = listOf("auto", "gpu", "npu", "cpu")
        val accLabels = listOf("Automático (NPU si el modelo es para este chip, si no GPU)", "GPU", "NPU (experimental)", "CPU")
        val acc = Spinner(this).apply {
            adapter = ArrayAdapter(this@AiActivity, android.R.layout.simple_spinner_dropdown_item, accLabels)
            setSelection(accValues.indexOf(cfg.accelerator).coerceAtLeast(0))
        }
        val describe = CheckBox(this).apply {
            text = "Al archivar con IA, describir las imágenes que no traen texto alternativo (modelos con visión)"
            isChecked = cfg.describeImages
        }
        box.addView(label("Contexto (memoria de la conversación; más = más RAM)"))
        box.addView(ctx)
        box.addView(label("Hilos de CPU"))
        box.addView(threads)
        box.addView(label("Acelerador para Gemma 4 (LiteRT-LM)"))
        box.addView(acc)
        box.addView(describe)
        box.addView(preferLocal)
        box.addView(localInAuto)
        AlertDialog.Builder(this)
            .setTitle("Ajustes del modelo local")
            .setView(box)
            .setPositiveButton("Guardar") { _, _ ->
                cfg.contextSize = ctxValues[ctx.selectedItemPosition]
                cfg.threads = threads.text.toString().toIntOrNull()?.coerceIn(1, 16) ?: 0
                cfg.setPreferLocal(preferLocal.isChecked)
                cfg.localInAuto = localInAuto.isChecked
                cfg.accelerator = accValues[acc.selectedItemPosition]
                cfg.describeImages = describe.isChecked
                Thread { engine.local.unload() }.start()
                AiEngine.changed()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ------------------------------------------------------------------ API
    private fun lanAddress(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
    } catch (_: Exception) {
        null
    }

    private fun refreshApi() {
        val cfg = engine.config
        apiBox.removeAllViews()
        val running = AiEngine.serverRunning
        val host = if (cfg.apiLan) (lanAddress() ?: "IP-del-móvil") else "127.0.0.1"
        val base = "http://$host:${cfg.apiPort}/v1"
        apiBox.addView(label(if (running) "● Activa en $base" else "○ Parada").apply { setTypeface(typeface, Typeface.BOLD) })
        AiEngine.serverError?.let { apiBox.addView(label(it)) }
        apiBox.addView(hrow(
            small(if (running) "Parar" else "Activar") {
                if (running) AiService.stopApi(this) else AiService.startApi(this)
            },
            small("Copiar URL") { copy("URL de la API", base) },
            small("Copiar token") { copy("Token de la API", cfg.apiToken) },
        ))
        val lan = CheckBox(this).apply {
            text = "Accesible desde otros dispositivos de mi red (Wi-Fi)"
            isChecked = cfg.apiLan
            setOnCheckedChangeListener { _, v ->
                cfg.apiLan = v
                restartApiIfRunning()
            }
        }
        apiBox.addView(lan)
        apiBox.addView(hrow(
            small("Puerto: ${cfg.apiPort}") { editPort() },
            small("Nuevo token") {
                cfg.regenerateToken()
                restartApiIfRunning()
                Toast.makeText(this, "Token cambiado", Toast.LENGTH_SHORT).show()
            },
        ))
        apiBox.addView(label(
            "Úsala como cualquier API de OpenAI: URL base $base, clave = el token, modelo \"auto\", \"local\" " +
                "o \"proveedor/modelo\". Ejemplo:\ncurl $base/chat/completions -H \"Authorization: Bearer <token>\" " +
                "-H \"Content-Type: application/json\" -d '{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"Hola\"}]}'",
        ).apply { textSize = 12f; setTextIsSelectable(true) })
        if (cfg.apiLan) apiBox.addView(label("⚠ En modo red, cualquiera con el token y en tu misma Wi-Fi puede usarla. No la actives en redes públicas.").apply { textSize = 12f })
    }

    private fun restartApiIfRunning() {
        if (!AiEngine.serverRunning) { refreshApi(); return }
        Thread {
            AiEngine.stopServer()
            runOnUiThread { AiService.startApi(this) }
        }.start()
    }

    private fun editPort() {
        val input = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER; setText(engine.config.apiPort.toString()) }
        AlertDialog.Builder(this).setTitle("Puerto").setView(input)
            .setPositiveButton("Guardar") { _, _ ->
                input.text.toString().toIntOrNull()?.takeIf { it in 1024..65535 }?.let {
                    engine.config.apiPort = it
                    restartApiIfRunning()
                } ?: Toast.makeText(this, "Puerto no válido (1024-65535)", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun copy(label: String, text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "$label copiado", Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------------ proveedores
    private fun refreshProviders() {
        providersBox.removeAllViews()
        val creds = engine.config.credentials()
        for (p in Providers.ALL) {
            val c = creds.firstOrNull { it.providerId == p.id }
            val state = when {
                c == null || c.apiKey.isBlank() -> "sin clave"
                !c.enabled -> "desactivado"
                else -> "✓ clave guardada"
            }
            val stats = engine.router.usage.byProvider[p.id]?.let { " · ${it.requests.get()} peticiones, ${it.errors.get()} errores" } ?: ""
            providersBox.addView(hrow(
                label("${p.name}: $state$stats  ").apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) },
                small(if (c == null) "Añadir" else "Editar") { editProvider(p.id) },
            ))
        }
        creds.filter { it.providerId.startsWith("custom:") }.forEach { c ->
            providersBox.addView(hrow(
                label("${c.providerId.removePrefix("custom:")} (propio, ${c.baseUrl})  ").apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                },
                small("Editar") { editCustom(c) },
            ))
        }
        providersBox.addView(small("Añadir servicio propio compatible con OpenAI") { editCustom(null) })
        val chain = engine.router.effectiveChain()
        chainText.text = if (chain.isEmpty()) "Orden de \"auto\": (vacío; añade una clave o descarga un modelo local)" else
            "Orden actual de \"auto\" (${engine.config.strategy().label.substringBefore(" (")}): " +
                chain.joinToString(" → ") { it.publicId }
        refreshChatModels()
    }

    private fun editProvider(id: String) {
        val p = Providers.byId(id) ?: return
        val cfg = engine.config
        val current = cfg.credentials().firstOrNull { it.providerId == id }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), 0) }
        val key = EditText(this).apply {
            hint = "Clave de la API"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(current?.apiKey ?: "")
        }
        val enabled = CheckBox(this).apply { text = "Activado"; isChecked = current?.enabled ?: true }
        val url = EditText(this).apply {
            hint = "URL base, p. ej. http://192.168.1.10:3001/v1"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            setText(current?.baseUrl ?: "")
            visibility = if (p.userBaseUrl) View.VISIBLE else View.GONE
        }
        val result = label("").apply { textSize = 12f }
        box.addView(label("Modelos: " + p.models.joinToString(", ") { it.name }).apply { textSize = 12f })
        if (p.note.isNotEmpty()) box.addView(label(p.note).apply { textSize = 12f })
        box.addView(url)
        box.addView(key)
        box.addView(enabled)
        box.addView(hrow(
            small("Conseguir clave") { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(p.keysUrl))) },
            small("Probar") {
                result.text = "Probando…"
                val k = key.text.toString().trim()
                val base = url.text.toString().trim().takeIf { p.userBaseUrl && it.startsWith("http") } ?: p.baseUrl
                Thread {
                    val msg = try {
                        val models = OpenAiClient().listModels(p.name, base, k)
                        "✓ Funciona: ${models.size} modelos disponibles"
                    } catch (e: Exception) {
                        "✗ ${e.message}"
                    }
                    runOnUiThread { result.text = msg }
                }.start()
            },
        ))
        box.addView(result)
        AlertDialog.Builder(this)
            .setTitle(p.name)
            .setView(box)
            .setPositiveButton("Guardar") { _, _ ->
                val k = key.text.toString().trim()
                val u = url.text.toString().trim().takeIf { p.userBaseUrl && it.startsWith("http") }
                if (p.userBaseUrl && u == null) {
                    Toast.makeText(this, "Falta la URL de tu servidor FreeLLMAPI", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                if (k.isEmpty()) cfg.removeCredential(id) else cfg.upsertCredential(Credential(id, k, enabled.isChecked, u))
                engine.router.resetFailures()
                AiEngine.changed()
            }
            .setNeutralButton("Quitar") { _, _ ->
                cfg.removeCredential(id)
                AiEngine.changed()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun editCustom(current: Credential?) {
        val cfg = engine.config
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), 0) }
        fun field(hint: String, value: String?, type: Int = InputType.TYPE_CLASS_TEXT) = EditText(this).apply {
            this.hint = hint; inputType = type; setText(value ?: ""); setSingleLine(true)
        }
        val name = field("Nombre (p. ej. ollama)", current?.providerId?.removePrefix("custom:"))
        val url = field("URL base (p. ej. http://192.168.1.10:11434/v1)", current?.baseUrl, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val model = field("Modelo (p. ej. llama3.2)", current?.label?.substringAfter('|', ""))
        val key = field("Clave (si hace falta)", current?.apiKey, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        listOf(name, url, model, key).forEach { box.addView(it) }
        val b = AlertDialog.Builder(this)
            .setTitle("Servicio compatible con OpenAI")
            .setView(box)
            .setPositiveButton("Guardar") { _, _ ->
                val n = name.text.toString().trim().replace(Regex("[^A-Za-z0-9._-]"), "-")
                val u = url.text.toString().trim()
                if (n.isEmpty() || !u.startsWith("http")) {
                    Toast.makeText(this, "Faltan el nombre o la URL", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                current?.let { cfg.removeCredential(it.providerId) }
                cfg.upsertCredential(Credential("custom:$n", key.text.toString().trim(), true, u, "$n|${model.text.toString().trim()}"))
                AiEngine.changed()
            }
            .setNegativeButton("Cancelar", null)
        if (current != null) b.setNeutralButton("Quitar") { _, _ -> cfg.removeCredential(current.providerId); AiEngine.changed() }
        b.show()
    }

    // ------------------------------------------------------------------ chat de prueba
    private fun refreshChatModels() {
        if (!::chatModel.isInitialized) return
        val ids = try { engine.router.listModels().map { it.first } } catch (_: Exception) { listOf("auto") }
        val prev = chatModel.selectedItem as? String
        chatModel.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, ids)
        prev?.let { ids.indexOf(it).takeIf { i -> i >= 0 }?.let { i -> chatModel.setSelection(i) } }
    }

    private fun sendChat() {
        if (chatThread != null) return
        val q = chatInput.text.toString().trim()
        if (q.isEmpty()) return
        val model = chatModel.selectedItem as? String ?: "auto"
        chatOutput.text = ""
        chatCancel = false
        chatSend.isEnabled = false
        avatar.begin()
        val t0 = System.currentTimeMillis()
        chatThread = Thread({
            var streamed = false
            val msg = try {
                val filter = Reasoning.StreamFilter { piece ->
                    streamed = true
                    avatar.token(piece)
                    runOnUiThread { chatOutput.append(piece) }
                    !chatCancel
                }
                val images = listOfNotNull(chatImage?.absolutePath)
                val r = engine.router.chat(
                    ChatRequest(
                        model = model, messages = listOf(ChatMessage("user", q, images)), stream = true,
                        maxTokens = 1500, thinkingBudget = 1024,
                    ),
                    filter,
                )
                filter.finish()
                if (!streamed) runOnUiThread { chatOutput.text = Reasoning.strip(r.text) }
                avatar.end(r.text, streamed)
                val secs = (System.currentTimeMillis() - t0) / 1000.0
                val speed = if (r.completionTokens > 0 && secs > 0) " · %.1f tokens/s".format(r.completionTokens / secs) else ""
                val thought = (r.reasoning ?: Reasoning.split(r.text).first)?.let {
                    "\n\nRazonamiento (${it.length} caracteres): " + (if (it.length > 700) it.take(700) + "…" else it)
                } ?: ""
                "$thought\n\n— ${r.model}, %.1f s$speed".format(secs)
            } catch (e: Exception) {
                avatar.fail()
                "\n\n✗ ${e.message}"
            }
            runOnUiThread {
                chatOutput.append(msg)
                chatSend.isEnabled = true
                refreshModels()
            }
            chatThread = null
        }, "chat-prueba").apply { start() }
    }

    private fun pickImage() {
        if (chatImage != null) {
            chatImage = null
            chatImageText.text = ""
            return
        }
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*")
        try {
            startActivityForResult(i, REQ_IMAGE)
        } catch (_: Exception) {
            Toast.makeText(this, "No hay un selector de archivos disponible", Toast.LENGTH_LONG).show()
        }
    }

    private fun attachImage(uri: Uri) {
        val ext = (queryName(uri)?.substringAfterLast('.', "jpg") ?: "jpg").lowercase().take(5)
        val dest = File(cacheDir, "pregunta.$ext")
        try {
            contentResolver.openInputStream(uri)!!.use { input -> dest.outputStream().use { input.copyTo(it) } }
            chatImage = dest
            chatImageText.text = "Imagen adjunta: ${queryName(uri) ?: dest.name} (pulsa «Adjuntar imagen» otra vez para quitarla). " +
                if (engine.local.supportsVision()) "" else "El modelo local activo no tiene visión: usa Gemma 4."
        } catch (e: Exception) {
            Toast.makeText(this, "No se pudo leer la imagen: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopChat() {
        chatCancel = true
        engine.local.cancel()
        avatar.stop()
    }

    override fun onResume() {
        super.onResume()
        if (::avatar.isInitialized) avatar.reload()
    }

    override fun onDestroy() {
        if (::avatar.isInitialized) avatar.release()
        super.onDestroy()
    }
}
