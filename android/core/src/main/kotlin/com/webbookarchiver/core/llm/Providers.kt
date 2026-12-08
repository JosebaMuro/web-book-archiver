package com.webbookarchiver.core.llm

/**
 * Catálogo de proveedores con plan gratuito y API compatible con OpenAI.
 *
 * Basado en el catálogo de FreeLLMAPI (https://github.com/tashfeenahmed/freellmapi,
 * licencia MIT, © Tashfeen Ahmed), reducido a los proveedores principales. Los
 * modelos de cada proveedor son sugerencias: la lista real se puede consultar en
 * directo desde la app (GET /models del proveedor), porque los planes gratuitos
 * cambian a menudo.
 */
/** Nivel de capacidad entre proveedores (como el "size_label" de FreeLLMAPI). */
enum class Tier(val value: Int) { FRONTIER(4), LARGE(3), MEDIUM(2), SMALL(1) }

data class CatalogModel(
    val id: String,
    val name: String,
    /** 1 = más capaz dentro de su nivel (el "intelligence_rank" de FreeLLMAPI). */
    val rank: Int,
    val contextWindow: Int = 131072,
    val tier: Tier = Tier.MEDIUM,
    /** 1 = más rápido … 11 = más lento (el "speed_rank" de FreeLLMAPI). */
    val speedRank: Int = 6,
    /** Modelo que razona antes de responder (cadena de pensamiento). */
    val thinking: Boolean = false,
)

data class ProviderInfo(
    val id: String,
    val name: String,
    val baseUrl: String,
    /** Dónde conseguir la clave gratuita. */
    val keysUrl: String,
    val models: List<CatalogModel>,
    val note: String = "",
    /** La URL base la pone el usuario (p. ej. su propio servidor FreeLLMAPI). */
    val userBaseUrl: Boolean = false,
)

object Providers {
    const val FREELLMAPI = "freellmapi"

