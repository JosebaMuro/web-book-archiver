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
data class CatalogModel(
    val id: String,
    val name: String,
    /** 1 = más capaz. Se usa para ordenar la cadena "auto" por defecto. */
    val rank: Int,
    val contextWindow: Int = 131072,
)

data class ProviderInfo(
    val id: String,
    val name: String,
    val baseUrl: String,
    /** Dónde conseguir la clave gratuita. */
    val keysUrl: String,
    val models: List<CatalogModel>,
    val note: String = "",
)

object Providers {
    val ALL: List<ProviderInfo> = listOf(
        ProviderInfo(
            "google", "Google AI Studio (Gemini)", "https://generativelanguage.googleapis.com/v1beta/openai",
            "https://aistudio.google.com/apikey",
            listOf(
                CatalogModel("gemini-2.5-pro", "Gemini 2.5 Pro", 1, 1048576),
                CatalogModel("gemini-2.5-flash", "Gemini 2.5 Flash", 4, 1048576),
                CatalogModel("gemini-2.5-flash-lite", "Gemini 2.5 Flash-Lite", 8, 1048576),
            ),
        ),
        ProviderInfo(
            "groq", "Groq", "https://api.groq.com/openai/v1", "https://console.groq.com/keys",
            listOf(
                CatalogModel("llama-3.3-70b-versatile", "Llama 3.3 70B", 9),
                CatalogModel("meta-llama/llama-4-scout-17b-16e-instruct", "Llama 4 Scout", 10),
            ),
        ),
        ProviderInfo(
            "cerebras", "Cerebras", "https://api.cerebras.ai/v1", "https://cloud.cerebras.ai/",
            listOf(
                CatalogModel("gpt-oss-120b", "GPT-OSS 120B", 3),
                CatalogModel("qwen-3-235b-a22b-instruct-2507", "Qwen3 235B", 3),
                CatalogModel("llama-3.3-70b", "Llama 3.3 70B", 9),
            ),
        ),
        ProviderInfo(
            "openrouter", "OpenRouter (modelos :free)", "https://openrouter.ai/api/v1", "https://openrouter.ai/keys",
            listOf(
                CatalogModel("deepseek/deepseek-chat-v3.1:free", "DeepSeek V3.1 (free)", 2),
                CatalogModel("qwen/qwen3-coder:free", "Qwen3 Coder (free)", 3, 262144),
                CatalogModel("z-ai/glm-4.5-air:free", "GLM-4.5 Air (free)", 4),
            ),
        ),
        ProviderInfo(
            "mistral", "Mistral (plan Experiment)", "https://api.mistral.ai/v1", "https://console.mistral.ai/api-keys",
            listOf(
                CatalogModel("mistral-large-latest", "Mistral Large", 7),
                CatalogModel("mistral-small-latest", "Mistral Small", 10, 32000),
            ),
        ),
        ProviderInfo(
            "github", "GitHub Models", "https://models.github.ai/inference", "https://github.com/settings/tokens",
            listOf(
                CatalogModel("openai/gpt-4.1", "GPT-4.1 (GitHub)", 5, 128000),
                CatalogModel("openai/gpt-4.1-mini", "GPT-4.1 mini (GitHub)", 8, 128000),
            ),
            note = "La clave es un token de GitHub con permiso «models:read».",
        ),
        ProviderInfo(
            "sambanova", "SambaNova", "https://api.sambanova.ai/v1", "https://cloud.sambanova.ai/apis",
            listOf(CatalogModel("Meta-Llama-3.3-70B-Instruct", "Llama 3.3 70B (SambaNova)", 6, 8192)),
        ),
        ProviderInfo(
            "nvidia", "NVIDIA NIM", "https://integrate.api.nvidia.com/v1", "https://build.nvidia.com/",
            listOf(CatalogModel("meta/llama-3.3-70b-instruct", "Llama 3.3 70B (NVIDIA)", 11)),
            note = "Funciona con créditos de prueba, no con un plan mensual.",
        ),
        ProviderInfo(
            "cohere", "Cohere (clave de prueba)", "https://api.cohere.ai/compatibility/v1", "https://dashboard.cohere.com/api-keys",
            listOf(CatalogModel("command-a-03-2025", "Command A", 12, 256000)),
        ),
        ProviderInfo(
            "huggingface", "Hugging Face (Inference Providers)", "https://router.huggingface.co/v1", "https://huggingface.co/settings/tokens",
            listOf(CatalogModel("meta-llama/Llama-3.3-70B-Instruct", "Llama 3.3 70B (HF)", 14)),
        ),
        ProviderInfo(
            "zhipu", "Z.ai (GLM)", "https://api.z.ai/api/paas/v4", "https://z.ai/manage-apikey/apikey-list",
            listOf(CatalogModel("glm-4.5-flash", "GLM-4.5 Flash", 5)),
        ),
        ProviderInfo(
            "moonshot", "Moonshot (Kimi)", "https://api.moonshot.ai/v1", "https://platform.moonshot.ai/console/api-keys",
            listOf(CatalogModel("kimi-latest", "Kimi Latest", 4, 200000)),
        ),
    )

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
