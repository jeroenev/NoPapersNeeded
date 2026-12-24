package dev.npn.core.ai

import io.ktor.client.HttpClient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Everything that differs by [AiProvider]: which wire format its endpoint speaks and how it is
 * reached, and how a call to it is shaped. The params are request fields ([AiRequest.params]).
 *
 * @param client builds the client for an endpoint. It is handed the API key and the base URL
 *  [AiConfig.effectiveBaseUrl] resolved, never the raw setting, so a provider without an editable
 *  URL always talks to its [AiProvider.defaultBaseUrl]; and the base Ktor client its requests go
 *  through, which stays its caller's to close.
 * @param reasoning the params for one [AiReasoningLevel] other than [AiReasoningLevel.DEFAULT] on a
 *  model, in a tool loop or not (see [AiRuntime.reasoningParams]).
 * @param defaults the params for [AiReasoningLevel.DEFAULT] on a model.
 * @param ocrParams the params of one page transcription on a model (see [AiRuntime.ocrParams]).
 */
internal class ProviderClientFactory(
    val reasoning: (model: String, level: AiReasoningLevel, toolLoop: Boolean) -> JsonObject =
        { _, _, _ -> AiRequest.NO_PARAMS },
    val defaults: (model: String) -> JsonObject = { AiRequest.NO_PARAMS },
    val ocrParams: (model: String) -> JsonObject = { AiRequest.NO_PARAMS },
    val client: (apiKey: String, baseUrl: String, model: String, base: HttpClient) -> AiClient,
)

/** The [ProviderClientFactory] of every [AiProvider], the one place a provider's behaviour is told. */
internal object AiProviderClients {
    fun of(provider: AiProvider): ProviderClientFactory =
        when (provider) {
            AiProvider.OPENAI, AiProvider.CUSTOM -> openAi
            AiProvider.OPENCODE_GO -> openCodeGo
            AiProvider.ANTHROPIC -> anthropic
            AiProvider.GOOGLE -> google
            AiProvider.MISTRAL -> mistral
            AiProvider.DEEPSEEK -> deepSeek
            AiProvider.OPENROUTER -> openRouter
            AiProvider.OLLAMA -> ollama
        }

    /**
     * Thinking-token budgets for providers configured through a budget rather than an effort label
     * (Google, and Claude models from before adaptive thinking). Anthropic requires at least 1024.
     */
    private const val THINKING_BUDGET_LOW = 2_048
    private const val THINKING_BUDGET_MEDIUM = 8_192
    private const val THINKING_BUDGET_HIGH = 16_384

    /**
     * On a budget-thinking Claude model `max_tokens` must exceed the thinking budget, so thinking
     * calls raise it to budget + this answer headroom.
     */
    private const val ANTHROPIC_ANSWER_HEADROOM = 4_096

    /**
     * Output budget for one page transcription on a budget-thinking Claude model, where thinking is
     * off: comfortably more than a scanned page holds, and within the 4096 the Claude 3 models accept.
     */
    private const val BUDGET_CLAUDE_OCR_MAX_TOKENS = 4_096

    /**
     * `max_tokens` for every call to a current Claude model. Their thinking counts toward it, and on
     * the newest it cannot be turned off, so [AnthropicClient]'s default would cut a dense page or a
     * long answer short. Output is billed as produced, not as reserved.
     */
    private const val ADAPTIVE_CLAUDE_MAX_TOKENS = 16_000

    /**
     * [AiProvider.OPENAI] serves both of OpenAI's APIs, and [AiProvider.CUSTOM] servers implement
     * chat/completions while often naming a model `gpt-...`: both stay on chat/completions. Not
     * every model takes the level, which [ReasoningFallbackClient] deals with.
     */
    private val openAi =
        ProviderClientFactory(
            reasoning = { _, level, _ -> buildJsonObject { put("reasoning_effort", level.toEffort()) } },
        ) { apiKey, baseUrl, model, base ->
            val http = AiHttp(base, normalizeBaseUrl(baseUrl), bearer(apiKey.ifBlank { NO_KEY }))
            ReasoningFallbackClient(chatCompletions(http, model))
        }

    /**
     * The OpenCode Go gateway serves its OpenAI-family models only on the Responses API and every
     * other model only on chat/completions, and answers HTTP 500 on the wrong one (models.dev
     * encodes the same split for `opencode-go`). It also refuses a request without a session header.
     */
    private val openCodeGo =
        ProviderClientFactory(
            reasoning = { model, level, _ ->
                buildJsonObject {
                    if (isOpenAiFamilyModel(model)) {
                        putJsonObject("reasoning") { put("effort", level.toEffort()) }
                    } else {
                        put("reasoning_effort", level.toEffort())
                    }
                }
            },
        ) { apiKey, baseUrl, model, base ->
            val http =
                AiHttp(
                    base,
                    normalizeBaseUrl(baseUrl),
                    bearer(apiKey.ifBlank { NO_KEY }),
                    conversationHeader = "x-opencode-session",
                )
            ReasoningFallbackClient(
                if (isOpenAiFamilyModel(model)) ResponsesClient(http, model) else chatCompletions(http, model),
            )
        }

