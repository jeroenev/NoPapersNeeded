package dev.npn.core.ai

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.io.encoding.Base64

/**
 * Google's own Gemini API. Its OpenAI-compatible endpoint is still in beta, and takes a reasoning
 * effort where this one takes the thinking budgets [AiProviderClients] sends.
 */
internal class GeminiClient(
    private val http: AiHttp,
    model: String,
) : AiClient {
    private val path = "v1beta/$MODELS${model.removePrefix(MODELS)}"

    override fun stream(request: AiRequest): Flow<AiStreamEvent> =
        flow {
            val answer = GeminiAnswer()
            http.postForEvents("$path:streamGenerateContent?alt=sse", body(request), request.conversation) { data ->
                val text = answer.add(decodeAnswer(data))
                emit(AiStreamEvent.of(text))
                false
            }
            if (!answer.finished) throw brokenOff()
            emit(AiStreamEvent.Completed(answer.reply()))
        }

    override suspend fun reply(request: AiRequest): AiReply {
        val body = http.post("$path:generateContent", body(request), request.conversation)
        val answer = GeminiAnswer().apply { add(body) }
        if (body.objects("candidates").isEmpty()) throw unreadable(body.toString())
        return answer.reply()
    }

    override suspend fun models(): List<String> {
        val ids = mutableListOf<String>()
        var next = ""
        do {
            val page = http.get("v1beta/models?pageSize=$MODELS_PER_PAGE$next")
            page.objects("models").mapNotNullTo(ids) { it.text("name")?.removePrefix(MODELS) }
            val token = page.text("nextPageToken")?.ifEmpty { null }
            next = "&pageToken=$token"
        } while (token != null)
        return ids
    }

    override fun close() = http.close()

    private fun body(request: AiRequest): JsonObject =
        buildJsonObject {
            putJsonObject("systemInstruction") {
                putJsonArray("parts") { addJsonObject { put("text", request.system) } }
            }
            put("contents", contents(request))
            if (request.tools.isNotEmpty()) {
                putJsonArray("tools") {
                    addJsonObject { putJsonArray("functionDeclarations") { request.tools.forEach { add(tool(it)) } } }
                }
            }
            request.params.forEach { (key, value) -> put(key, value) }
        }

    /** The API refuses an object schema without properties, so a tool without arguments has none. */
    private fun tool(spec: ToolSpec): JsonObject =
        buildJsonObject {
            put("name", spec.name)
            put("description", spec.description)
            if (spec.arguments.isNotEmpty()) put("parameters", spec.parameters)
        }

    /** Each message as its parts; the results of parallel calls belong in one message. */
    private fun contents(request: AiRequest): JsonArray {
        val contents = mutableListOf<Pair<String, List<JsonObject>>>()
        var afterResult = false
        request.messages.forEachIndexed { index, message ->
            val image = request.pageImage.takeIf { index == request.messages.lastIndex }
            val isResult = message is AiMessage.ToolResult
            val role = if (message is AiMessage.Assistant) "model" else "user"
            val parts = parts(message, image)
            if (isResult && afterResult) {
                contents[contents.lastIndex] = role to contents.last().second + parts
            } else if (parts.isNotEmpty()) {
                contents += role to parts
            }
            afterResult = isResult
        }
        return JsonArray(
            contents.map { (role, parts) ->
                buildJsonObject {
                    put("role", role)
                    put("parts", JsonArray(parts))
                }
            },
        )
    }

    private fun parts(
        message: AiMessage,
        image: ByteArray?,
    ): List<JsonObject> =
        when (message) {
            is AiMessage.User -> {
                listOfNotNull(textPart(message.text), image?.let(::imagePart))
            }

            is AiMessage.ToolResult -> {
                listOf(resultPart(message))
            }

            is AiMessage.Assistant -> {
                // Only the first of parallel calls is signed, so the stand-in goes there too.
                val unsigned = message.toolCalls.all { it.signature == null }
                message.parts.mapNotNull { part ->
                    when (part) {
                        is AiPart.Text -> {
                            textPart(part.text)
                        }

                        is AiPart.Reasoning -> {
                            null
                        }

                        is AiPart.ToolCall -> {
                            val standIn = NO_SIGNATURE.takeIf { unsigned && part === message.toolCalls.first() }
                            callPart(part, part.signature ?: standIn)
                        }
                    }
                }
            }
        }

    private fun textPart(text: String): JsonObject = buildJsonObject { put("text", text) }

    private fun imagePart(png: ByteArray): JsonObject =
        buildJsonObject {
            putJsonObject("inlineData") {
                put("mimeType", "image/png")
                put("data", Base64.encode(png))
            }
        }

    private fun callPart(
        call: AiPart.ToolCall,
        signature: String?,
    ): JsonObject =
        buildJsonObject {
            putJsonObject("functionCall") {
                put("id", call.id)
                put("name", call.name)
                put("args", argumentsObject(call.arguments))
            }
            if (signature != null) put("thoughtSignature", signature)
        }

    private fun resultPart(result: AiMessage.ToolResult): JsonObject =
        buildJsonObject {
            putJsonObject("functionResponse") {
                put("id", result.callId)
                put("name", result.tool)
                putJsonObject("response") { put("result", result.output) }
            }
        }

    private companion object {
        const val MODELS = "models/"

        /** The most the API gives at once. */
        const val MODELS_PER_PAGE = 1_000

        /**
         * What Google documents to send for a call that was made without a signature: one from an
         * earlier turn (they are not stored), or from another provider's model.
         */
        const val NO_SIGNATURE = "context_engineering_is_the_way_to_go"
    }
}

