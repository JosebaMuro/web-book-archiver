package com.webbookarchiver.core.llm

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Configuración que el enrutador lee en cada petición (la app la guarda cifrada). */
interface RouterConfig {
    fun credentials(): List<Credential>
    /** Orden de la cadena "auto". Si está vacía se construye por defecto. */
    fun chain(): List<ChainEntry>
    /** true: el modelo local va primero en "auto"; false: va al final, como reserva. */
    fun preferLocal(): Boolean
}

/** Proveedor del modelo local (la app lo carga/descarga bajo demanda). */
interface LocalModelProvider {
    /** Nombre del modelo local disponible, o null si no hay ninguno descargado. */
    fun availableModelName(): String?
    fun chat(request: ChatRequest, sink: TokenSink?): ChatResult
}

/** Estadísticas de uso por proveedor (en memoria, como el panel de FreeLLMAPI). */
class UsageStats {
    class Counter {
        val requests = AtomicLong()
        val errors = AtomicLong()
        val promptTokens = AtomicLong()
        val completionTokens = AtomicLong()
        @Volatile var lastError: String? = null
    }

    val byProvider = ConcurrentHashMap<String, Counter>()
    fun of(p: String): Counter = byProvider.getOrPut(p) { Counter() }
}

/** No se pudo atender la petición con ningún modelo de la cadena. */
class NoRouteException(message: String, val attempts: List<String>) : Exception(message)

/**
 * Enrutador al estilo de FreeLLMAPI: una sola API compatible con OpenAI que
 * reparte las peticiones entre los planes gratuitos de varios proveedores y el
 * modelo local, y salta al siguiente cuando uno falla o agota su cuota.
 *
 * Nombres de modelo admitidos: "auto" (recorre la cadena), "local",
 * "<proveedor>/<modelo>" (p. ej. "groq/llama-3.3-70b-versatile") o el nombre
 * exacto de un modelo de la cadena.
 */
