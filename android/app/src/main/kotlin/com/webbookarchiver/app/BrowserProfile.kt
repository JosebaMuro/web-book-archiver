package com.webbookarchiver.app

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView

/**
 * Ajustes del navegador integrado, compartidos por el rastreo (WebView invisible)
 * y por la pantalla «Navegar e iniciar sesión». Como los dos usan el mismo
 * almacén de cookies y el mismo agente de usuario, una sesión iniciada a mano
 * en tu cuenta sigue abierta cuando se archiva.
 */
data class BrowserOptions(
    /** "mobile" | "desktop" | "custom" */
    val uaMode: String = "mobile",
    val customUa: String = "",
    /** Cierra o rechaza los avisos de cookies y quita capas que tapan el contenido. */
    val dismissOverlays: Boolean = true,
    /** Pulsa «Ver más / Cargar más», abre <details> y sigue el scroll infinito. */
    val expandContent: Boolean = true,
    /** Cookies de terceros (necesarias para algunos inicios de sesión con Google, etc.). */
    val thirdPartyCookies: Boolean = true,
    /** Espera adicional tras cargar, para webs lentas (segundos). */
    val extraWaitSec: Int = 0,
    /** Reintentos ante errores pasajeros (429, 503, tiempo agotado). */
    val retries: Int = 2,
)

object BrowserProfile {
    private const val PREFS = "navegador"

    /** Chrome de escritorio (Windows); la versión de Chrome se toma del WebView instalado. */
    private const val DESKTOP_UA_TEMPLATE =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/%s Safari/537.36"

    fun load(context: Context): BrowserOptions {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return BrowserOptions(
            uaMode = p.getString("ua_mode", "mobile") ?: "mobile",
            customUa = p.getString("ua_custom", "") ?: "",
            dismissOverlays = p.getBoolean("overlays", true),
            expandContent = p.getBoolean("expand", true),
            thirdPartyCookies = p.getBoolean("third_party", true),
            extraWaitSec = p.getInt("extra_wait", 0),
            retries = p.getInt("retries", 2),
        )
    }

    fun save(context: Context, o: BrowserOptions) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("ua_mode", o.uaMode)
            .putString("ua_custom", o.customUa)
            .putBoolean("overlays", o.dismissOverlays)
            .putBoolean("expand", o.expandContent)
            .putBoolean("third_party", o.thirdPartyCookies)
            .putInt("extra_wait", o.extraWaitSec)
            .putInt("retries", o.retries)
            .apply()
    }

    /** Agente de usuario que corresponde a las opciones, a partir del del WebView. */
    fun userAgent(context: Context, o: BrowserOptions): String {
        val base = try {
            WebSettings.getDefaultUserAgent(context)
        } catch (_: Exception) {
            com.webbookarchiver.core.USER_AGENT
        }
        // El WebView se anuncia con "; wv" y "Version/4.0": algunas webs lo tratan
        // como una app embebida y no como un navegador. Se quitan esas marcas.
        val mobile = base.replace("; wv)", ")").replace(Regex(" Version/\\d+(\\.\\d+)*"), "")
        return when (o.uaMode) {
            "desktop" -> {
                val chrome = Regex("Chrome/([\\d.]+)").find(base)?.groupValues?.get(1) ?: "131.0.0.0"
                // Las webs solo ven la versión mayor (como hace Chrome desde 2022).
                String.format(DESKTOP_UA_TEMPLATE, chrome.substringBefore('.') + ".0.0.0")
            }
            "custom" -> o.customUa.trim().ifEmpty { mobile }
            else -> mobile
        }
    }

    /** Idioma de la web: el del sistema primero, luego español e inglés. */
    fun acceptLanguage(): String {
        val tag = java.util.Locale.getDefault().toLanguageTag()
        val lang = java.util.Locale.getDefault().language
        val parts = linkedSetOf(tag, lang, "es-ES", "es", "en")
        return parts.withIndex().joinToString(",") { (i, v) -> if (i == 0) v else "$v;q=${"%.1f".format(java.util.Locale.US, maxOf(0.1, 1.0 - i * 0.1))}" }
    }

    /** Configura un WebView (visible o no) con los ajustes comunes. */
    @SuppressLint("SetJavaScriptEnabled")
    fun configure(context: Context, wv: WebView, o: BrowserOptions): String {
        val ua = userAgent(context, o)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            loadsImagesAutomatically = true
            mediaPlaybackRequiresUserGesture = true
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false
            allowContentAccess = false
            // Webs HTTPS que cargan alguna imagen o script por HTTP.
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = ua
        }
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(wv, o.thirdPartyCookies)
        return ua
    }

    /** Borra cookies, almacenamiento web y caché: cierra todas las sesiones iniciadas. */
    fun clearSession(context: Context, done: () -> Unit = {}) {
        CookieManager.getInstance().removeAllCookies { CookieManager.getInstance().flush(); done() }
        android.webkit.WebStorage.getInstance().deleteAllData()
        try {
            WebView(context).apply { clearCache(true); destroy() }
        } catch (_: Exception) {
        }
    }
}
