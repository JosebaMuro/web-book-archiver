package com.webbookarchiver.app

import android.content.Intent
import android.widget.Button
import android.widget.EditText
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import com.webbookarchiver.core.CrawlOptions
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit

@RunWith(org.robolectric.RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AppSmokeTest {

    private var server: HttpServer? = null

    @After
    fun tearDown() { server?.stop(0) }

    private fun serveFixtures(): String {
        val dir = File(System.getProperty("wba.fixtures"))
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/") { ex ->
            var f = File(dir, ex.requestURI.path.removePrefix("/"))
            if (f.isDirectory) f = File(f, "index.html")
            if (!f.isFile) { ex.sendResponseHeaders(404, -1); ex.close(); return@createContext }
            ex.responseHeaders.add("Content-Type", if (f.name.endsWith(".png")) "image/png" else "text/html; charset=utf-8")
            val b = f.readBytes()
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        s.start()
        server = s
        return "http://127.0.0.1:${s.address.port}"
    }

    private fun <T> find(root: android.view.View, cls: Class<T>, pred: (T) -> Boolean): T? {
        if (cls.isInstance(root) && pred(cls.cast(root))) return cls.cast(root)
        if (root is android.view.ViewGroup) for (i in 0 until root.childCount) find(root.getChildAt(i), cls, pred)?.let { return it }
        return null
    }

    @Test
    fun activityBuildsUiAndStartsService() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val root = activity.window.decorView
        val url = find(root, EditText::class.java) { it.hint == "https://ejemplo.com/docs" }
        assertNotNull(url)
        val start = find(root, Button::class.java) { it.text == "Archivar" }!!
        // Sin URL: no arranca.
        start.performClick()
        assertEquals(null, shadowOf(activity).nextStartedService)
        url!!.setText("ejemplo.com/docs")
        start.performClick()
        val intent = shadowOf(activity).nextStartedService
        assertNotNull(intent)
        assertEquals(ArchiveService.ACTION_START, intent.action)
        val req = ArchiveJob.pending!!
        assertEquals("ejemplo.com/docs", req.options.startUrl)
        assertEquals("browser", req.engine)
        assertTrue(req.makeEpub && req.makePdf)
        ArchiveJob.pending = null
    }

    @Test
    fun shareIntentFillsUrl() {
        val i = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "Mira esto: https://ejemplo.org/guia/intro")
        val activity = Robolectric.buildActivity(MainActivity::class.java, i).setup().get()
        val url = find(activity.window.decorView, EditText::class.java) { it.hint == "https://ejemplo.com/docs" }!!
        assertEquals("https://ejemplo.org/guia/intro", url.text.toString())
    }

    @Test
    fun serviceArchivesSiteWithStaticEngineAndBuildsEpub() {
        val base = serveFixtures()
        val ctx = RuntimeEnvironment.getApplication()
        ArchiveJob.pending = JobRequest(
            options = CrawlOptions(startUrl = "$base/", delaySeconds = 0.0, maxPages = 10),
            title = "Prueba", engine = "static", makeEpub = true, makePdf = false,
            blockAds = true, ignoreHttpsErrors = false, copyToDownloads = true,
        )
        val controller = Robolectric.buildService(ArchiveService::class.java,
            Intent(ctx, ArchiveService::class.java).setAction(ArchiveService.ACTION_START))
        controller.create().startCommand(0, 1)
        // El trabajo corre en otro hilo; se espera a que termine.
        val deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(60)
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            if (!ArchiveJob.running && ArchiveJob.status.startsWith("Listo")) break
            Thread.sleep(100)
        }
        ShadowLooper.idleMainLooper()
        val log = ArchiveJob.logSnapshot().joinToString("\n")
        assertTrue("estado: ${ArchiveJob.status}\n$log", ArchiveJob.status.startsWith("Listo: 3 páginas"))
        val epub = ArchiveJob.lastOutputs.single().file
        assertTrue(epub.exists() && epub.length() > 1000)
        assertTrue(epub.path.contains("archivos"))
        // El proveedor sirve el fichero a otras apps y rechaza rutas fuera de su carpeta.
        val uri = ArchiveFileProvider.uriFor(ctx, epub)
        val provider = Robolectric.buildContentProvider(ArchiveFileProvider::class.java).create(ArchiveFileProvider.AUTHORITY).get()
        assertEquals("application/epub+zip", provider.getType(uri))
        provider.openFile(uri, "r").use { assertEquals(epub.length(), it.statSize) }
        val cursor = provider.query(uri, null, null, null, null)
        assertTrue(cursor.moveToFirst())
        assertEquals(epub.name, cursor.getString(0))
        var rejected = false
        try {
            provider.openFile(android.net.Uri.parse("content://${ArchiveFileProvider.AUTHORITY}/../../secreto"), "r")
        } catch (_: java.io.FileNotFoundException) { rejected = true }
        assertTrue(rejected)
        assertFalse(ArchiveJob.running)
    }
}
