package com.webbookarchiver.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.webbookarchiver.core.CrawlOptions
import com.webbookarchiver.core.Version
import java.io.File

/** Pantalla principal: formulario de rastreo, progreso, registro y libros generados. */
class MainActivity : Activity(), ArchiveJob.Listener {

    private lateinit var urlInput: EditText
    private lateinit var titleInput: EditText
    private lateinit var maxPagesInput: EditText
    private lateinit var depthInput: EditText
    private lateinit var wholeDomainCheck: CheckBox
    private lateinit var pendingButton: Button
    private lateinit var pendingText: TextView
    private lateinit var pendingScroll: ScrollView
    private var showPending = false
    private lateinit var prefixInput: EditText
    private lateinit var delayInput: EditText
    private lateinit var engineSpinner: Spinner
    private lateinit var epubCheck: CheckBox
    private lateinit var pdfCheck: CheckBox
    private lateinit var graphCheck: CheckBox
    private lateinit var pageScroll: ScrollView
    /** Vistas del formulario: se ocultan mientras se archiva para dejar fijo el registro. */
    private val formViews = mutableListOf<View>()
    private var monitorMode: Boolean? = null
    private lateinit var subdomainsCheck: CheckBox
    private lateinit var avCheck: CheckBox
    private lateinit var robotsCheck: CheckBox
    private lateinit var adsCheck: CheckBox
    private lateinit var resumeCheck: CheckBox
    private lateinit var httpsCheck: CheckBox
    private lateinit var downloadsCheck: CheckBox
    private lateinit var aiCheck: CheckBox
    private lateinit var uaSpinner: Spinner
    private lateinit var uaCustomInput: EditText
    private lateinit var overlaysCheck: CheckBox
    private lateinit var expandCheck: CheckBox
    private lateinit var thirdPartyCheck: CheckBox
    private lateinit var extraWaitInput: EditText
    private lateinit var retriesInput: EditText
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var resultsBox: LinearLayout
    private lateinit var logText: TextView
    private lateinit var logScroll: ScrollView

    private var pendingSave: File? = null

    companion object {
        private const val REQ_SAVE = 10
        private const val REQ_NOTIF = 11
        private const val REQ_BROWSER = 12
        private val UA_MODES = listOf("mobile", "desktop", "custom")
        private const val PREFS = "ajustes"
        private val URL_RE = Regex("https?://\\S+")
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    // ------------------------------------------------------------------ interfaz
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLog.install(this)
        title = "Web Book Archiver"
        setContentView(buildUi())
        Insets.apply(this)
        loadPrefs()
        handleShareIntent(intent)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
        CrashLog.takePending(this)?.let { showErrorReport(it) }
    }