    /** What a server that takes no key gets for one: some of them want the header all the same. */
    private const val NO_KEY = "unused"

    private fun bearer(apiKey: String) = mapOf("Authorization" to "Bearer $apiKey")

    private fun chatCompletions(
        http: AiHttp,
        model: String,
    ) = ChatCompletionsClient(http, model, asksForUsage = true)

    /**
     * A model id is free text, so this is a heuristic that falls back to chat/completions for an id
     * it does not recognise.
     */
    private fun isOpenAiFamilyModel(model: String): Boolean {
        // Gateways sometimes qualify ids with the upstream vendor ("openai/gpt-5.1").
        val id = model.trim().lowercase().substringAfterLast('/')
        return OPENAI_FAMILY_MODEL_ID.containsMatchIn(id)
    }

    /** `gpt-4o`, `gpt-5.6-luna`, `o3-mini`, `gpt-5.1-codex-max`, ... */
    private val OPENAI_FAMILY_MODEL_ID = Regex("^(gpt-|o[134](-|$))|codex")

    /**
     * Two generations want different requests ([isBudgetThinkingClaude]). Current models take
     * adaptive thinking and an `effort`, and reject `budget_tokens`; the newest also reject
     * `thinking: disabled`, so "no reasoning" is the lowest effort with no thinking field. Older
     * models take a thinking budget and a raised `max_tokens` (the API requires
     * `max_tokens > budget_tokens`), and their thinking is not enabled in the tool loop.
     *
     * The only provider whose page transcription gets params of its own: as little reasoning as the
     * model allows, and a `max_tokens` above [AnthropicClient]'s default.
     */
    private val anthropic =
        ProviderClientFactory(
            reasoning = { model, level, toolLoop -> anthropicReasoningParams(model, level, toolLoop) },
            defaults = { model ->
                if (isBudgetThinkingClaude(model)) AiRequest.NO_PARAMS else adaptiveClaudeParams(effort = null)
            },
            ocrParams = { model ->
                if (isBudgetThinkingClaude(model)) {
                    budgetClaudeParams(maxTokens = BUDGET_CLAUDE_OCR_MAX_TOKENS, budget = 0)
                } else {
                    adaptiveClaudeParams(effort = "low")
                }
            },
        ) { apiKey, baseUrl, model, base ->
            val headers = mapOf("x-api-key" to apiKey, "anthropic-version" to "2023-06-01")
            AnthropicClient(AiHttp(base, trimBaseUrl(baseUrl), headers), model)
        }

    /** Reasoning is a thinking budget; 0 disables (supported by Flash models). */
    private val google =
        ProviderClientFactory(
            reasoning = { _, level, _ ->
                buildJsonObject {
                    putJsonObject("generationConfig") {
                        putJsonObject("thinkingConfig") { put("thinkingBudget", level.toBudget()) }
                    }
                }
            },
        ) { apiKey, baseUrl, model, base ->
            // In a header, not the URL's `key`: a URL ends up in the text of network errors.
            GeminiClient(AiHttp(base, trimBaseUrl(baseUrl), mapOf("x-goog-api-key" to apiKey)), model)
        }

    // Mistral, DeepSeek and OpenRouter each have a reasoning setting of their own, which the app
    // does not map: the level is ignored (endpoint default).

    private val mistral =
        ProviderClientFactory { apiKey, baseUrl, model, base ->
            ChatCompletionsClient(AiHttp(base, trimBaseUrl(baseUrl), bearer(apiKey)), model)
        }

    private val deepSeek =
        ProviderClientFactory { apiKey, baseUrl, model, base ->
            ChatCompletionsClient(AiHttp(base, trimBaseUrl(baseUrl), bearer(apiKey)), model, root = "")
        }

    private val openRouter =
        ProviderClientFactory { apiKey, baseUrl, model, base ->
            ChatCompletionsClient(AiHttp(base, trimBaseUrl(baseUrl), bearer(apiKey)), model, root = "api/v1/")
        }

    /**
     * Reasoning is only an on/off `think` flag, and Ollama refuses `think: true` (HTTP 400, "does not
     * support thinking") for a model that cannot think, which most local models cannot. So only
     * NONE, which every model accepts, and MEDIUM and HIGH, which ask for thinking outright, set it;
     * LOW, the AI-edit default, keeps the model's own behaviour, so the default never breaks every
     * edit call on such a model.
     */
    private val ollama =
        ProviderClientFactory(
            reasoning = { _, level, _ ->
                when (level) {
                    AiReasoningLevel.NONE -> buildJsonObject { put("think", false) }
                    AiReasoningLevel.MEDIUM, AiReasoningLevel.HIGH -> buildJsonObject { put("think", true) }
                    AiReasoningLevel.DEFAULT, AiReasoningLevel.LOW -> AiRequest.NO_PARAMS
                }
            },
        ) { _, baseUrl, model, base ->
            OllamaClient(AiHttp(base, trimBaseUrl(baseUrl), headers = emptyMap()), model)
        }

