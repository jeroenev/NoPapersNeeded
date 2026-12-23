package dev.npn.core.ai

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** OpenAI's Responses API, for a gateway that serves some models on nothing else. */
internal class ResponsesClient(
    private val http: AiHttp,
    private val model: String,
) : AiClient {
    override fun stream(request: AiRequest): Flow<AiStreamEvent> =
        flow {
            val items = mutableMapOf<Long, JsonObject>()
            val text = StringBuilder()
            var response: JsonObject? = null
            http.postForEvents(PATH, body(request, stream = true), request.conversation) { data ->
                val event = decodeAnswer(data)
                var said = ""
                when (event.text("type")) {
                    "response.output_text.delta", "response.refusal.delta" -> {
                        said = event.text("delta").orEmpty()
                        text.append(said)
                    }

                    "response.output_item.done" -> {
                        event.obj("item")?.let { items[event.long("output_index") ?: items.size.toLong()] = it }
                    }

                    "response.completed" -> {
                        response = event.obj("response") ?: AiRequest.NO_PARAMS
                    }

                    "response.incomplete" -> {
                        val reason = event.obj("response")?.obj("incomplete_details")?.text("reason")
                        throw failedWith("The answer was cut short: ${reason ?: "no reason given"}")
                    }

                    "response.failed" -> {
                        throw failedWith(event.obj("response")?.obj("error")?.text("message"))
                    }

                    "error" -> {
                        throw failedWith(event.text("message"))
                    }
                }
                emit(AiStreamEvent.of(said))
                response != null
            }
            val ended = response ?: throw brokenOff()
            val output = ended.objects("output").ifEmpty { items.toList().sortedBy { it.first }.map { it.second } }
            emit(AiStreamEvent.Completed(AiReply(message(output, text.toString()), usageOf(ended))))
        }

    override suspend fun reply(request: AiRequest): AiReply {
        val response = http.post(PATH, body(request, stream = false), request.conversation)
        if ("output" !in response) throw unreadable(response.toString())
        return AiReply(message(response.objects("output"), streamed = ""), usageOf(response))
    }

    override suspend fun models(): List<String> = http.get("v1/models").objects("data").mapNotNull { it.text("id") }

    override fun close() = http.close()

    /** The parts of [output], with the [streamed] text in front of its calls when no item repeats it. */
    private fun message(
        output: List<JsonObject>,
        streamed: String,
    ): AiMessage.Assistant {
        val parts = output.mapNotNull(::part)
        if (streamed.isEmpty() || parts.any { it is AiPart.Text }) return AiMessage.Assistant(parts)
        val (reasoning, rest) = parts.partition { it is AiPart.Reasoning }
        return AiMessage.Assistant(reasoning + AiPart.Text(streamed) + rest)
    }

    private fun part(item: JsonObject): AiPart? =
        when (item.text("type")) {
            "message" -> {
                item
                    .objects("content")
                    .joinToString("") { it.text("text") ?: it.text("refusal").orEmpty() }
                    .ifEmpty { null }
                    ?.let(AiPart::Text)
            }

            "function_call" -> {
                AiPart.ToolCall(
                    id = item.text("call_id").orEmpty(),
                    name = item.text("name").orEmpty(),
                    arguments = item.text("arguments").orEmpty(),
                )
            }

            // Without its encrypted content it names something only the server's own store holds.
            "reasoning" -> {
                AiPart.Reasoning(item).takeUnless { item.text("encrypted_content").isNullOrEmpty() }
            }

            else -> {
                null
            }
        }

    private fun usageOf(response: JsonObject): AiTokenUsage {
        val usage = response.obj("usage")
        return AiTokenUsage(usage?.long("input_tokens"), usage?.long("output_tokens"))
    }

    private fun body(
        request: AiRequest,
        stream: Boolean,
    ): JsonObject =
        buildJsonObject {
            put("model", model)
            putJsonArray("input") {
                add(message("developer", INPUT_TEXT, request.system))
                request.messages.forEachIndexed { index, message ->
                    val image = request.pageImage.takeIf { index == request.messages.lastIndex }
                    items(message, image).forEach { add(it) }
                }
            }
            if (request.tools.isNotEmpty()) putJsonArray("tools") { request.tools.forEach { add(tool(it)) } }
            put("stream", stream)
            request.params.forEach { (key, value) -> put(key, value) }
        }

    private fun tool(spec: ToolSpec): JsonObject =
        buildJsonObject {
            put("type", "function")
            put("name", spec.name)
            put("description", spec.description)
            put("parameters", spec.parameters)
        }

    private fun items(
        message: AiMessage,
        image: ByteArray?,
    ): List<JsonObject> =
        when (message) {
            is AiMessage.User -> {
                listOf(message("user", INPUT_TEXT, message.text, image))
            }

            is AiMessage.Assistant -> {
                message.parts.map(::item)
            }

            is AiMessage.ToolResult -> {
                listOf(
                    buildJsonObject {
                        put("type", "function_call_output")
                        put("call_id", message.callId)
                        put("output", message.output)
                    },
                )
            }
        }

    private fun item(part: AiPart): JsonObject =
        when (part) {
            is AiPart.Text -> {
                message("assistant", "output_text", part.text)
            }

            is AiPart.Reasoning -> {
                part.replay
            }

            is AiPart.ToolCall -> {
                buildJsonObject {
                    put("type", "function_call")
                    put("call_id", part.id)
                    put("name", part.name)
                    put("arguments", part.arguments)
                }
            }
        }

    private fun message(
        role: String,
        contentType: String,
        text: String,
        image: ByteArray? = null,
    ): JsonObject =
        buildJsonObject {
            put("type", "message")
            put("role", role)
            putJsonArray("content") {
                addJsonObject {
                    put("type", contentType)
                    put("text", text)
                }
                if (image != null) {
                    addJsonObject {
                        put("type", "input_image")
                        put("image_url", pngDataUrl(image))
                    }
                }
            }
        }

    private companion object {
        const val PATH = "v1/responses"
        const val INPUT_TEXT = "input_text"
    }
}
