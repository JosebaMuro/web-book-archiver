package com.webbookarchiver.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom

/**
 * Infinito Avatares dentro de WBA: el editor y generador de avatares animados
 * de Joseba (versión ligera, sin FreeLLMAPI) va en el APK como
 * libinfinitoavatares.so. Aquí se arranca como proceso local («infinito
 * avatares --no-open», solo en 127.0.0.1 y con una clave por sesión) y se
 * muestra su página en un WebView. Los avatares se guardan en
 * files/infinito/avatares, donde «Mi avatar» los encuentra solos.
 *
 * Las poses con IA van al puente de imágenes de WBA ([ImageBridge]), que hace
 * de FreeLLMAPI para el editor.
 */
class InfinitoEditorActivity : Activity() {
    companion object {
        private const val TAG = "InfinitoAvatares"
        private const val PICK_FILES = 41
        const val BINARY = "libinfinitoavatares.so"

        fun binary(a: Activity) = File(a.applicationInfo.nativeLibraryDir, BINARY)
        fun available(a: Activity) = binary(a).isFile
        fun home(a: Activity) = File(a.filesDir, "infinito")
    }

    private lateinit var web: WebView
    private lateinit var overlay: LinearLayout
    private lateinit var status: TextView
    private var proc: Process? = null
    /** Puente de imágenes: la API de WBA en un puerto local, que hace de FreeLLMAPI para el editor. */
    private var bridge: com.webbookarchiver.core.llm.ApiServer? = null
    private var fileCb: ValueCallback<Array<Uri>>? = null
    private val main = Handler(Looper.getMainLooper())

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Infinito Avatares"
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.allowFileAccess = false
            addJavascriptInterface(Bridge(), "Android")
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                    fileCb?.onReceiveValue(null)
                    fileCb = cb
                    val types = params.acceptTypes.orEmpty().filter { it.isNotBlank() }
                    val i = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE)
                    i.type = if (types.isNotEmpty() && types.all { it.startsWith("image/") }) "image/*" else "*/*"
                    if (params.mode == FileChooserParams.MODE_OPEN_MULTIPLE) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    return try {
                        startActivityForResult(Intent.createChooser(i, "Elegir archivo"), PICK_FILES)
                        true
                    } catch (_: Exception) {
                        fileCb = null
                        false
                    }
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                    val u = req.url
                    if (u.host == "127.0.0.1" || u.host == "localhost") return false
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, u)) }
                    return true
                }
                override fun onPageFinished(view: WebView, url: String?) { this@InfinitoEditorActivity.overlay.visibility = View.GONE }
            }
        }
        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xFF1C1B1F.toInt())
            setPadding(48, 48, 48, 48)
        }
        status = TextView(this).apply {
            text = "Abriendo Infinito Avatares…"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(0xFFE6E1E5.toInt())
            setPadding(0, 32, 0, 0)
        }
        overlay.addView(ProgressBar(this))
        overlay.addView(status)
        val root = FrameLayout(this)
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
        Insets.apply(this)
        start()
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun start() {
        val bin = binary(this)
        if (!bin.isFile) {
            status.text = "Infinito Avatares no está disponible en este dispositivo (solo móviles ARM de 64 bits)."
            return
        }
        Thread {
            try {
                val home = home(this)
                val files = File(home, "archivos").apply { mkdirs() }
                val port = freePort()
                val token = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
                val engine = AiEngine.init(this)
                val key = com.webbookarchiver.core.llm.ApiServer.newToken()
                val img = com.webbookarchiver.core.llm.ApiServer(engine.router, key, 0, false, { Log.i(TAG, it) }, engine.images)
                    .also { it.start() }
                bridge = img
                writeConfig(home, img.boundPort, key)
                val pb = ProcessBuilder(bin.path, "avatares", "--no-open").directory(home).redirectErrorStream(true)
                pb.environment().apply {
                    put("HOME", File(home, "home").apply { mkdirs() }.path)
                    put("TMPDIR", cacheDir.path)
                    put("LANG", "es_ES.UTF-8")
                    put("INFINITO_HOME", home.path)
                    put("INFINITO_DATA", File(home, "datos").path)
                    put("INFINITO_FILES", files.path)
                    put("INFINITO_GUI_PORT", port.toString())
                    put("INFINITO_GUI_TOKEN", token)
                    put("INFINITO_ANDROID_APP", "1")
                    // Las poses con IA: el puente de WBA hace de FreeLLMAPI.
                    put("INFINITO_FREELLMAPI_PORT", img.boundPort.toString())
                }
                val p = pb.start()
                proc = p
                Thread { runCatching { p.inputStream.bufferedReader().forEachLine { Log.i(TAG, it) } } }.start()
                val deadline = System.currentTimeMillis() + 20_000
                while (System.currentTimeMillis() < deadline) {
                    if (!p.isAlive) throw IllegalStateException("se cerró al arrancar (código ${p.exitValue()})")
                    val ok = runCatching { Socket().use { s -> s.connect(InetSocketAddress("127.0.0.1", port), 500) } }.isSuccess
                    if (ok) {
                        main.post { web.loadUrl("http://127.0.0.1:$port/app/#t=$token&editor=1") }
                        return@Thread
                    }
                    Thread.sleep(200)
                }
                throw IllegalStateException("no respondió a tiempo")
            } catch (e: Exception) {
                Log.e(TAG, "arranque", e)
                main.post { status.text = "No se pudo abrir Infinito Avatares: ${e.message}" }
            }
        }.start()
    }

    /** config.json de Infinito: su «FreeLLMAPI» es el puente de WBA (con su clave de esta sesión). */
    private fun writeConfig(home: File, port: Int, key: String) {
        val f = File(home, "config.json")
        val o = runCatching { org.json.JSONObject(f.readText()) }.getOrDefault(org.json.JSONObject())
        o.put("freellmapi", org.json.JSONObject().put("id", "freellmapi").put("name", "IA de Web Book Archiver")
            .put("url", "http://127.0.0.1:$port").put("api_key", key).put("dashboard", ""))
        o.put("freellmapi_manual", true)
        home.mkdirs()
        f.writeText(o.toString(2))
    }

    @Deprecated("API de actividades clásica")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_FILES) return
        val cb = fileCb ?: return
        fileCb = null
        if (resultCode != RESULT_OK || data == null) { cb.onReceiveValue(null); return }
        val clip = data.clipData
        val uris = if (clip != null) Array(clip.itemCount) { clip.getItemAt(it).uri } else data.data?.let { arrayOf(it) }
        cb.onReceiveValue(uris)
    }

    @Deprecated("API de actividades clásica")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        proc?.destroy()
        proc = null
        bridge?.stop()
        AiEngine.localImages.stop() // libera los ~2 GB de SD-Turbo
        bridge = null
        web.destroy()
        super.onDestroy()
    }

    /** Lo que la página de Infinito pide a la app (window.Android). */
    inner class Bridge {
        /** «Exportar»: copia el .zip a Descargas/WebBookArchiver. */
        @JavascriptInterface
        fun saveFile(name: String) {
            if (name.isEmpty() || name.contains('/') || name.startsWith(".")) return
            val f = File(home(this@InfinitoEditorActivity), "archivos/$name")
            if (!f.isFile) return
            Thread {
                val msg = try {
                    if (Build.VERSION.SDK_INT >= 29) {
                        val values = ContentValues().apply {
                            put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
                            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/WebBookArchiver")
                        }
                        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)!!
                        contentResolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
                        "Guardado en Descargas/WebBookArchiver: ${f.name}"
                    } else {
                        "Guardado en ${f.path}"
                    }
                } catch (e: Exception) {
                    "No se pudo guardar: ${e.message}"
                }
                main.post { Toast.makeText(this@InfinitoEditorActivity, msg, Toast.LENGTH_LONG).show() }
            }.start()
        }
    }
}
