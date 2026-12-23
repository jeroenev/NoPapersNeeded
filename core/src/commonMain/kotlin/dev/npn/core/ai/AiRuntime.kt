package dev.npn.core.ai

import dev.npn.core.secrets.SecretFailure
import dev.npn.core.secrets.SecretStoreException
import io.ktor.client.HttpClient
import kotlinx.serialization.json.JsonObject

/**
 * The endpoint client built from one [AiConfig]. Rebuilt only when the config changes (the facade
 * caches it), so the underlying HTTP client is reused across calls.
 *
 * @param ownedTransport the base Ktor client this runtime created for itself and must release in
 *  [close]; null when the caller supplied one through [build] and keeps ownership of it.
 */
internal class AiRuntime(
    val client: AiClient,
    private val ownedTransport: HttpClient? = null,
) : AutoCloseable {
    /** Ids of the models the configured endpoint offers, for the settings model picker. */
    suspend fun listModelIds(): List<String> = client.models().sorted()

    /**
     * Release the HTTP resources this runtime owns. Call once the runtime is no longer cached.
     *
     * [client] derives its Ktor client from the base transport ([AiHttp]), and a derived client does
     * not own the engine — so closing [client] alone would leak the engine of a transport we
     * created. A caller-supplied transport is the caller's to close.
     */
    override fun close() {
        client.close()
        ownedTransport?.close()
    }

    companion object {
        /**
         * Build the runtime for [config]. Every endpoint client the app makes comes from here: the
         * facade's cached one ([AiRuntimeCache]) and the short-lived ones of [AiSelfTest] and
         * [AiModelCatalog].
         *
         * [transport] is the base Ktor client every request to the endpoint goes through, and the
         * test seam: [AiHttp] works on a derived copy, so plugins installed on it (a test's recorder
         * or redirect) see every call the runtime makes, whichever provider it is for.
         *
         * A null [transport] means "a plain client, owned by the runtime": [newTransport] creates it
         * here and [close] releases it — or this does, when a provider factory throws (a malformed
         * base URL does), since no runtime then exists to release it. A supplied one stays the
         * caller's to close.
         */
        fun build(
            config: AiConfig,
            transport: HttpClient? = null,
            newTransport: () -> HttpClient = { HttpClient() },
        ): AiRuntime {
            if (config.apiKeyUnread) throw SecretStoreException(SecretFailure.UNAVAILABLE)
            val owned = if (transport == null) newTransport() else null
            val base = transport ?: checkNotNull(owned)
            val client =
                try {
                    AiProviderClients
                        .of(config.provider)
                        .client(config.apiKey, config.effectiveBaseUrl, config.model, base)
                } catch (failure: Throwable) {
                    owned?.close()
                    throw failure
                }
            return AiRuntime(client, ownedTransport = owned)
        }

        /**
         * Params for the one-shot AI-edit/suggestion prompts, from [AiConfig.reasoningEdit].
         * These run without tools, so every provider mapping is safe to apply.
         */
        fun suggestionParams(config: AiConfig): JsonObject =
            reasoningParams(config.provider, config.model, config.reasoningEdit, toolLoop = false)

        /**
         * Params for one page transcription ([AiFacadeImpl.ocrEngine]). Not [suggestionParams]:
         * reasoning buys nothing on a verbatim transcription, would be paid per page, and on
         * Anthropic takes most of `max_tokens`, truncating a dense page into a write-once sidecar.
         *
         * Only Anthropic gets an override (as little reasoning as the model allows, and a raised
         * `max_tokens`).
         * The others keep their endpoint defaults, because an explicit "no reasoning" label errors
         * on some models (see [reasoningParams]), and a page that cannot be read at all is worse
         * than an unwanted thought.
         */
        fun ocrParams(config: AiConfig): JsonObject = AiProviderClients.of(config.provider).ocrParams(config.model)

        /**
         * Params for the chat assistant, from [AiConfig.reasoningAssistant]. Chat runs a tool loop,
         * which restricts what can be applied (see [reasoningParams]).
         */
        fun chatParams(config: AiConfig): JsonObject =
            reasoningParams(config.provider, config.model, config.reasoningAssistant, toolLoop = true)

        /**
         * Map one user-facing [AiReasoningLevel] onto a provider's own request fields; none means
         * "no override". Each provider's mapping, and why, is its [ProviderClientFactory.reasoning]
         * (and, for [AiReasoningLevel.DEFAULT], its [ProviderClientFactory.defaults]) in [AiProviderClients].
         */
        internal fun reasoningParams(
            provider: AiProvider,
            model: String,
            level: AiReasoningLevel,
            toolLoop: Boolean,
        ): JsonObject =
            if (level == AiReasoningLevel.DEFAULT) {
                AiProviderClients.of(provider).defaults(model)
            } else {
                AiProviderClients.of(provider).reasoning(model, level, toolLoop)
            }
    }
}

/**
 * Fetches the model ids a configured endpoint offers, for the settings model picker. Stateless:
 * each call builds a short-lived client from [AiConfig] (provider + base URL + API key; the
 * configured model is irrelevant) and releases it afterwards. Errors (unreachable server, bad
 * key, gateways without a models endpoint) propagate to the caller, which surfaces them as a
 * settings-screen hint — manual model entry always remains available.
 */
object AiModelCatalog {
    suspend fun listModels(config: AiConfig): List<String> = AiRuntime.build(config).use { it.listModelIds() }
}
