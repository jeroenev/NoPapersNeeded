package dev.npn.core.ai

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.io.encoding.Base64

/**
 * Anthropic's Messages API.
 *
 * A thinking block goes back exactly as it came, in its place among the other blocks: it is signed
 * over what precedes it, and a turn's later requests are refused without it or with it changed.
 */
internal class AnthropicClient(
    private val http: AiHttp,
    private val model: String,
) : AiClient {
    override fun stream(request: AiRequest): Flow<AiStreamEvent> =
        flow {
            val blocks = mutableMapOf<Long, BlockDeltas>()
            var usage = AiTokenUsage()
            var finished = false
            http.postForEvents(PATH, body(request, stream = true), request.conversation) { data ->
                val event = decodeAnswer(data)
                val index = event.long("index") ?: 0
                var said = ""
                when (event.text("type")) {
                    "message_start" -> {
                        usage = usageOf(event.obj("message"), usage)
                    }

                    "content_block_start" -> {
                        event.obj("content_block")?.let { blocks[index] = BlockDeltas(it) }
                    }

                    "content_block_delta" -> {
                        said = blocks[index]?.add(event.obj("delta") ?: AiRequest.NO_PARAMS).orEmpty()
                    }

                    "message_delta" -> {
                        usage = usageOf(event, usage)
                    }

                    "message_stop" -> {
                        finished = true
                    }
                }
                emit(AiStreamEvent.of(said))
                finished
            }
            if (!finished) throw brokenOff()
            val whole = blocks.toList().sortedBy { it.first }.map { it.second.whole() }
            emit(AiStreamEvent.Completed(AiReply(message(whole), usage)))
        }

    override suspend fun reply(request: AiRequest): AiReply {
        val answer = http.post(PATH, body(request, stream = false), request.conversation)
        if ("content" !in answer) throw unreadable(answer.toString())
        return AiReply(message(answer.objects("content")), usageOf(answer, AiTokenUsage()))
    }

    override suspend fun models(): List<String> =
        // The most a page holds: more models than the API has.
        http.get("v1/models?limit=1000").objects("data").mapNotNull { it.text("id") }

    override fun close() = http.close()

    private fun message(blocks: List<JsonObject>) =
        AiMessage.Assistant(
            blocks.mapNotNull { block ->
                when (block.text("type")) {
                    "text" -> {
                        block
                            .text("text")
                            .orEmpty()
                            .ifEmpty { null }
                            ?.let(AiPart::Text)
                    }

                    "thinking", "redacted_thinking" -> {
                        AiPart.Reasoning(block)
                    }

                    "tool_use" -> {
                        AiPart.ToolCall(
                            id = block.text("id").orEmpty(),
                            name = block.text("name").orEmpty(),
                            // Text while streaming, since it may not be the JSON it should be.
                            arguments = block.text("input") ?: block["input"].toString(),
                        )
                    }

                    else -> {
                        null
                    }
                }
            },
        )

    /** The usage [holder] reports, over the [earlier] report of the same answer; the cached input is input too. */
    private fun usageOf(
        holder: JsonObject?,
        earlier: AiTokenUsage,
    ): AiTokenUsage {
        val usage = holder?.obj("usage") ?: return earlier
        val input =
            usage.long("input_tokens")?.let { uncached ->
                uncached + (usage.long("cache_creation_input_tokens") ?: 0) +
                    (usage.long("cache_read_input_tokens") ?: 0)
            }
        return AiTokenUsage(input ?: earlier.input, usage.long("output_tokens") ?: earlier.output)
    }

    private fun body(
        request: AiRequest,
        stream: Boolean,
    ): JsonObject =
        buildJsonObject {
            put("model", model)
            put("max_tokens", DEFAULT_MAX_TOKENS)
            put("system", request.system)
            put("messages", messages(request))
            if (request.tools.isNotEmpty()) putJsonArray("tools") { request.tools.forEach { add(tool(it)) } }
            put("stream", stream)
            request.params.forEach { (key, value) -> put(key, value) }
        }

    private fun tool(spec: ToolSpec): JsonObject =
        buildJsonObject {
            put("name", spec.name)
            put("description", spec.description)
            put("input_schema", spec.parameters)
        }

    /** Each message as its content blocks; the results of parallel calls belong in one message. */
    private fun messages(request: AiRequest): JsonArray {
        val messages = mutableListOf<Pair<String, List<JsonObject>>>()
        var afterResult = false
        request.messages.forEachIndexed { index, message ->
            val image = request.pageImage.takeIf { index == request.messages.lastIndex }
            val isResult = message is AiMessage.ToolResult
            val role = if (message is AiMessage.Assistant) "assistant" else "user"
            val blocks = blocks(message, image)
            if (isResult && afterResult) {
                messages[messages.lastIndex] = role to messages.last().second + blocks
            } else if (blocks.isNotEmpty()) {
                messages += role to blocks
            }
            afterResult = isResult
        }
        return JsonArray(
            messages.map { (role, blocks) ->
                buildJsonObject {
                    put("role", role)
                    put("content", JsonArray(blocks))
                }
            },
        )
    }

    private fun blocks(
        message: AiMessage,
        image: ByteArray?,
    ): List<JsonObject> =
        when (message) {
            is AiMessage.User -> {
                listOfNotNull(textBlock(message.text), image?.let(::imageBlock))
            }

            is AiMessage.ToolResult -> {
                listOf(
                    buildJsonObject {
                        put("type", "tool_result")
                        put("tool_use_id", message.callId)
                        put("content", message.output)
                    },
                )
            }

            is AiMessage.Assistant -> {
                message.parts.mapNotNull(::block)
            }
        }

    private fun block(part: AiPart): JsonObject? =
        when (part) {
            is AiPart.Text -> {
                textBlock(part.text)
            }

            is AiPart.Reasoning -> {
                part.replay
            }

            is AiPart.ToolCall -> {
                buildJsonObject {
                    put("type", "tool_use")
                    put("id", part.id)
                    put("name", part.name)
                    put("input", argumentsObject(part.arguments))
                }
            }
        }

    /** Null for no text: the API refuses an empty block. */
    private fun textBlock(text: String): JsonObject? =
        if (text.isEmpty()) {
            null
        } else {
            buildJsonObject {
                put("type", "text")
                put("text", text)
            }
        }

    private fun imageBlock(png: ByteArray): JsonObject =
        buildJsonObject {
            put("type", "image")
            putJsonObject("source") {
                put("type", "base64")
                put("media_type", "image/png")
                put("data", Base64.encode(png))
            }
        }

    /** One content block, from its [start] and the deltas that fill it. */
    private class BlockDeltas(
        private val start: JsonObject,
    ) {
        private val added = mutableMapOf<String, StringBuilder>()

        /** Adds [delta], and returns the answer's text in it. */
        fun add(delta: JsonObject): String {
            val field = DELTA_FIELDS[delta.text("type")] ?: return ""
            val piece = delta.text(field).orEmpty()
            added.getOrPut(field) { StringBuilder() }.append(piece)
            return if (field == "text") piece else ""
        }

        fun whole(): JsonObject =
            JsonObject(
                start +
                    added.filterValues { it.isNotEmpty() }.map { (field, pieces) ->
                        if (field == "partial_json") {
                            "input" to JsonPrimitive(pieces.toString())
                        } else {
                            field to JsonPrimitive(start.text(field).orEmpty() + pieces)
                        }
                    },
            )

        private companion object {
            /** Which field of its block each type of delta adds to. */
            val DELTA_FIELDS =
                mapOf(
                    "text_delta" to "text",
                    "thinking_delta" to "thinking",
                    "signature_delta" to "signature",
                    "input_json_delta" to "partial_json",
                )
        }
    }

    private companion object {
        const val PATH = "v1/messages"

        /** The API wants a limit with every request; [AiProviderClients] raises it where thinking counts. */
        const val DEFAULT_MAX_TOKENS = 2_048
    }
}