/** A Gemini answer put together from the chunks of a stream, or from the one of a whole reply. */
private class GeminiAnswer {
    /** Whether the endpoint said the answer is complete. */
    var finished = false
        private set

    private val text = StringBuilder()
    private val calls = mutableListOf<AiPart.ToolCall>()
    private var usage = AiTokenUsage()
    private var stopped: String? = null

    /** Adds one [chunk], and returns the answer's text in it. */
    fun add(chunk: JsonObject): String {
        chunk.obj("usageMetadata")?.let { reported ->
            val answer = reported.long("candidatesTokenCount")
            val thoughts = reported.long("thoughtsTokenCount")
            // Thinking is billed as output, and counted apart from the answer.
            val output = if (answer == null && thoughts == null) null else (answer ?: 0) + (thoughts ?: 0)
            usage = AiTokenUsage(reported.long("promptTokenCount"), output)
        }
        chunk.obj("promptFeedback")?.text("blockReason")?.let { throw failedWith("The prompt was blocked: $it") }
        val candidate = chunk.objects("candidates").firstOrNull() ?: return ""
        candidate.text("finishReason")?.let { reason ->
            finished = true
            stopped = candidate.text("finishMessage") ?: reason
        }
        val parts = candidate.obj("content")?.objects("parts").orEmpty()
        parts.forEach(::addCall)
        return parts.filterNot(::isThought).joinToString("") { it.text("text").orEmpty() }.also(text::append)
    }

    private fun isThought(part: JsonObject): Boolean = part.flag("thought")

    private fun addCall(part: JsonObject) {
        val call = part.obj("functionCall") ?: return
        calls +=
            AiPart.ToolCall(
                id = call.text("id").orEmpty(),
                name = call.text("name").orEmpty(),
                arguments = (call.obj("args") ?: AiRequest.NO_PARAMS).toString(),
                signature = part.text("thoughtSignature"),
            )
    }

    /** Throws for an answer that was stopped before it said anything, with the reason given. */
    fun reply(): AiReply {
        if (text.isEmpty() && calls.isEmpty() && stopped !in COMPLETE) throw failedWith("No answer was given: $stopped")
        val said = listOfNotNull(text.toString().ifEmpty { null }?.let(AiPart::Text))
        return AiReply(AiMessage.Assistant(said + calls), usage)
    }

    private companion object {
        val COMPLETE = setOf(null, "STOP", "MAX_TOKENS")
    }
}
