package com.webbookarchiver.app

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.webbookarchiver.core.llm.ApiServer
import com.webbookarchiver.core.llm.ChainEntry
import com.webbookarchiver.core.llm.Credential
import com.webbookarchiver.core.llm.RouterConfig
import com.webbookarchiver.core.llm.RoutingProfiles
import com.webbookarchiver.core.llm.RoutingStrategy
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Ajustes de la IA. Las claves de los proveedores y el token de la API se
 * guardan cifrados con una clave AES del almacén de claves de Android (no sale
 * del dispositivo y no entra en copias de seguridad).
 */
class AiConfig(context: Context) : RouterConfig {
    private val prefs: SharedPreferences = context.getSharedPreferences("ia", Context.MODE_PRIVATE)

    // ------------------------------------------------------------ cifrado
    private companion object {
        const val KEY_ALIAS = "wba-ia"
        const val KS = "AndroidKeyStore"
    }

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance(KS).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KS)
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, secretKey())
        val out = c.iv + c.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    private fun decrypt(enc: String): String? = try {
        val data = Base64.decode(enc, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, data, 0, 12))
        String(c.doFinal(data, 12, data.size - 12), Charsets.UTF_8)
    } catch (_: Exception) {
        null // clave del almacén perdida (p. ej. tras restaurar): hay que volver a introducirlas
    }

    private fun putSecret(name: String, value: String) = prefs.edit().putString(name, encrypt(value)).apply()
    private fun getSecret(name: String): String? = prefs.getString(name, null)?.let { decrypt(it) }

    // ------------------------------------------------------------ proveedores
    @Volatile private var credCache: List<Credential>? = null

    override fun credentials(): List<Credential> {
        credCache?.let { return it }
        val json = getSecret("credenciales") ?: return emptyList<Credential>().also { credCache = it }
        val arr = try { JSONArray(json) } catch (_: Exception) { JSONArray() }
        val list = (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Credential(
                o.getString("provider"), o.optString("key"), o.optBoolean("enabled", true),
                o.optString("baseUrl").ifEmpty { null }, o.optString("label").ifEmpty { null },
            )
        }
        credCache = list
        return list
    }

    fun saveCredentials(list: List<Credential>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().put("provider", it.providerId).put("key", it.apiKey).put("enabled", it.enabled)
                .put("baseUrl", it.baseUrl ?: "").put("label", it.label ?: ""))
        }
        putSecret("credenciales", arr.toString())
        credCache = list
    }

    fun upsertCredential(c: Credential) =
        saveCredentials(credentials().filter { it.providerId != c.providerId } + c)

    fun removeCredential(providerId: String) =
        saveCredentials(credentials().filter { it.providerId != providerId })

    override fun chain(): List<ChainEntry> {
        val arr = try { JSONArray(prefs.getString("cadena", "[]")) } catch (_: Exception) { JSONArray() }
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            ChainEntry(o.getString("provider"), o.getString("model"), o.optBoolean("enabled", true))
        }
    }

    fun saveChain(list: List<ChainEntry>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("provider", it.providerId).put("model", it.modelId).put("enabled", it.enabled)) }
        prefs.edit().putString("cadena", arr.toString()).apply()
    }

    /** Orden de "auto": por defecto, por capacidad de razonamiento (auto:smart). */
    override fun strategy(): RoutingStrategy =
        RoutingStrategy.byId(prefs.getString("estrategia", null)) ?: RoutingStrategy.DEFAULT
    fun setStrategy(s: RoutingStrategy) = prefs.edit().putString("estrategia", s.id).apply()

    override fun preferLocal(): Boolean = prefs.getBoolean("preferirLocal", false)
    fun setPreferLocal(v: Boolean) = prefs.edit().putBoolean("preferirLocal", v).apply()

    // ------------------------------------------------------------ imágenes (poses de avatares)
    /** URL de tu propio servidor local de imágenes (sd-server, LocalAI…); vacío = el motor del APK. */
    var imagesLocalUrl: String
        get() = prefs.getString("imagenesServidorLocal", "") ?: ""
        set(v) = prefs.edit().putString("imagenesServidorLocal", v).apply()
    /** Probar primero lo local para las poses (por defecto sí: no gasta cuota ni datos). */
    var imagesPreferLocal: Boolean
        get() = prefs.getBoolean("imagenesPreferirLocal", true)
        set(v) = prefs.edit().putBoolean("imagenesPreferirLocal", v).apply()

    /** "auto" puede usar el modelo local (si hay uno). */
    var localInAuto: Boolean
        get() = chain().none { it.providerId == ChainEntry.LOCAL && !it.enabled }
        set(v) {
            val rest = chain().filter { it.providerId != ChainEntry.LOCAL }
            saveChain(if (v) rest else rest + ChainEntry(ChainEntry.LOCAL, ChainEntry.LOCAL, false))
        }

    // ------------------------------------------------------------ modelo local
    var activeModelFile: String?
        get() = prefs.getString("modeloActivo", null)
        set(v) = prefs.edit().putString("modeloActivo", v).apply()

    var contextSize: Int
        get() = prefs.getInt("contexto", 4096)
        set(v) = prefs.edit().putInt("contexto", v).apply()

    var threads: Int
        get() = prefs.getInt("hilos", 0) // 0 = automático
        set(v) = prefs.edit().putInt("hilos", v).apply()

    /** Acelerador para los modelos .litertlm: "auto", "gpu", "npu" o "cpu". */
    var accelerator: String
        get() = prefs.getString("acelerador", "auto") ?: "auto"
        set(v) = prefs.edit().putString("acelerador", v).apply()

    /** Describir con IA las imágenes sin texto alternativo al archivar (modelo con visión). */
    var describeImages: Boolean
        get() = prefs.getBoolean("describirImagenes", true)
        set(v) = prefs.edit().putBoolean("describirImagenes", v).apply()

    // ------------------------------------------------------------ servidor API
    var apiPort: Int
        get() = prefs.getInt("puerto", ApiServer.DEFAULT_PORT)
        set(v) = prefs.edit().putInt("puerto", v).apply()

    var apiLan: Boolean
        get() = prefs.getBoolean("red", false)
        set(v) = prefs.edit().putBoolean("red", v).apply()

    var apiWanted: Boolean
        get() = prefs.getBoolean("apiActiva", false)
        set(v) = prefs.edit().putBoolean("apiActiva", v).apply()

    val apiToken: String
        get() = getSecret("token") ?: regenerateToken()

    fun regenerateToken(): String = ApiServer.newToken().also { putSecret("token", it) }

    // ------------------------------------------------------------ archivado
    /** Modelo de las funciones de lectura (resúmenes, preguntas): perfil preconfigurado "auto:lectura". */
    var readingModel: String
        get() = prefs.getString("modeloLectura", null)?.takeIf { it != "auto" } ?: "auto:${RoutingProfiles.READING}"
        set(v) = prefs.edit().putString("modeloLectura", v).apply()

    val summaryModel: String get() = readingModel
}
