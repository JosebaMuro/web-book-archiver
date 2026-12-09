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
    /** Cómo se ordena "auto". Por defecto, por capacidad de razonamiento. */
    fun strategy(): RoutingStrategy = RoutingStrategy.DEFAULT
}

/** Proveedor del modelo local (la app lo carga/descarga bajo demanda). */
interface LocalModelProvider {
    /** Nombre del modelo local disponible, o null si no hay ninguno descargado. */
    fun availableModelName(): String?
    fun chat(request: ChatRequest, sink: TokenSink?): ChatResult
    /** true si el modelo local entiende imágenes (Gemma 4 con LiteRT-LM). */
    fun supportsVision(): Boolean = false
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
    /** Éxitos y fallos por "proveedor/modelo" (fiabilidad para ordenar la cadena). */
    private val outcomes = ConcurrentHashMap<String, LongArray>()

    private fun record(publicId: String, ok: Boolean) {
        val a = outcomes.getOrPut(publicId) { LongArray(2) }
        synchronized(a) { if (ok) a[0]++ else a[1]++ }
    }

    private fun stats(publicId: String): Pair<Long, Long> =
        outcomes[publicId]?.let { a -> synchronized(a) { a[0] to a[1] } } ?: (0L to 0L)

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

    private fun baseUrlFor(providerId: String): String? {
        val cred = config.credentials().firstOrNull { it.providerId == providerId }
        if (providerId.startsWith("custom:")) return cred?.baseUrl
        val p = Providers.byId(providerId) ?: return null
        // Proveedores cuya URL pone el usuario (su propio servidor FreeLLMAPI).
        return if (p.userBaseUrl) cred?.baseUrl?.takeIf { it.isNotBlank() } ?: p.baseUrl else p.baseUrl
    }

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

    private fun scored(e: ChainEntry): ScoredEntry {
        val m = Providers.model(e.providerId, e.modelId)
        // Servicios propios o modelos fuera del catálogo: nivel intermedio, "sin opinión" (como FreeLLMAPI).
        return if (m != null) ScoredEntry(e, m.tier, m.rank, m.speedRank, m.thinking, m.contextWindow)
        else ScoredEntry(e, Tier.LARGE, 10, 6, false, 131072)
    }

    /**
     * Cadena efectiva (con el modelo local en su sitio) para "auto", ordenada según
     * [strategy]. [minContext] manda al final los modelos con poco contexto.
     */
    fun effectiveChain(strategy: RoutingStrategy = config.strategy(), minContext: Int = 0): List<ChainEntry> {
        val raw = config.chain().ifEmpty { defaultChain() }.filter { it.enabled && it.providerId != ChainEntry.LOCAL }
        val base = Scoring.order(raw.map { scored(it) }, strategy, minContext, ::stats)
        val localEntry = if (local?.availableModelName() != null) listOf(ChainEntry(ChainEntry.LOCAL, ChainEntry.LOCAL)) else emptyList()
        val disabledLocal = config.chain().any { it.providerId == ChainEntry.LOCAL && !it.enabled }
        if (disabledLocal) return base
        return if (config.preferLocal()) localEntry + base else base + localEntry
    }

    /** Modelos que se anuncian en /v1/models. */
    fun listModels(): List<Pair<String, String>> {
        val out = mutableListOf("auto" to "freellmapi-router")
        RoutingStrategy.entries.filter { it != RoutingStrategy.PRIORITY }.forEach { out += "auto:${it.id}" to "freellmapi-router" }
        RoutingProfiles.ALL.forEach { out += "auto:${it.id}" to "freellmapi-router" }
        local?.availableModelName()?.let { out += ChainEntry.LOCAL to "local:$it" }
        effectiveChain().filter { it.providerId != ChainEntry.LOCAL }.forEach { out += it.publicId to it.providerId }
        return out.distinctBy { it.first }
    }

    /**
     * Modelos que se probarán, en orden, para el nombre de modelo pedido.
     * "auto:<estrategia>" o "auto:<perfil>"; un perfil desconocido es un error (como en FreeLLMAPI).
     */
    fun candidatesFor(model: String): List<ChainEntry> {
        val m = model.trim()
        if (m.isEmpty() || m.equals("auto", true) || m.equals("freellmapi", true)) return effectiveChain()
        if (m.startsWith("auto:", ignoreCase = true)) {
            val name = m.substring(5)
            RoutingStrategy.fromAlias(name)?.let { return effectiveChain(it) }
            RoutingProfiles.byId(name)?.let { return effectiveChain(it.strategy, it.minContext) }
            throw IllegalArgumentException("estrategia o perfil desconocido: $name (usa auto:smart, auto:fast, auto:reliable, auto:balanced o auto:lectura)")
        }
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
        // Con imágenes, primero el modelo local si tiene visión (la nube solo recibe el texto).
        val visionFirst = request.hasImages && local?.supportsVision() == true
        val ordered = candidates.sortedWith(
            compareBy<ChainEntry>({ if (visionFirst && it.providerId != ChainEntry.LOCAL) 1 else 0 })
                .thenBy { if ((cooldown[it.publicId] ?: 0L) > now) 1 else 0 },
        )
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
                record(entry.publicId, true)
                val publicModel = if (entry.providerId == ChainEntry.LOCAL) "local:${result.model}" else entry.publicId
                return result.copy(provider = entry.providerId, model = publicModel)
            } catch (e: Exception) {
                val c = usage.of(entry.providerId)
                c.errors.incrementAndGet()
                c.lastError = e.message
                attempts += "${entry.publicId}: ${e.message}"
                if (!(e is ProviderException && e.status == 0 && e.message?.contains("sin clave") == true)) record(entry.publicId, false)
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
