package dev.npn.core.ai

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.io.encoding.Base64

/**
 * OpenAI's chat completions API, which most other providers and local servers speak too.
 *
 * @param root what comes before `chat/completions` and `models` in this server's paths.
 * @param asksForUsage whether a stream has to be asked to report its usage: OpenAI's does, and the
 *  others report it unasked.
 */
internal class ChatCompletionsClient(
    private val http: AiHttp,
    private val model: String,
    private val root: String = "v1/",
    private val asksForUsage: Boolean = false,
) : AiClient {
    override fun stream(request: AiRequest): Flow<AiStreamEvent> =
        flow {
            val answer = ChatAnswer()
            http.postForEvents("${root}chat/completions", body(request, stream = true), request.conversation) { data ->
                if (data.trim() == DONE) {
                    answer.finished = true
                } else {
                    // Once the answer is finished, a frame that is no JSON is a gateway's own trailer.
                    val chunk = if (answer.finished) decodeTrailer(data) else decodeAnswer(data)
                    emit(AiStreamEvent.of(answer.add(chunk, "delta")))
                }
                data.trim() == DONE
            }
            if (!answer.finished) throw brokenOff()
            emit(AiStreamEvent.Completed(answer.reply()))
        }

    override suspend fun reply(request: AiRequest): AiReply {
        val body = http.post("${root}chat/completions", body(request, stream = false), request.conversation)
        if (body.objects("choices").isEmpty()) throw unreadable(body.toString())
        return ChatAnswer().apply { add(body, "message") }.reply()
    }

    override suspend fun models(): List<String> = http.get("${root}models").objects("data").mapNotNull { it.text("id") }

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
            if (stream && asksForUsage) putJsonObject("stream_options") { put("include_usage", true) }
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
        when (message) {
            is AiMessage.User -> {
                user(message.text, image)
            }

            is AiMessage.Assistant -> {
                assistant(message)
            }

            is AiMessage.ToolResult -> {
                buildJsonObject {
                    put("role", "tool")
                    put("tool_call_id", message.callId)
                    put("content", message.output)
                }
            }
        }

    private fun user(
        text: String,
        image: ByteArray?,
    ): JsonObject =
        buildJsonObject {
            put("role", "user")
            if (image == null) {
                put("content", text)
            } else {
                putJsonArray("content") {
                    add(textChunk(text))
                    addJsonObject {
                        put("type", "image_url")
                        putJsonObject("image_url") { put("url", pngDataUrl(image)) }
                    }
                }
            }
        }

    private fun assistant(message: AiMessage.Assistant): JsonObject =
        buildJsonObject {
            put("role", "assistant")
            val text = message.text
            val reasoning = message.parts.filterIsInstance<AiPart.Reasoning>().map { it.replay }
            val thinking = reasoning.flatMap { it.objects(CONTENT) }
            when {
                thinking.isNotEmpty() -> {
                    put(CONTENT, JsonArray(thinking + listOfNotNull(text.ifEmpty { null }?.let(::textChunk))))
                }

                text.isEmpty() -> {
                    put(CONTENT, JsonNull)
                }

                else -> {
                    put(CONTENT, text)
                }
            }
            for (replay in reasoning) replay.filterKeys { it != CONTENT }.forEach { (key, value) -> put(key, value) }
            if (message.toolCalls.isNotEmpty()) {
                putJsonArray("tool_calls") { message.toolCalls.forEach { add(toolCall(it)) } }
            }
        }

    private fun toolCall(call: AiPart.ToolCall): JsonObject =
        buildJsonObject {
            put("id", call.id)
            put("type", "function")
            putJsonObject("function") {
                put("name", call.name)
                put("arguments", call.arguments)
            }
        }

    private companion object {
        const val DONE = "[DONE]"

        /** What a frame after the finished answer says; nothing when it is not even JSON. */
        fun decodeTrailer(data: String): JsonObject =
            try {
                decodeAnswer(data)
            } catch (_: AiEndpointException) {
                AiRequest.NO_PARAMS
            }
    }
}

private const val CONTENT = "content"
private const val DETAILS = "reasoning_details"

/** [png] as the URL the OpenAI APIs take an image by. */
internal fun pngDataUrl(png: ByteArray): String = "data:image/png;base64,${Base64.encode(png)}"

private fun textChunk(text: String): JsonObject =
    buildJsonObject {
        put("type", "text")
        put("text", text)
    }

/**
 * A chat-completions answer put together from the deltas of a stream, or from the one message of a
 * whole reply: the same shape, but for its name.
 *
 * How a model's reasoning goes back within a tool loop differs by provider, and each wants its own
 * form back unchanged: OpenRouter's `reasoning_details`, DeepSeek's (and many local servers')
 * `reasoning_content`, and Mistral's `thinking` chunks inside `content`. The replay holds the
 * message fields to send.
 */
