package dev.npn.core.ai

import dev.npn.core.util.reason
import dev.npn.core.util.runCatchingCancellable
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * One model call's usage within a chat turn: the provider's report, plus the size of what was sent
 * and what came back for an estimate when the provider reports none.
 */
internal data class ChatUsageInfo(
    /** The provider's report; null when the call stopped before it was finished. */
    val reported: AiTokenUsage?,
    /** Characters sent: the system prompt, the messages in the replay window and the tool schemas. */
    val promptChars: Int,
    val answerChars: Int,
)

/** Answers one question of a conversation: the model's text, and the tools it asks for on the way. */
internal class ChatAgent(
    private val client: AiClient,
    /** Where the conversation is loaded from and stored back to, keyed by conversation id. */
    private val history: ChatHistoryStore,
    private val tools: List<AiTool>,
    private val params: JsonObject,
    private val systemPrompt: String,
    /** The most model calls one question may take. */
    private val maxIterations: Int,
) {
    private val specs = tools.map { it.spec }

    /**
     * The turn as it goes. The conversation is stored once the turn is over, just before
     * [AiChatEvent.Done]; one that fails or is cancelled leaves what was stored before it.
     */
    fun run(
        question: String,
        conversationId: String,
        onUsage: suspend (ChatUsageInfo) -> Unit = {},
    ): Flow<AiChatEvent> =
        flow {
            val conversation =
                (ChatHistoryWindow.memory(history.load(conversationId)) + AiMessage.User(question)).toMutableList()
            // Fixed for the whole tool loop: see ChatHistoryWindow.forRequest.
            val replayedTurns = ChatHistoryWindow.turnsForRequest(conversation)
            val answer = StringBuilder()
            var iteration = 0
            do {
                val request =
                    AiRequest(
                        system = systemPrompt,
                        messages = ChatHistoryWindow.forRequest(conversation, replayedTurns),
                        params = params,
                        tools = specs,
                        conversation = conversationId,
                    )
                val response =
                    streamMeasured(request, onUsage) { text ->
                        answer.append(text)
                        emit(AiChatEvent.TextDelta(text))
                    }.withUsableCalls()
                if (response.parts.isNotEmpty()) conversation += response.withSafeArguments()
                for (call in response.toolCalls) {
                    val args = toolArgs(call.arguments)
                    emit(AiChatEvent.ToolCallStarted(call.name, args))
                    val result = dispatch(call)
                    emit(AiChatEvent.ToolCallFinished(call.name, args, result))
                    conversation += AiMessage.ToolResult(call.id, call.name, result)
                }
                iteration++
            } while (response.toolCalls.isNotEmpty() && iteration < maxIterations)
            history.store(conversationId, ChatHistoryWindow.memory(conversation))
            emit(AiChatEvent.Done(answer.toString()))
        }

    /**
     * Stream one model call, handing its text to [onText], and report its usage: when it is finished,
     * or, for a call that streamed something and stopped before that (the user stopped the turn, the
     * connection dropped), with no report and an estimate, since it was paid for all the same. A
     * call refused before it streamed anything (a 429) cost nothing and is not reported.
     */
    private suspend fun streamMeasured(
        request: AiRequest,
        onUsage: suspend (ChatUsageInfo) -> Unit,
        onText: suspend (String) -> Unit,
    ): AiMessage.Assistant {
        var answerChars = 0
        var started = false
        var reply: AiReply? = null
        try {
            client.stream(request).collect { event ->
                started = true
                when (event) {
                    is AiStreamEvent.TextDelta -> {
                        answerChars += event.text.length
                        onText(event.text)
                    }

                    is AiStreamEvent.Completed -> {
                        reply = event.reply
                    }

                    AiStreamEvent.Working -> {}
                }
            }
        } finally {
            if (started) {
                withContext(NonCancellable) { onUsage(ChatUsageInfo(reply?.usage, request.chars, answerChars)) }
            }
        }
        return checkNotNull(reply) { "The client's stream ended without its reply" }.message
    }

    // A failing tool is reported to the model as its result; a cancelled one ends the turn.
    private suspend fun dispatch(call: AiPart.ToolCall): String {
        val tool = tools.firstOrNull { it.spec.name == call.name } ?: return "Error: unknown tool \"${call.name}\"."
        return runCatchingCancellable { tool.call(call.arguments) }
            .getOrElse { "Error running ${call.name}: ${it.reason()}" }
    }
}

/**
 * The response with its calls fit to run and replay. A call without a name, which some gateways
 * send, is dropped. One without an id gets a random one: the conversation is stored and replayed,
 * so a made-up id must not repeat anywhere in it, across iterations and turns alike.
 */
internal fun AiMessage.Assistant.withUsableCalls(): AiMessage.Assistant =
    mapCalls { call ->
        val name = call.name.trim()
        if (name.isEmpty()) null else call.copy(id = call.id.ifBlank { fallbackCallId() }, name = name)
    }

/** The response as it is replayed and stored, where arguments that are no JSON object would be refused. */
private fun AiMessage.Assistant.withSafeArguments(): AiMessage.Assistant =
    mapCalls { call -> if (isObject(call.arguments)) call else call.copy(arguments = "{}") }

private fun AiMessage.Assistant.mapCalls(transform: (AiPart.ToolCall) -> AiPart.ToolCall?): AiMessage.Assistant =
    AiMessage.Assistant(parts.mapNotNull { if (it is AiPart.ToolCall) transform(it) else it })

@OptIn(ExperimentalUuidApi::class)
private fun fallbackCallId(): String = "call_" + Uuid.random().toHexString()