    /**
     * Claude models from before adaptive thinking (Claude 3, and the 4.0, 4.1 and 4.5 models), which
     * take a thinking budget and no `effort`. A model id is free text, so anything else, including an
     * id this does not recognise, is treated as current.
     */
    internal fun isBudgetThinkingClaude(model: String): Boolean =
        BUDGET_THINKING_CLAUDE.containsMatchIn(model.lowercase())

    /** `claude-3-…`, `claude-sonnet-4-5`, `claude-opus-4-1`, `claude-haiku-4-5-…`, `claude-opus-4-20250514`, ... */
    private val BUDGET_THINKING_CLAUDE = Regex("claude-(3|(opus|sonnet|haiku)-4-[015](-|$)|(opus|sonnet)-4-20)")

    /**
     * A current Claude model's params: the raised `max_tokens`, adaptive thinking when [thinking] (an
     * omitted field leaves thinking off where it can be off), and [effort] when given.
     */
    private fun adaptiveClaudeParams(
        effort: String?,
        thinking: Boolean = false,
    ): JsonObject =
        buildJsonObject {
            put("max_tokens", ADAPTIVE_CLAUDE_MAX_TOKENS)
            if (thinking) putJsonObject("thinking") { put("type", "adaptive") }
            if (effort != null) putJsonObject("output_config") { put("effort", effort) }
        }

    /** An older Claude model's params: thinking with [budget], or without when it is 0. */
    private fun budgetClaudeParams(
        maxTokens: Int?,
        budget: Int,
    ): JsonObject =
        buildJsonObject {
            if (maxTokens != null) put("max_tokens", maxTokens)
            putJsonObject("thinking") {
                put("type", if (budget == 0) "disabled" else "enabled")
                if (budget != 0) put("budget_tokens", budget)
            }
        }

    private fun anthropicReasoningParams(
        model: String,
        level: AiReasoningLevel,
        toolLoop: Boolean,
    ): JsonObject {
        if (!isBudgetThinkingClaude(model)) {
            return when (level) {
                AiReasoningLevel.DEFAULT -> error("DEFAULT never maps to params")
                AiReasoningLevel.NONE -> adaptiveClaudeParams(effort = "low")
                AiReasoningLevel.LOW -> adaptiveClaudeParams(effort = "low", thinking = true)
                AiReasoningLevel.MEDIUM -> adaptiveClaudeParams(effort = "medium", thinking = true)
                AiReasoningLevel.HIGH -> adaptiveClaudeParams(effort = "high", thinking = true)
            }
        }
        if (level == AiReasoningLevel.NONE) return budgetClaudeParams(maxTokens = null, budget = 0)
        if (toolLoop) return AiRequest.NO_PARAMS
        val budget = level.toBudget()
        return budgetClaudeParams(maxTokens = budget + ANTHROPIC_ANSWER_HEADROOM, budget = budget)
    }

    /** The effort label of OpenAI's two APIs, and of the servers that follow them. */
    private fun AiReasoningLevel.toEffort(): String =
        when (this) {
            AiReasoningLevel.DEFAULT -> error("DEFAULT never maps to params")
            AiReasoningLevel.NONE -> "none"
            AiReasoningLevel.LOW -> "low"
            AiReasoningLevel.MEDIUM -> "medium"
            AiReasoningLevel.HIGH -> "high"
        }

    private fun AiReasoningLevel.toBudget(): Int =
        when (this) {
            AiReasoningLevel.DEFAULT -> error("DEFAULT never maps to params")
            AiReasoningLevel.NONE -> 0
            AiReasoningLevel.LOW -> THINKING_BUDGET_LOW
            AiReasoningLevel.MEDIUM -> THINKING_BUDGET_MEDIUM
            AiReasoningLevel.HIGH -> THINKING_BUDGET_HIGH
        }

    /**
     * Reduce a pasted endpoint to the server root. The client appends `v1/chat/completions`
     * itself, so the full endpoint URL (as printed by most provider docs) and a bare
     * `/v1` suffix both have to be stripped or the path doubles up.
     */
    internal fun normalizeBaseUrl(raw: String): String =
        raw
            .trim()
            .trimEnd('/')
            .removeSuffix("/chat/completions")
            .trimEnd('/')
            .removeSuffix("/v1")

    /** Trim variant for clients with provider-specific request paths (no `/v1` stripping). */
    internal fun trimBaseUrl(raw: String): String = raw.trim().trimEnd('/')
}