private class ChatAnswer {
    /** Whether the endpoint said the answer is complete. */
    var finished = false

    private val text = StringBuilder()
    private val reasoning = StringBuilder()
    private val thinking = StringBuilder()
    private val details = mutableListOf<JsonObject>()
    private val calls = mutableListOf<CallDeltas>()
    private var usage = AiTokenUsage()

    /** Adds one [frame], whose choice holds its part of the message under [key]; returns the text it added. */
    fun add(
        frame: JsonObject,
        key: String,
    ): String {
        // On its own frame without a choice, on the last one with, or on every one: the newest counts.
        frame.obj("usage")?.let { usage = AiTokenUsage(it.long("prompt_tokens"), it.long("completion_tokens")) }
        val choice = frame.objects("choices").firstOrNull() ?: return ""
        if (!choice.text("finish_reason").isNullOrEmpty()) finished = true
        val delta = choice.obj(key) ?: return ""
        delta.text("reasoning_content")?.let(reasoning::append)
        delta.objects(DETAILS).forEach(::addDetail)
        delta.objects("tool_calls").forEach(::addCall)
        return addContent(delta).also(text::append)
    }

    /** `content` is text, or a list of chunks where a model thinks in it (Mistral). */
    private fun addContent(delta: JsonObject): String {
        val chunks = delta.objects(CONTENT)
        for (chunk in chunks) chunk.objects("thinking").forEach { thinking.append(it.text("text").orEmpty()) }
        return delta.text(CONTENT) ?: chunks.joinToString("") { it.text("text").orEmpty() }
    }

    /**
     * A detail streamed in pieces is one detail: pieces of the same `index` and `type` add their
     * text up, and the last of them brings the signature.
     */
    private fun addDetail(piece: JsonObject) {
        val last = details.lastOrNull()
        val continues = last != null && piece["index"] != null && DETAIL_IDENTITY.all { last[it] == piece[it] }
        if (!continues) {
            details += piece
            return
        }
        val joined =
            DETAIL_TEXTS
                .filter { it in piece || it in last }
                .associateWith { JsonPrimitive(last.text(it).orEmpty() + piece.text(it).orEmpty()) }
        details[details.lastIndex] = JsonObject(last + piece.filterValues { it != JsonNull } + joined)
    }

    /**
     * A call's pieces share an `index`. Servers that send whole calls leave it out, or number every
     * call 0, so another id is another call too, and so is another name without an index.
     */
    private fun addCall(delta: JsonObject) {
        val index = delta.long("index")
        val id = delta.text("id")?.ifBlank { null }
        val function = delta.obj("function")
        val name = function?.text("name")?.ifBlank { null }
        val open = if (index == null) calls.lastOrNull() else calls.lastOrNull { it.index == index }
        val another =
            open == null ||
                (id != null && open.id != null && id != open.id) ||
                (index == null && id == null && name != null && open.name != null)
        val call = if (another) CallDeltas(index).also(calls::add) else open
        call.id = call.id ?: id
        call.name = call.name ?: name
        when (val arguments = function?.get("arguments")) {
            is JsonPrimitive -> call.arguments.append(arguments.contentOrNull.orEmpty())
            is JsonObject -> call.arguments.append(arguments)
            else -> Unit
        }
    }

    fun reply(): AiReply {
        val parts =
            buildList {
                replay()?.let { add(AiPart.Reasoning(it)) }
                if (text.isNotEmpty()) add(AiPart.Text(text.toString()))
                calls.mapTo(this) { AiPart.ToolCall(it.id.orEmpty(), it.name.orEmpty(), it.arguments.toString()) }
            }
        return AiReply(AiMessage.Assistant(parts), usage)
    }

    private fun replay(): JsonObject? =
        when {
            details.isNotEmpty() -> buildJsonObject { put(DETAILS, JsonArray(details)) }
            reasoning.isNotEmpty() -> buildJsonObject { put("reasoning_content", reasoning.toString()) }
            thinking.isNotEmpty() -> buildJsonObject { put(CONTENT, buildJsonArray { add(thinkingChunk()) }) }
            else -> null
        }

    private fun thinkingChunk(): JsonObject =
        buildJsonObject {
            put("type", "thinking")
            putJsonArray("thinking") { add(textChunk(thinking.toString())) }
        }

    private class CallDeltas(
        val index: Long?,
    ) {
        var id: String? = null
        var name: String? = null
        val arguments = StringBuilder()
    }

    private companion object {
        val DETAIL_IDENTITY = listOf("index", "type")
        val DETAIL_TEXTS = listOf("text", "summary", "data")
    }
}