    val ALL: List<ProviderInfo> = listOf(
        ProviderInfo(
            FREELLMAPI, "FreeLLMAPI (tu servidor)", "http://192.168.1.2:3001/v1",
            "https://github.com/tashfeenahmed/freellmapi",
            listOf(
                // El servidor elige entre sus ~90 proveedores el mejor modelo para razonar.
                CatalogModel("auto:smart", "FreeLLMAPI · razonamiento", 1, 131072, Tier.FRONTIER, 6, thinking = true),
            ),
            note = "Si ya tienes FreeLLMAPI instalado en un ordenador o servidor, pon su URL (http://IP:3001/v1) " +
                "y su clave unificada: será la API principal y la app la usará antes que nada.",
            userBaseUrl = true,
        ),
        ProviderInfo(
            "google", "Google AI Studio (Gemini)", "https://generativelanguage.googleapis.com/v1beta/openai",
            "https://aistudio.google.com/apikey",
            listOf(
                CatalogModel("gemini-2.5-pro", "Gemini 2.5 Pro", 1, 1048576, Tier.FRONTIER, 8, thinking = true),
                CatalogModel("gemini-2.5-flash", "Gemini 2.5 Flash", 4, 1048576, Tier.LARGE, 5, thinking = true),
                CatalogModel("gemini-2.5-flash-lite", "Gemini 2.5 Flash-Lite", 8, 1048576, Tier.MEDIUM, 3),
            ),
        ),
        ProviderInfo(
            "github", "GitHub Models", "https://models.github.ai/inference", "https://github.com/settings/tokens",
            listOf(
                CatalogModel("openai/gpt-5", "GPT-5 (GitHub)", 1, 128000, Tier.FRONTIER, 7, thinking = true),
                CatalogModel("openai/gpt-4.1", "GPT-4.1 (GitHub)", 5, 128000, Tier.LARGE, 6),
            ),
            note = "La clave es un token de GitHub con permiso «models:read». Cuota diaria pequeña.",
        ),
        ProviderInfo(
            "openrouter", "OpenRouter (modelos :free)", "https://openrouter.ai/api/v1", "https://openrouter.ai/keys",
            listOf(
                CatalogModel("deepseek/deepseek-chat-v3.1:free", "DeepSeek V3.1 (free)", 2, 131072, Tier.FRONTIER, 10, thinking = true),
                CatalogModel("moonshotai/kimi-k2:free", "Kimi K2 (free)", 2, 131072, Tier.FRONTIER, 9),
                CatalogModel("z-ai/glm-4.5-air:free", "GLM-4.5 Air (free)", 4, 131072, Tier.LARGE, 9, thinking = true),
            ),
        ),
        ProviderInfo(
            "cerebras", "Cerebras", "https://api.cerebras.ai/v1", "https://cloud.cerebras.ai/",
            listOf(
                CatalogModel("gpt-oss-120b", "GPT-OSS 120B", 3, 131072, Tier.LARGE, 1, thinking = true),
                CatalogModel("qwen-3-235b-a22b-instruct-2507", "Qwen3 235B", 3, 131072, Tier.LARGE, 1),
                CatalogModel("llama-3.3-70b", "Llama 3.3 70B", 9, 131072, Tier.MEDIUM, 1),
            ),
        ),
        ProviderInfo(
            "mistral", "Mistral (plan Experiment)", "https://api.mistral.ai/v1", "https://console.mistral.ai/api-keys",
            listOf(
                CatalogModel("magistral-medium-latest", "Magistral Medium", 4, 40000, Tier.LARGE, 8, thinking = true),
                CatalogModel("mistral-large-latest", "Mistral Large", 7, 131072, Tier.LARGE, 8),
                CatalogModel("mistral-small-latest", "Mistral Small", 10, 32000, Tier.MEDIUM, 5),
            ),
        ),
        ProviderInfo(
            "zhipu", "Z.ai (GLM)", "https://api.z.ai/api/paas/v4", "https://z.ai/manage-apikey/apikey-list",
            listOf(CatalogModel("glm-4.5-flash", "GLM-4.5 Flash", 5, 131072, Tier.LARGE, 4, thinking = true)),
        ),
        ProviderInfo(
            "moonshot", "Moonshot (Kimi)", "https://api.moonshot.ai/v1", "https://platform.moonshot.ai/console/api-keys",
            listOf(CatalogModel("kimi-latest", "Kimi Latest", 4, 200000, Tier.LARGE, 8)),
        ),
        ProviderInfo(
            "groq", "Groq", "https://api.groq.com/openai/v1", "https://console.groq.com/keys",
            listOf(
                CatalogModel("openai/gpt-oss-120b", "GPT-OSS 120B (Groq)", 3, 131072, Tier.LARGE, 2, thinking = true),
                CatalogModel("llama-3.3-70b-versatile", "Llama 3.3 70B", 9, 131072, Tier.MEDIUM, 2),
                CatalogModel("meta-llama/llama-4-scout-17b-16e-instruct", "Llama 4 Scout", 10, 131072, Tier.MEDIUM, 2),
            ),
        ),
        ProviderInfo(
            "sambanova", "SambaNova", "https://api.sambanova.ai/v1", "https://cloud.sambanova.ai/apis",
            listOf(CatalogModel("Meta-Llama-3.3-70B-Instruct", "Llama 3.3 70B (SambaNova)", 6, 8192, Tier.LARGE, 9)),
        ),
        ProviderInfo(
            "nvidia", "NVIDIA NIM", "https://integrate.api.nvidia.com/v1", "https://build.nvidia.com/",
            listOf(CatalogModel("meta/llama-3.3-70b-instruct", "Llama 3.3 70B (NVIDIA)", 11, 131072, Tier.LARGE, 6)),
            note = "Funciona con créditos de prueba, no con un plan mensual.",
        ),
        ProviderInfo(
            "cohere", "Cohere (clave de prueba)", "https://api.cohere.ai/compatibility/v1", "https://dashboard.cohere.com/api-keys",
            listOf(CatalogModel("command-a-03-2025", "Command A", 12, 256000, Tier.LARGE, 11)),
        ),
        ProviderInfo(
            "huggingface", "Hugging Face (Inference Providers)", "https://router.huggingface.co/v1", "https://huggingface.co/settings/tokens",
            listOf(CatalogModel("meta-llama/Llama-3.3-70B-Instruct", "Llama 3.3 70B (HF)", 14, 131072, Tier.MEDIUM, 11)),
        ),
    )

    fun model(providerId: String, modelId: String): CatalogModel? =
        byId(providerId)?.models?.firstOrNull { it.id == modelId }

    fun byId(id: String): ProviderInfo? = ALL.firstOrNull { it.id == id }
}

/** Clave de un proveedor del catálogo o de un servicio propio compatible con OpenAI. */
data class Credential(
    /** id del catálogo, o "custom:<nombre>" para servicios añadidos a mano. */
    val providerId: String,
    val apiKey: String,
    val enabled: Boolean = true,
    /** Solo para servicios propios. */
    val baseUrl: String? = null,
    val label: String? = null,
)

/** Una entrada de la cadena de modelos que recorre "auto". */
data class ChainEntry(val providerId: String, val modelId: String, val enabled: Boolean = true) {
    /** Nombre público del modelo en la API: "proveedor/modelo" o "local". */
    val publicId: String get() = if (providerId == LOCAL) LOCAL else "$providerId/$modelId"

    companion object {
        const val LOCAL = "local"
    }
}