    /** Enseña el informe del último fallo, con un botón para copiarlo y enviarlo. */
    private fun showErrorReport(report: String) {
        AlertDialog.Builder(this)
            .setTitle("La última vez hubo un error")
            .setMessage(report.take(3000))
            .setPositiveButton("Copiar informe") { _, _ ->
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Error de Web Book Archiver", report))
                Toast.makeText(this, "Informe copiado: pégalo en el chat", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    /** "Compartir" una página desde el navegador rellena la URL. */
    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        URL_RE.find(text)?.let { urlInput.setText(it.value) }
    }

    private fun label(text: String, bold: Boolean = false, size: Float = 14f) = TextView(this).apply {
        this.text = text
        textSize = size
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(10), 0, dp(2))
    }

    private fun input(hint: String, type: Int) = EditText(this).apply {
        this.hint = hint
        inputType = type
        setSingleLine(true)
    }

    private fun check(text: String, checked: Boolean) = CheckBox(this).apply {
        this.text = text
        isChecked = checked
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEachIndexed { i, v ->
            addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (i > 0) marginStart = dp(8)
            })
        }
    }

    private fun column(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        views.forEach { addView(it) }
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(24))
        }
        val number = InputType.TYPE_CLASS_NUMBER
        urlInput = input("https://ejemplo.com/docs", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        titleInput = input("Archivo de ejemplo.com", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        maxPagesInput = input("30", number)
        depthInput = input("4", number)
        prefixInput = input("/docs (opcional)", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        delayInput = input("0.8", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        engineSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Navegador (ejecuta JavaScript)", "Estático (más rápido, sin JavaScript)"))
        }
        epubCheck = check("EPUB", true)
        pdfCheck = check("PDF", true)
        graphCheck = check("Grafo de conocimiento", false)
        subdomainsCheck = check("Incluir subdominios", false)
        wholeDomainCheck = check("Todo el dominio (sin límite de páginas ni de profundidad)", false).apply {
            setOnCheckedChangeListener { _, on -> maxPagesInput.isEnabled = !on; depthInput.isEnabled = !on }
        }
        avCheck = check("Descargar audio y vídeo", true)
        robotsCheck = check("Respetar robots.txt", true)
        adsCheck = check("Bloquear peticiones de publicidad", true)
        resumeCheck = check("Reanudar el rastreo anterior de esta web", true)
        httpsCheck = check("Ignorar errores de certificado HTTPS", false)
        downloadsCheck = check("Guardar una copia en Descargas", Build.VERSION.SDK_INT >= 29).apply {
            isEnabled = Build.VERSION.SDK_INT >= 29
        }

        aiCheck = check("Añadir un resumen con IA a cada capítulo (más lento)", false)

        uaCustomInput = input("Agente de usuario (User-Agent) completo", InputType.TYPE_CLASS_TEXT).apply { visibility = View.GONE }
        uaSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Móvil (Chrome para Android)", "Escritorio (Chrome para Windows)", "Personalizado"))
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    uaCustomInput.visibility = if (pos == 2) View.VISIBLE else View.GONE
                }
                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            }
        }
        overlaysCheck = check("Cerrar avisos de cookies y ventanas que tapan el contenido", true)
        expandCheck = check("Desplegar contenido: «Ver más», «Cargar más» y scroll infinito", true)
        thirdPartyCheck = check("Permitir cookies de terceros (algunos inicios de sesión las necesitan)", true)
        extraWaitInput = input("0", InputType.TYPE_CLASS_NUMBER)
        retriesInput = input("2", InputType.TYPE_CLASS_NUMBER)
        val loginButton = Button(this).apply {
            text = "Navegar e iniciar sesión…"
            setOnClickListener { openBrowser() }
        }

        startButton = Button(this).apply { text = "Archivar"; setOnClickListener { startJob() } }
        stopButton = Button(this).apply { text = "Detener"; setOnClickListener { ArchiveService.stop(this@MainActivity) } }
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 30 }
        statusText = TextView(this).apply { textSize = 13f }
        resultsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        logText = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
        }
        pendingText = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
        }
        pendingScroll = ScrollView(this).apply {
            addView(pendingText)
            setBackgroundColor(0x1430A0FF)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            visibility = View.GONE
        }
        pendingButton = Button(this).apply {
            text = "URLs pendientes"
            setOnClickListener { showPending = !showPending; refreshPending() }
        }
        logScroll = ScrollView(this).apply {
            addView(logText)
            setBackgroundColor(0x14808080)
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }

        root.addView(label("Dirección web", bold = true))
        root.addView(urlInput)
        root.addView(label("Título del libro (opcional)"))
        root.addView(titleInput)
        root.addView(row(column(label("Máx. páginas"), maxPagesInput), column(label("Profundidad"), depthInput)))
        root.addView(wholeDomainCheck)
        root.addView(TextView(this).apply {
            text = "Recorre todas las páginas del dominio de la dirección (p. ej. todo www.wikipedia.org; con «Incluir subdominios», también es.wikipedia.org…). En webs grandes puede tardar días y ocupar mucho: puedes detenerlo y reanudarlo cuando quieras."
            textSize = 12f
        })
        root.addView(row(column(label("Prefijo de ruta"), prefixInput), column(label("Pausa (s)"), delayInput)))
        root.addView(label("Motor"))
        root.addView(engineSpinner)
        root.addView(label("Navegador", bold = true))
        root.addView(TextView(this).apply {
            text = "Para webs con cuenta (suscripciones, foros, intranets): inicia sesión en el navegador integrado y el archivado usará esa sesión."
            textSize = 12f
        })
        root.addView(loginButton)
        root.addView(label("Identificarse como"))
        root.addView(uaSpinner)
        root.addView(uaCustomInput)
        listOf(overlaysCheck, expandCheck, thirdPartyCheck).forEach { root.addView(it) }
        root.addView(row(column(label("Espera extra (s)"), extraWaitInput), column(label("Reintentos"), retriesInput)))
        root.addView(label("Formatos"))
        root.addView(row(epubCheck, pdfCheck))
        root.addView(graphCheck)
        root.addView(TextView(this).apply {
            text = "El grafo une páginas, secciones, conceptos y archivos multimedia (visor HTML, JSON, GraphML y .zip con todo). Con la IA activada añade además las relaciones que encuentre en el texto."
            textSize = 12f
        })
        root.addView(label("Opciones"))
        listOf(subdomainsCheck, avCheck, robotsCheck, adsCheck, resumeCheck, httpsCheck, downloadsCheck, aiCheck).forEach { root.addView(it) }
        for (i in 0 until root.childCount) formViews += root.getChildAt(i)
        root.addView(row(startButton, stopButton).apply { setPadding(0, dp(12), 0, 0) })
        root.addView(progressBar)
        root.addView(statusText)
        val resultsLabel = label("Libros generados", bold = true)
        root.addView(resultsLabel)
        root.addView(resultsBox)
        resultsViews += resultsLabel
        resultsViews += resultsBox
        root.addView(pendingButton)
        root.addView(pendingScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220)))
        root.addView(label("Registro", bold = true))
        root.addView(logScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(260)))

        pageScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }
        return pageScroll
    }

    private val resultsViews = mutableListOf<View>()

    /** Panel «URLs pendientes»: la cola del rastreo, en el orden en que se visitará. */
    private fun refreshPending() {
        val running = ArchiveJob.running
        val urls = ArchiveJob.pendingUrls
        val n = ArchiveJob.queued
        pendingButton.visibility = if (running || n > 0) View.VISIBLE else View.GONE
        pendingButton.text = (if (showPending) "▾ " else "▸ ") + "URLs pendientes ($n en cola · ${ArchiveJob.visited} visitadas)"
        pendingScroll.visibility = if (showPending && pendingButton.visibility == View.VISIBLE) View.VISIBLE else View.GONE
        if (pendingScroll.visibility == View.VISIBLE) {
            pendingText.text = if (urls.isEmpty()) "La cola está vacía."
            else urls.mapIndexed { i, u -> "${i + 1}. $u" }.joinToString("\n") +
                if (n > urls.size) "\n… y ${n - urls.size} más (lista completa en pending_urls.txt de la carpeta del libro)" else ""
        }
    }

    /**
     * Mientras se archiva, la pantalla se queda fija en el progreso y el registro:
     * se ocultan el formulario y los resultados y el registro ocupa el resto.
     */
    private fun setMonitorMode(on: Boolean) {
        if (monitorMode == on) return
        monitorMode = on
        val vis = if (on) View.GONE else View.VISIBLE
        formViews.forEach { it.visibility = vis }
        resultsViews.forEach { it.visibility = vis }
        val h = if (on) maxOf(dp(260), resources.displayMetrics.heightPixels - dp(320)) else dp(260)
        logScroll.layoutParams = logScroll.layoutParams.apply { height = h }
        pageScroll.post {
            if (on) pageScroll.scrollTo(0, 0) else pageScroll.scrollTo(0, 0)
            logScroll.fullScroll(View.FOCUS_DOWN)
        }
    }

    // ---------------------------------------------------------------- ajustes
    private fun loadPrefs() {
        val p = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        urlInput.setText(p.getString("url", ""))
        maxPagesInput.setText(p.getString("max", "30"))
        depthInput.setText(p.getString("depth", "4"))
        wholeDomainCheck.isChecked = p.getBoolean("wholeDomain", false)
        prefixInput.setText(p.getString("prefix", ""))
        delayInput.setText(p.getString("delay", "0.8"))
        engineSpinner.setSelection(if (p.getString("engine", "browser") == "static") 1 else 0)
        epubCheck.isChecked = p.getBoolean("epub", true)
        pdfCheck.isChecked = p.getBoolean("pdf", true)
        graphCheck.isChecked = p.getBoolean("graph", false)
        subdomainsCheck.isChecked = p.getBoolean("subdomains", false)
        avCheck.isChecked = p.getBoolean("av", true)
        robotsCheck.isChecked = p.getBoolean("robots", true)
        adsCheck.isChecked = p.getBoolean("ads", true)
        resumeCheck.isChecked = p.getBoolean("resume", true)
        httpsCheck.isChecked = p.getBoolean("https", false)
        if (downloadsCheck.isEnabled) downloadsCheck.isChecked = p.getBoolean("downloads", true)
        aiCheck.isChecked = p.getBoolean("ia", false)
        val b = BrowserProfile.load(this)
        uaSpinner.setSelection(UA_MODES.indexOf(b.uaMode).coerceAtLeast(0))
        uaCustomInput.setText(b.customUa)
        uaCustomInput.visibility = if (b.uaMode == "custom") View.VISIBLE else View.GONE
        overlaysCheck.isChecked = b.dismissOverlays
        expandCheck.isChecked = b.expandContent
        thirdPartyCheck.isChecked = b.thirdPartyCookies
        extraWaitInput.setText(b.extraWaitSec.toString())
        retriesInput.setText(b.retries.toString())
    }

    private fun browserOptions() = BrowserOptions(
        uaMode = UA_MODES[uaSpinner.selectedItemPosition.coerceIn(0, UA_MODES.size - 1)],
        customUa = uaCustomInput.text.toString().trim(),
        dismissOverlays = overlaysCheck.isChecked,
        expandContent = expandCheck.isChecked,
        thirdPartyCookies = thirdPartyCheck.isChecked,
        extraWaitSec = extraWaitInput.text.toString().toIntOrNull()?.coerceIn(0, 60) ?: 0,
        retries = retriesInput.text.toString().toIntOrNull()?.coerceIn(0, 10) ?: 2,
    )

    /** Abre el navegador visible (misma sesión que el rastreo) en la dirección escrita. */
    private fun openBrowser() {
        savePrefs()
        val url = urlInput.text.toString().trim()
        val i = Intent(this, BrowserActivity::class.java)
        if (url.isNotEmpty()) i.putExtra(BrowserActivity.EXTRA_URL, url)
        startActivityForResult(i, REQ_BROWSER)
    }

    private fun savePrefs() {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("url", urlInput.text.toString())
            .putString("max", maxPagesInput.text.toString())
            .putString("depth", depthInput.text.toString())
            .putBoolean("wholeDomain", wholeDomainCheck.isChecked)
            .putString("prefix", prefixInput.text.toString())
            .putString("delay", delayInput.text.toString())
            .putString("engine", if (engineSpinner.selectedItemPosition == 1) "static" else "browser")
            .putBoolean("epub", epubCheck.isChecked)
            .putBoolean("pdf", pdfCheck.isChecked)
            .putBoolean("graph", graphCheck.isChecked)
            .putBoolean("subdomains", subdomainsCheck.isChecked)
            .putBoolean("av", avCheck.isChecked)
            .putBoolean("robots", robotsCheck.isChecked)
            .putBoolean("ads", adsCheck.isChecked)
            .putBoolean("resume", resumeCheck.isChecked)
            .putBoolean("https", httpsCheck.isChecked)
            .putBoolean("downloads", downloadsCheck.isChecked)
            .putBoolean("ia", aiCheck.isChecked)
            .apply()
        BrowserProfile.save(this, browserOptions())
    }

    // ---------------------------------------------------------------- acciones
    private fun startJob() {
        val url = urlInput.text.toString().trim()
        if (url.isEmpty()) {
            urlInput.error = "Escribe la dirección de la web"
            urlInput.requestFocus()
            Toast.makeText(this, "Escribe la dirección de la web", Toast.LENGTH_LONG).show()
            return
        }
        if (!epubCheck.isChecked && !pdfCheck.isChecked && !graphCheck.isChecked) {
            Toast.makeText(this, "Elige al menos un formato (EPUB, PDF o grafo)", Toast.LENGTH_LONG).show()
            return
        }
        if (ArchiveJob.running) {
            if (!ArchiveService.alive) {
                // Estado de un archivado anterior que no terminó bien (p. ej. el sistema
                // cerró el servicio): se limpia para poder empezar de nuevo.
                ArchiveJob.finished(emptyList(), null, "El archivado anterior se interrumpió.")
            } else {
                Toast.makeText(this, "Ya hay un archivado en curso. Pulsa «Detener» para pararlo.", Toast.LENGTH_LONG).show()
                return
            }
        }
        // Webs de documentación con versiones e idiomas (docs.python.org/es/3.14/…): sin
        // prefijo escrito se archiva solo esa versión. Escribir «/» en el prefijo lo evita.
        val typedPrefix = prefixInput.text.toString().trim().ifEmpty { null }
        val autoPrefix = if (typedPrefix == null && !wholeDomainCheck.isChecked) {
            try { com.webbookarchiver.core.Urls.versionedDocsPrefix(com.webbookarchiver.core.Urls.ensureScheme(url)) } catch (_: Exception) { null }
        } else null
        val options = CrawlOptions(
            startUrl = url,
            // Todo el dominio: 0 páginas y profundidad -1 = sin límite.
            maxPages = if (wholeDomainCheck.isChecked) 0 else maxPagesInput.text.toString().toIntOrNull()?.coerceIn(1, 100_000) ?: 30,
            maxDepth = if (wholeDomainCheck.isChecked) -1 else depthInput.text.toString().toIntOrNull()?.coerceIn(0, 100) ?: 4,
            delaySeconds = delayInput.text.toString().replace(',', '.').toDoubleOrNull()?.coerceIn(0.0, 60.0) ?: 0.8,
            pathPrefix = typedPrefix ?: autoPrefix,
            allowSubdomains = subdomainsCheck.isChecked,
            downloadAudioVideo = avCheck.isChecked,
            resume = resumeCheck.isChecked,
            respectRobots = robotsCheck.isChecked,
            retries = retriesInput.text.toString().toIntOrNull()?.coerceIn(0, 10) ?: 2,
        )
        try {
            val u = com.webbookarchiver.core.Urls.parse(com.webbookarchiver.core.Urls.ensureScheme(url))
            require((u.scheme == "http" || u.scheme == "https") && u.hostname.isNotEmpty())
        } catch (_: Exception) {
            urlInput.error = "La dirección no es válida"
            urlInput.requestFocus()
            Toast.makeText(this, "La dirección no es válida", Toast.LENGTH_LONG).show()
            return
        }
        if (aiCheck.isChecked) {
            val ai = AiEngine.init(this)
            if (ai.activeModel() == null && ai.config.credentials().none { it.enabled && it.apiKey.isNotBlank() }) {
                AlertDialog.Builder(this)
                    .setTitle("Resumen con IA")
                    .setMessage("Para resumir hace falta un modelo local descargado o la clave de algún proveedor. ¿Abrir la pantalla de IA?")
                    .setPositiveButton("Abrir") { _, _ -> startActivity(Intent(this, AiActivity::class.java)) }
                    .setNegativeButton("Cancelar", null)
                    .show()
                return
            }
        }
        savePrefs()
        logText.text = "[i] Iniciando el archivado de $url…"
        val request = JobRequest(
            options = options,
            autoPrefix = autoPrefix != null,
            title = titleInput.text.toString().trim().ifEmpty { null },
            engine = if (engineSpinner.selectedItemPosition == 1) "static" else "browser",
            makeEpub = epubCheck.isChecked,
            makePdf = pdfCheck.isChecked,
            makeGraph = graphCheck.isChecked,
            blockAds = adsCheck.isChecked,
            ignoreHttpsErrors = httpsCheck.isChecked,
            copyToDownloads = downloadsCheck.isChecked,
            aiSummary = aiCheck.isChecked,
            browser = browserOptions(),
        )
        checkStorageThenStart(request, url)

    }

    /**
     * Cada web necesita 5 GB de espacio de trabajo. Si el móvil no los tiene libres, se
     * ofrece usar el espacio disponible dejando un margen para que el sistema siga
     * estable (como la reserva de RAM): funciona igual, por partes, con volúmenes más
     * pequeños y más despacio.
     */
    private fun checkStorageThenStart(request: JobRequest, url: String) {
        val root = ArchiveService.archivesRoot(this)
        val S = com.webbookarchiver.core.Storage
        val reduced = if (request.storageLimitMb > 0) S.reducedLimitMb(request.storageLimitMb, root.usableSpace, root.totalSpace) else null
        if (reduced == null) { launchJob(request, url); return }
        val gb = { mb: Double -> "%.1f".format(mb / 1024) }
        val wanted = gb(request.storageLimitMb)
        val freeGb = gb(root.usableSpace / 1048576.0)
        val margin = gb(S.safetyMargin(root.totalSpace) / 1048576.0)
        if (reduced <= 0.0) {
            AlertDialog.Builder(this)
                .setTitle("Falta almacenamiento")
                .setMessage("Cada web necesita $wanted GB de espacio de trabajo y solo hay $freeGb GB libres " +
                    "($margin GB se dejan siempre libres para que el móvil siga estable). Libera espacio y vuelve a intentarlo.")
                .setPositiveButton("Aceptar", null)
                .show()
            return
        }
        val volumeMb = S.volumeMbFor(reduced, request.volumeMb)
        AlertDialog.Builder(this)
            .setTitle("Poco almacenamiento libre")
            .setMessage("Cada web usa hasta $wanted GB y solo hay $freeGb GB libres.\n\n" +
                "Puedes usar el espacio disponible: ${gb(reduced)} GB, dejando $margin GB libres para que el móvil siga estable.\n\n" +
                "Ten en cuenta que:\n" +
                "• Probablemente saldrán más volúmenes, más pequeños (de como mucho ${volumeMb.toInt()} MB).\n" +
                "• Irá más despacio: si la web no cabe, se archiva por partes (encuaderna, borra lo descargado y sigue " +
                "rastreando) hasta terminar, y cada volumen es una pasada más de EPUB, PDF y grafo.\n" +
                "• Los libros terminados se quedan en el móvil y ocupan aparte.")
            .setPositiveButton("Usar ${gb(reduced)} GB") { _, _ ->
                launchJob(request.copy(storageLimitMb = reduced, volumeMb = volumeMb), url)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun launchJob(request: JobRequest, url: String) {
        try {
            ArchiveService.start(this, request)
        } catch (e: Exception) {
            // p. ej. ForegroundServiceStartNotAllowedException o SecurityException en Android 12+.
            CrashLog.record(this, "No se pudo iniciar el servicio de archivado", e)
            CrashLog.takePending(this)?.let { showErrorReport(it) }
            statusText.text = "No se pudo iniciar: ${e.javaClass.simpleName}"
            return
        }
        startButton.isEnabled = false
        statusText.text = "Iniciando…"
        // Si en unos segundos el servicio no ha arrancado, se avisa en vez de quedarse callado.
        startButton.postDelayed({
            if (!ArchiveJob.running && !ArchiveService.alive && statusText.text == "Iniciando…") {
                statusText.text = "El sistema no dejó arrancar el archivado. Vuelve a pulsar «Archivar»."
                startButton.isEnabled = true
            }
        }, 8000)
    }

    private fun openFile(f: File) {
        if (f.name.endsWith(".grafo.html")) {
            GraphActivity.open(this, f)
            return
        }
        val uri = ArchiveFileProvider.uriFor(this, f)
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, ArchiveFileProvider.mimeOf(f.name))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(i)
        } catch (_: ActivityNotFoundException) {
            val what = if (f.name.endsWith(".epub")) "EPUB (p. ej. un lector de libros electrónicos)" else "PDF"
            Toast.makeText(this, "No hay ninguna app instalada para abrir $what", Toast.LENGTH_LONG).show()
        }
    }

    private fun shareFile(f: File) {
        val uri = ArchiveFileProvider.uriFor(this, f)
        val i = Intent(Intent.ACTION_SEND).setType(ArchiveFileProvider.mimeOf(f.name))
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(i, "Compartir ${f.name}"))
    }

    private fun saveAs(f: File) {
        pendingSave = f
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(ArchiveFileProvider.mimeOf(f.name))
            .putExtra(Intent.EXTRA_TITLE, f.name)
        try {
            startActivityForResult(i, REQ_SAVE)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Este dispositivo no permite elegir dónde guardar", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("API de Activity; suficiente para un único selector de documentos")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_BROWSER) {
            val url = data?.getStringExtra(BrowserActivity.RESULT_URL)
            if (resultCode == RESULT_OK && url != null) {
                urlInput.setText(url)
                Toast.makeText(this, "Dirección copiada. Pulsa «Archivar» para usar tu sesión.", Toast.LENGTH_LONG).show()
            }
            return
        }
        val src = pendingSave
        if (requestCode != REQ_SAVE || resultCode != RESULT_OK || src == null) return
        val target: Uri = data?.data ?: return
        Thread {
            val ok = try {
                contentResolver.openOutputStream(target)?.use { out -> src.inputStream().use { it.copyTo(out) } } != null
            } catch (_: Exception) {
                false
            }
            runOnUiThread {
                Toast.makeText(this, if (ok) "Guardado" else "No se pudo guardar el fichero", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun fileRow(f: File): View {
        val name = TextView(this).apply {
            text = "${f.name}  (${formatSize(f.length())})"
            setPadding(0, dp(6), 0, 0)
        }
        fun small(text: String, action: () -> Unit) = Button(this, null, android.R.attr.buttonStyleSmall).apply {
            this.text = text
            setOnClickListener { action() }
        }
        return column(name, row(small("Abrir") { openFile(f) }, small("Compartir") { shareFile(f) }, small("Guardar como…") { saveAs(f) }))
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format("%.1f MB", bytes / 1048576.0)
        bytes >= 1024 -> "${bytes / 1024} KB"
        else -> "$bytes B"
    }

    /** Todos los EPUB y PDF guardados en la app, del más reciente al más antiguo. */
    private fun allBooks(): List<File> =
        ArchiveService.archivesRoot(this).walkTopDown().maxDepth(2)
            .filter { it.isFile && (it.name.endsWith(".epub") || it.name.endsWith(".pdf") || it.name.endsWith(".grafo.html")) }
            .sortedByDescending { it.lastModified() }.toList()

    private fun showLibrary() {
        val books = allBooks()
        if (books.isEmpty()) {
            Toast.makeText(this, "Todavía no hay libros generados", Toast.LENGTH_SHORT).show()
            return
        }
        val names = books.map { "${it.parentFile?.name}/${it.name}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Mis libros")
            .setItems(names) { _, which -> showBookActions(books[which]) }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    private fun showBookActions(f: File) {
        AlertDialog.Builder(this)
            .setTitle(f.name)
            .setItems(arrayOf("Abrir", "Leer con IA (resumen, preguntas, explicaciones)", "Compartir", "Guardar como…", "Borrar este sitio (libros, medios y progreso)")) { _, which ->
                when (which) {
                    0 -> openFile(f)
                    1 -> ReaderActivity.open(this, f.parentFile!!, f.nameWithoutExtension)
                    2 -> shareFile(f)
                    3 -> saveAs(f)
                    4 -> confirmDelete(f.parentFile!!)
                }
            }
            .show()
    }

    private fun confirmDelete(dir: File) {
        AlertDialog.Builder(this)
            .setTitle("¿Borrar ${dir.name}?")
            .setMessage("Se borran los libros, las imágenes descargadas y el progreso guardado de esta web. Las copias de Descargas no se tocan.")
            .setPositiveButton("Borrar") { _, _ ->
                dir.deleteRecursively()
                refreshState()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "Mis libros")
        menu.add(0, 3, 1, "Inteligencia artificial")
        menu.add(0, 4, 2, "Navegar e iniciar sesión")
        menu.add(0, 5, 3, "Cerrar todas las sesiones web")
        menu.add(0, 2, 2, "Acerca de")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            1 -> showLibrary()
            3 -> startActivity(Intent(this, AiActivity::class.java))
            4 -> openBrowser()
            5 -> AlertDialog.Builder(this)
                .setTitle("¿Cerrar todas las sesiones web?")
                .setMessage("Se borran las cookies y los datos del navegador integrado.")
                .setPositiveButton("Borrar") { _, _ ->
                    BrowserProfile.clearSession(this) {
                        runOnUiThread { Toast.makeText(this, "Sesiones cerradas", Toast.LENGTH_SHORT).show() }
                    }
                }
                .setNegativeButton("Cancelar", null)
                .show()
            2 -> AlertDialog.Builder(this)
                .setTitle("Web Book Archiver ${Version.NAME}")
                .setMessage("Archiva un sitio web completo como libro EPUB y PDF para leerlo sin conexión.\n\n" +
                    "Los ficheros se guardan en la memoria de la app y, si lo eliges, en Descargas/${Downloads.FOLDER}.\n\n" +
                    "Respeta los derechos de autor y las condiciones de uso de cada web.")
                .setPositiveButton("Aceptar", null)
                .show()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    // ------------------------------------------------------------ estado en vivo
    override fun onStart() {
        super.onStart()
        ArchiveJob.addListener(this)
        logText.text = ArchiveJob.logSnapshot().joinToString("\n")
        refreshState()
    }

    override fun onStop() {
        ArchiveJob.removeListener(this)
        if (!ArchiveJob.running) savePrefs()
        super.onStop()
    }

    override fun onLog(line: String) {
        if (logText.lineCount > 600) {
            logText.text = ArchiveJob.logSnapshot().takeLast(400).joinToString("\n")
        }
        if (logText.length() > 0) logText.append("\n")
        logText.append(line)
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    override fun onStateChanged() = refreshState()

    private fun refreshState() {
        val running = ArchiveJob.running
        setMonitorMode(running)
        startButton.isEnabled = !running
        stopButton.isEnabled = running
        // Sin límite (todo el dominio) la barra no tiene final: se muestra en movimiento.
        progressBar.isIndeterminate = running && ArchiveJob.progressMax == 0
        progressBar.max = maxOf(1, ArchiveJob.progressMax)
        progressBar.progress = ArchiveJob.progressPages
        refreshPending()
        progressBar.visibility = if (running || ArchiveJob.progressPages > 0) View.VISIBLE else View.INVISIBLE
        statusText.text = ArchiveJob.status

        resultsBox.removeAllViews()
        val books = if (ArchiveJob.lastOutputs.isNotEmpty()) ArchiveJob.lastOutputs.map { it.file }.filter { it.exists() }
        else allBooks().take(4)
        if (books.isEmpty()) {
            resultsBox.addView(TextView(this).apply {
                text = "Aún no hay libros. Escribe una dirección y pulsa «Archivar»."
                textSize = 13f
            })
        } else {
            books.forEach { resultsBox.addView(fileRow(it)) }
            if (ArchiveJob.lastOutputs.isEmpty()) {
                resultsBox.addView(TextView(this).apply {
                    text = "Menú ⋮ › Mis libros para ver todos."
                    textSize = 12f
                    gravity = Gravity.END
                })
            }
        }
    }
}
