package dev.npn.core.ai

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.io.encoding.Base64

/**
 * Ollama's own API, a JSON object per line. Its OpenAI-compatible endpoint takes a reasoning effort
 * instead of `think`, and what that does on a model that cannot think is not documented.
 */
internal class OllamaClient(
    private val http: AiHttp,
    private val model: String,
) : AiClient {
    override fun stream(request: AiRequest): Flow<AiStreamEvent> =
        flow {
            val answer = OllamaAnswer()
            http.postForLines(PATH, body(request, stream = true), request.conversation) { line ->
                val text = answer.add(decodeAnswer(line))
                emit(AiStreamEvent.of(text))
                answer.finished
            }
            if (!answer.finished) throw brokenOff()
            emit(AiStreamEvent.Completed(answer.reply()))
        }

    override suspend fun reply(request: AiRequest): AiReply {
        val body = http.post(PATH, body(request, stream = false), request.conversation)
        if ("message" !in body) throw unreadable(body.toString())
        return OllamaAnswer().apply { add(body) }.reply()
    }

    /** The models pulled to the server. */
    override suspend fun models(): List<String> = http.get("api/tags").objects("models").mapNotNull { it.text("name") }

    override fun close() = http.close()

    private fun body(
        request: AiRequest,
        stream: Boolean,
    ): JsonObject =
        buildJsonObject {
            put("model", model)
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "system")
                    put("content", request.system)
                }
                request.messages.forEachIndexed { index, message ->
                    val image = request.pageImage.takeIf { index == request.messages.lastIndex }
                    add(message(message, image))
                }
            }
            if (request.tools.isNotEmpty()) putJsonArray("tools") { request.tools.forEach { add(tool(it)) } }
            put("stream", stream)
            request.params.forEach { (key, value) -> put(key, value) }
        }

    private fun tool(spec: ToolSpec): JsonObject =
        buildJsonObject {
            put("type", "function")
            putJsonObject("function") {
                put("name", spec.name)
                put("description", spec.description)
                put("parameters", spec.parameters)
            }
        }

    private fun message(
        message: AiMessage,
        image: ByteArray?,
    ): JsonObject =
        buildJsonObject {
            when (message) {
                is AiMessage.User -> {
                    put("role", "user")
                    put("content", message.text)
                    if (image != null) putJsonArray("images") { add(Base64.encode(image)) }
                }

                is AiMessage.Assistant -> {
                    put("role", "assistant")
                    put("content", message.text)
                    message.parts.filterIsInstance<AiPart.Reasoning>().forEach { reasoning ->
                        reasoning.replay.forEach { (key, value) -> put(key, value) }
                    }
                    if (message.toolCalls.isNotEmpty()) {
                        putJsonArray("tool_calls") { message.toolCalls.forEach { add(toolCall(it)) } }
                    }
                }

                is AiMessage.ToolResult -> {
                    put("role", "tool")
                    // Calls carry no id here: a result says which tool it is of, in the calls' order.
                    put("tool_name", message.tool)
                    put("content", message.output)
                }
            }
        }

    private fun toolCall(call: AiPart.ToolCall): JsonObject =
        buildJsonObject {
            putJsonObject("function") {
                put("name", call.name)
                put("arguments", argumentsObject(call.arguments))
            }
        }

    private companion object {
        const val PATH = "api/chat"
    }
}

/** An Ollama answer put together from the lines of a stream, or from the one of a whole reply. */
private class OllamaAnswer {
    /** Whether the server said the answer is complete. */
    var finished = false
        private set

    private val text = StringBuilder()
    private val thinking = StringBuilder()
    private val calls = mutableListOf<AiPart.ToolCall>()
    private var usage = AiTokenUsage()

    /** Adds one [line], and returns the answer's text in it. */
    fun add(line: JsonObject): String {
        if (line.flag("done")) {
            finished = true
            usage = AiTokenUsage(line.long("prompt_eval_count"), line.long("eval_count"))
        }
        val message = line.obj("message") ?: return ""
        message.text("thinking")?.let(thinking::append)
        message.objects("tool_calls").mapNotNullTo(calls) { call ->
            call.obj("function")?.let { function ->
                val arguments = function.obj("arguments") ?: AiRequest.NO_PARAMS
                AiPart.ToolCall(call.text("id").orEmpty(), function.text("name").orEmpty(), arguments.toString())
            }
        }
        return message.text("content").orEmpty().also(text::append)
    }

    fun reply(): AiReply {
        val thought =
            thinking.toString().ifEmpty { null }?.let {
                AiPart.Reasoning(buildJsonObject { put("thinking", it) })
            }
        val said = text.toString().ifEmpty { null }?.let(AiPart::Text)
        return AiReply(AiMessage.Assistant(listOfNotNull(thought, said) + calls), usage)
    }
}
