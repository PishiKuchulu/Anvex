package com.anvex.core.android.runtime.pi

import com.anvex.core.ai.ProviderRuntimeConfig
import com.anvex.core.model.ProviderKind
import com.anvex.core.model.ThinkingLevel
import org.json.JSONArray
import org.json.JSONObject

/**
 * Maps an Anvex provider onto a Pi `models.json` provider entry.
 *
 * The API key is NEVER placed in the JSON: the entry references
 * `$ANVEX_PI_API_KEY` and the driver receives the key over the local
 * control socket, keeping it in the :node process's memory only.
 *
 * Supported wire families (Pi api ids):
 *  - OpenAI-compatible (OpenAI, Custom OpenAI, OpenRouter, DeepSeek,
 *    Mistral, Groq, OpenCode Zen, OpenCode Free) -> "openai-completions"
 *  - Anthropic / Custom Anthropic / Z.ai Account -> "anthropic-messages"
 *  - Gemini -> "google-generative-ai"
 * Everything else (legacy local servers, retired kinds)
 * returns null — the Pi engine reports the provider as unsupported
 * instead of guessing a protocol.
 */
object PiProviderMapping {

    const val API_KEY_ENV = "ANVEX_PI_API_KEY"
    const val DEFAULT_MAX_TOKENS = 16_384

    private val REASONING_MODEL_MARKERS = listOf(
        "o1", "o3", "o4", "r1", "reasoner", "thinking",
        "claude-3-7", "claude-sonnet-4", "claude-opus-4", "claude-4",
        "gemini-2.5", "gemini-3", "qwq", "qwen3", "glm-4.7", "glm-5",
    )

    data class PiProvider(
        val providerName: String,
        val modelId: String,
        val modelsJson: JSONObject,
    )

    fun apiFor(kind: ProviderKind): String? = when (kind) {
        ProviderKind.OPENAI, ProviderKind.CUSTOM_OPENAI, ProviderKind.OPENROUTER,
        ProviderKind.DEEPSEEK, ProviderKind.MISTRAL, ProviderKind.GROQ,
        ProviderKind.OPENCODE_ZEN, ProviderKind.OPENCODE_FREE,
        -> "openai-completions"
        ProviderKind.ANTHROPIC, ProviderKind.CUSTOM_ANTHROPIC, ProviderKind.ZAI_ACCOUNT,
        -> "anthropic-messages"
        ProviderKind.GEMINI -> "google-generative-ai"
        else -> null
    }

    fun supportsReasoning(modelId: String, kind: ProviderKind, thinkingLevel: ThinkingLevel): Boolean {
        if (thinkingLevel != ThinkingLevel.NORMAL) return true
        val lower = modelId.lowercase()
        return REASONING_MODEL_MARKERS.any { lower.contains(it) }
    }

    /** Stable Pi provider name derived from the Anvex provider id. */
    fun providerName(providerId: String): String =
        "anvex-" + providerId.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifBlank { "default" }

    fun forRuntime(
        runtime: ProviderRuntimeConfig,
        thinkingLevel: ThinkingLevel = ThinkingLevel.NORMAL,
    ): PiProvider? {
        val config = runtime.config
        val api = apiFor(config.kind) ?: return null
        if (config.model.isBlank()) return null
        val name = providerName(config.id)
        val model = JSONObject()
            .put("id", config.model)
            .put("name", config.model)
            .put("reasoning", supportsReasoning(config.model, config.kind, thinkingLevel))
            .put("input", JSONArray(listOf("text", "image")))
            .put(
                "cost",
                JSONObject()
                    .put("input", config.inputPricePerMillion ?: 0.0)
                    .put("output", config.outputPricePerMillion ?: 0.0)
                    .put("cacheRead", 0)
                    .put("cacheWrite", 0),
            )
            .put("contextWindow", 128_000)
            .put("maxTokens", config.maxTokens ?: DEFAULT_MAX_TOKENS)
        val provider = JSONObject()
            .put("baseUrl", config.baseUrl)
            .put("api", api)
            .put("apiKey", "\$$API_KEY_ENV")
            .put("models", JSONArray(listOf(model)))
        if (config.extraHeaders.isNotEmpty()) {
            provider.put("headers", JSONObject(config.extraHeaders))
        }
        val root = JSONObject().put("providers", JSONObject().put(name, provider))
        return PiProvider(providerName = name, modelId = config.model, modelsJson = root)
    }
}