class Router(
    private val config: RouterConfig,
    private val local: LocalModelProvider?,
    private val client: OpenAiClient = OpenAiClient(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    val usage = UsageStats()

    /** Hasta cuándo (ms) está en pausa cada "proveedor/modelo" tras un 429 o un error. */
    private val cooldown = ConcurrentHashMap<String, Long>()
    /** Claves rechazadas (401/403): no se vuelven a usar hasta cambiar la configuración. */
    private val badKeys = ConcurrentHashMap.newKeySet<String>()

    fun resetFailures() {
        cooldown.clear()
        badKeys.clear()
    }

    private fun credentialFor(providerId: String): Credential? =
        config.credentials().firstOrNull {
            it.providerId == providerId && it.enabled && it.apiKey !in badKeys &&
                // Los servicios propios (p. ej. Ollama en la red local) pueden no pedir clave.
                (it.apiKey.isNotBlank() || providerId.startsWith("custom:"))
        }

    private fun baseUrlFor(providerId: String): String? =
        if (providerId.startsWith("custom:")) config.credentials().firstOrNull { it.providerId == providerId }?.baseUrl
        else Providers.byId(providerId)?.baseUrl

    private fun labelFor(providerId: String): String =
        Providers.byId(providerId)?.name
            ?: config.credentials().firstOrNull { it.providerId == providerId }?.label
            ?: providerId

    /** Cadena por defecto: modelos del catálogo con clave, del más capaz al menos. */
    fun defaultChain(): List<ChainEntry> {
        val withKeys = config.credentials().filter { it.enabled && it.apiKey.isNotBlank() }.map { it.providerId }.toSet()
        val catalog = Providers.ALL.filter { it.id in withKeys }
            .flatMap { p -> p.models.map { m -> Triple(p.id, m.id, m.rank) } }
            .sortedBy { it.third }
            .map { ChainEntry(it.first, it.second) }
        val custom = config.credentials().filter { it.providerId.startsWith("custom:") && it.enabled }
            .mapNotNull { c -> c.label?.substringAfter('|', "")?.takeIf { it.isNotEmpty() }?.let { ChainEntry(c.providerId, it) } }
        return catalog + custom
    }

    /** Cadena efectiva (con el modelo local en su sitio) para "auto". */
    fun effectiveChain(): List<ChainEntry> {
        val base = config.chain().ifEmpty { defaultChain() }.filter { it.enabled && it.providerId != ChainEntry.LOCAL }
        val localEntry = if (local?.availableModelName() != null) listOf(ChainEntry(ChainEntry.LOCAL, ChainEntry.LOCAL)) else emptyList()
        val disabledLocal = config.chain().any { it.providerId == ChainEntry.LOCAL && !it.enabled }
        if (disabledLocal) return base
        return if (config.preferLocal()) localEntry + base else base + localEntry
    }

    /** Modelos que se anuncian en /v1/models. */
    fun listModels(): List<Pair<String, String>> {
        val out = mutableListOf("auto" to "freellmapi-router")
        local?.availableModelName()?.let { out += ChainEntry.LOCAL to "local:$it" }
        effectiveChain().filter { it.providerId != ChainEntry.LOCAL }.forEach { out += it.publicId to it.providerId }
        return out.distinctBy { it.first }
    }

    private fun candidatesFor(model: String): List<ChainEntry> {
        val m = model.trim()
        if (m.isEmpty() || m == "auto" || m == "freellmapi" || m.startsWith("auto:")) return effectiveChain()
        if (m == ChainEntry.LOCAL || m.startsWith("local:")) return listOf(ChainEntry(ChainEntry.LOCAL, ChainEntry.LOCAL))
        val chain = effectiveChain()
        chain.firstOrNull { it.publicId == m }?.let { return listOf(it) }
        val slash = m.indexOf('/')
        if (slash > 0) {
            val provider = m.substring(0, slash)
            if (Providers.byId(provider) != null || provider.startsWith("custom:")) {
                return listOf(ChainEntry(provider, m.substring(slash + 1)))
            }
        }
        // Nombre "pelado" (p. ej. "gemini-2.5-flash"): primer proveedor de la cadena que lo tenga.
        chain.filter { it.modelId == m }.takeIf { it.isNotEmpty() }?.let { return it }
        return effectiveChain() // desconocido: se trata como "auto"
    }

    /**
     * Atiende la petición. Con [sink] la respuesta llega en streaming; si un
     * proveedor falla ANTES de enviar texto se prueba el siguiente; si falla a
     * mitad, se devuelve el error (no se puede deshacer lo ya enviado).
     */
    fun chat(request: ChatRequest, sink: TokenSink? = null): ChatResult {
        val candidates = candidatesFor(request.model)
        if (candidates.isEmpty()) {
            throw NoRouteException(
                "No hay modelos disponibles: descarga un modelo local o añade una clave de algún proveedor.",
                emptyList(),
            )
        }
        val attempts = mutableListOf<String>()
        val now = clock()
        // Los que están en pausa se dejan para el final (mejor reintentar que fallar).
        val ordered = candidates.sortedBy { if ((cooldown[it.publicId] ?: 0L) > now) 1 else 0 }
        for (entry in ordered) {
            var started = false
            val wrapped = sink?.let { s -> TokenSink { t -> started = true; s.onToken(t) } }
            try {
                val result = if (entry.providerId == ChainEntry.LOCAL) {
                    val l = local ?: throw ProviderException("local", 0, "sin modelo local")
                    if (l.availableModelName() == null) throw ProviderException("local", 0, "no hay modelo local descargado")
                    l.chat(request, wrapped)
                } else {
                    val cred = credentialFor(entry.providerId)
                        ?: throw ProviderException(labelFor(entry.providerId), 0, "sin clave configurada")
                    val base = baseUrlFor(entry.providerId)
                        ?: throw ProviderException(entry.providerId, 0, "proveedor desconocido")
                    val extra = if (entry.providerId == "openrouter") {
                        mapOf("HTTP-Referer" to "https://github.com/web-book-archiver", "X-Title" to "Web Book Archiver")
                    } else emptyMap()
                    client.chat(labelFor(entry.providerId), base, cred.apiKey, entry.modelId, request, wrapped, extra)
                }
                val c = usage.of(entry.providerId)
                c.requests.incrementAndGet()
                c.promptTokens.addAndGet(result.promptTokens.toLong())
                c.completionTokens.addAndGet(result.completionTokens.toLong())
                cooldown.remove(entry.publicId)
                val publicModel = if (entry.providerId == ChainEntry.LOCAL) "local:${result.model}" else entry.publicId
                return result.copy(provider = entry.providerId, model = publicModel)
            } catch (e: Exception) {
                val c = usage.of(entry.providerId)
                c.errors.incrementAndGet()
                c.lastError = e.message
                attempts += "${entry.publicId}: ${e.message}"
                if (e is ProviderException) {
                    when {
                        e.status == 401 || e.status == 403 ->
                            credentialFor(entry.providerId)?.takeIf { it.apiKey.isNotBlank() }?.let { badKeys += it.apiKey }
                        e.status == 429 -> cooldown[entry.publicId] = clock() + 1000L * (e.retryAfterSeconds ?: 60L).coerceIn(5, 3600)
                        e.status >= 500 || e.status == 0 -> cooldown[entry.publicId] = clock() + 15_000L
                        else -> {}
                    }
                }
                if (started) throw e // ya se envió texto al cliente: no se puede cambiar de proveedor
            }
        }
        throw NoRouteException("Todos los modelos han fallado:\n" + attempts.joinToString("\n"), attempts)
    }
}
