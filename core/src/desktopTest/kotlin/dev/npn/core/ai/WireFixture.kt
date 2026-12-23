package dev.npn.core.ai

import kotlinx.serialization.json.JsonPrimitive

/**
 * One provider's answers in its own wire format, for [AiWireTest]: hand-written after the
 * provider's documentation, since a real endpoint's would cost money to record.
 */
internal class WireFixture(
    /** The golden file's name. */
    val name: String,
    val provider: AiProvider,
    val model: String,
    val reasoningAssistant: AiReasoningLevel,
    /** A stream that says something, then calls `search_documents` and `list_tags` in parallel. */
    val toolTurn: CannedAnswer,
    /** A stream that answers with the given text and ends. */
    val answerTurn: (String) -> CannedAnswer,
    /** A whole, unstreamed reply of the given text. */
    val reply: (String) -> CannedAnswer,
    val models: List<CannedAnswer>,
    /** A stream cut off after its first text, and what one can carry instead of its end. */
    val cutOff: String,
    val errorFrame: String,
    val malformedFrame: String = "data: {\"choices\": [\n\n",
    val streamType: String = SSE,
) {
    companion object {
        const val SSE = "text/event-stream"
        const val NDJSON = "application/x-ndjson"

        /** Every provider and model generation whose requests differ. */
        val ALL: List<WireFixture> by lazy {
            listOf(
                chatCompletions("openai", AiProvider.OPENAI, "gpt-4.1-mini"),
                chatCompletions("custom", AiProvider.CUSTOM, "qwen3", ChatDialect(reasoning = "reasoning_content")),
                chatCompletions("opencode-go-chat", AiProvider.OPENCODE_GO, "kimi-k2.6"),
                chatCompletions("mistral", AiProvider.MISTRAL, "mistral-medium-latest"),
                chatCompletions(
                    "deepseek",
                    AiProvider.DEEPSEEK,
                    "deepseek-v4-pro",
                    ChatDialect(reasoning = "reasoning_content"),
                ),
                chatCompletions(
                    "openrouter",
                    AiProvider.OPENROUTER,
                    "anthropic/claude-opus-5.5",
                    ChatDialect(
                        reasoning = "reasoning",
                        reasoningDetails =
                            listOf(
                                """{"type":"reasoning.text","id":"r1","index":0,"text":"Search "}""",
                                """{"type":"reasoning.text","id":"r1","index":0,"text":"first.","signature":"c2ln"}""",
                            ),
                    ),
                ),
                responses(),
                anthropic("anthropic-adaptive", "claude-opus-5-5"),
                anthropic("anthropic-budget", "claude-sonnet-4-5"),
                google(),
                ollama(),
            )
        }
    }
}

/** How one chat-completions server words its reasoning. */
private class ChatDialect(
    val reasoning: String? = null,
    val reasoningDetails: List<String> = emptyList(),
)

private fun json(text: String): String = JsonPrimitive(text).toString()

private fun sse(vararg data: String): String = data.joinToString("") { "data: $it\n\n" }

private const val CHUNK_HEAD =
    """"id":"c1","object":"chat.completion.chunk","created":1,"model":"m","system_fingerprint":"fp""""

private fun chunk(
    delta: String,
    finish: String? = null,
): String = """{$CHUNK_HEAD,"choices":[{"index":0,"delta":$delta,"finish_reason":${finish?.let(::json) ?: "null"}}]}"""

private const val CHAT_USAGE = """{"prompt_tokens":101,"completion_tokens":12,"total_tokens":113}"""

private val CHAT_END = arrayOf("""{$CHUNK_HEAD,"choices":[],"usage":$CHAT_USAGE}""", "[DONE]")

private fun chatCompletions(
    name: String,
    provider: AiProvider,
    model: String,
    dialect: ChatDialect = ChatDialect(),
): WireFixture {
    val reasoning =
        dialect.reasoning
            ?.let { field ->
                if (dialect.reasoningDetails.isEmpty()) {
                    listOf("""{"$field":"Search "}""", """{"$field":"first."}""")
                } else {
                    dialect.reasoningDetails.map { """{"$field":"Think. ","reasoning_details":[$it]}""" }
                }
            }.orEmpty()
            .map { chunk(it) }
            .toTypedArray()
    return WireFixture(
        name = name,
        provider = provider,
        model = model,
        reasoningAssistant = AiReasoningLevel.MEDIUM,
        toolTurn =
            CannedAnswer(
                sse(
                    chunk("""{"role":"assistant","content":""}"""),
                    *reasoning,
                    chunk("""{"content":"Let me "}"""),
                    chunk("""{"content":"look."}"""),
                    chunk(callDelta(0, """"id":"call_a","type":"function",""", "search_documents", "")),
                    chunk(callDelta(0, "", null, """{"query":""")),
                    chunk(callDelta(0, "", null, """"invoice"}""")),
                    chunk(callDelta(1, """"id":"call_b","type":"function",""", "list_tags", "{}")),
                    chunk("{}", finish = "tool_calls"),
                    *CHAT_END,
                ),
                WireFixture.SSE,
            ),
        answerTurn = { text ->
            CannedAnswer(
                sse(chunk("""{"content":${json(text)}}"""), chunk("{}", finish = "stop"), *CHAT_END),
                WireFixture.SSE,
            )
        },
        reply = { text ->
            CannedAnswer(
                """{"id":"c1","object":"chat.completion","created":1,"model":"m","system_fingerprint":"fp",""" +
                    """"choices":[{"index":0,"message":{"role":"assistant","content":${json(text)}},""" +
                    """"finish_reason":"stop"}],"usage":$CHAT_USAGE}""",
            )
        },
        models = listOf(CannedAnswer("""{"object":"list","data":[${modelEntry("b")},${modelEntry("a")}]}""")),
        cutOff = sse(chunk("""{"content":"Partial"}""")),
        errorFrame = sse("""{"error":{"message":"The upstream model failed","code":502}}"""),
    )
}

private fun callDelta(
    index: Int,
    head: String,
    name: String?,
    arguments: String,
): String {
    val function = (name?.let { """"name":"$it",""" }.orEmpty()) + """"arguments":${json(arguments)}"""
    return """{"tool_calls":[{"index":$index,$head"function":{$function}}]}"""
}

/** A model as every chat-completions provider lists it: the union of the fields each one sends. */
private fun modelEntry(id: String): String =
    """{"id":"$id","object":"model","created":1,"owned_by":"x","capabilities":{},"canonical_slug":"$id",""" +
        """"name":"$id","description":"","pricing":{"prompt":"0","completion":"0"},""" +
        """"architecture":{"tokenizer":"x"},"top_provider":{"is_moderated":false}}"""

private fun event(data: String): String =
    "event: ${data.substringAfter("\"type\":\"").substringBefore('"')}\ndata: $data\n\n"

private const val RESPONSE_USAGE =
    """{"input_tokens":101,"output_tokens":12,"total_tokens":113,"input_tokens_details":{"cached_tokens":0},""" +
        """"output_tokens_details":{"reasoning_tokens":0}}"""

private fun response(
    status: String,
    output: String,
): String =
    """{"id":"resp_1","object":"response","created_at":1,"status":"$status","model":"gpt-5.6-luna",""" +
        """"parallel_tool_calls":true,"text":{"format":{"type":"text"}},"output":[$output],"usage":$RESPONSE_USAGE}"""

private fun messageItem(text: String): String =
    """{"id":"msg_1","type":"message","status":"completed","role":"assistant",""" +
        """"content":[{"type":"output_text","text":${json(text)},"annotations":[]}]}"""

private fun textDelta(text: String): String =
    event(
        """{"type":"response.output_text.delta","sequence_number":4,"output_index":0,"content_index":0,""" +
            """"item_id":"msg_1","delta":${json(text)},"logprobs":[]}""",
    )

private fun completed(output: String): String =
    event("""{"type":"response.completed","sequence_number":9,"response":${response("completed", output)}}""") +
        // The gateway's own trailer; see FakeSseGateway.
        event("""{"type":"ping","cost":"0"}""")

/** The OpenCode Go gateway's half that speaks the OpenAI Responses API. */
private fun responses(): WireFixture {
    val reasoning = """{"id":"rs_1","type":"reasoning","summary":[],"encrypted_content":"c2VhbGVk"}"""
    val search =
        """{"id":"fc_1","type":"function_call","status":"completed","call_id":"call_a",""" +
            """"name":"search_documents","arguments":"{\"query\":\"invoice\"}"}"""
    val tags =
        """{"id":"fc_2","type":"function_call","status":"completed","call_id":"call_b",""" +
            """"name":"list_tags","arguments":"{}"}"""
    val items = listOf(reasoning, messageItem("Let me look."), search, tags)
    val done =
        items.mapIndexed { index, item ->
            event(
                """{"type":"response.output_item.done","sequence_number":5,"output_index":$index,"item":$item}""",
            )
        }
    return WireFixture(
        name = "opencode-go-responses",
        provider = AiProvider.OPENCODE_GO,
        model = "gpt-5.6-luna",
        reasoningAssistant = AiReasoningLevel.MEDIUM,
        toolTurn =
            CannedAnswer(
                done[0] + textDelta("Let me ") + textDelta("look.") + done.drop(1).joinToString("") +
                    completed(items.joinToString(",")),
                WireFixture.SSE,
            ),
        answerTurn = { text -> CannedAnswer(textDelta(text) + completed(messageItem(text)), WireFixture.SSE) },
        reply = { text -> CannedAnswer(response("completed", messageItem(text))) },
        models = listOf(CannedAnswer("""{"object":"list","data":[${modelEntry("b")},${modelEntry("a")}]}""")),
        cutOff = textDelta("Partial"),
        errorFrame =
            event(
                """{"type":"error","sequence_number":5,"code":"server_error","param":null,""" +
                    """"message":"The upstream model failed"}""",
            ),
    )
}

private fun contentBlock(
    index: Int,
    start: String,
    vararg deltas: String,
): String =
    event("""{"type":"content_block_start","index":$index,"content_block":$start}""") +
        deltas.joinToString("") {
            event("""{"type":"content_block_delta","index":$index,"delta":$it}""")
        } + event("""{"type":"content_block_stop","index":$index}""")

private val CLAUDE_START =
    event(
        """{"type":"message_start","message":{"id":"msg_1","type":"message","role":"assistant","content":[],""" +
            """"model":"claude","stop_reason":null,"stop_sequence":null,""" +
            """"usage":{"input_tokens":101,"output_tokens":1}}}""",
    )

private fun claudeEnd(stopReason: String): String =
    event(
        """{"type":"message_delta","delta":{"stop_reason":"$stopReason","stop_sequence":null},""" +
            """"usage":{"output_tokens":12}}""",
    ) + event("""{"type":"message_stop"}""")

private fun textBlock(
    index: Int,
    vararg deltas: String,
): String =
    contentBlock(
        index,
        """{"type":"text","text":""}""",
        *deltas.map { """{"type":"text_delta","text":${json(it)}}""" }.toTypedArray(),
    )

private fun anthropic(
    name: String,
    model: String,
): WireFixture {
    // Only a model called with thinking on answers with thinking blocks.
    val thinks = !AiProviderClients.isBudgetThinkingClaude(model)
    val thinking =
        if (thinks) {
            contentBlock(
                0,
                """{"type":"thinking","thinking":"","signature":""}""",
                """{"type":"thinking_delta","thinking":"Search first."}""",
                """{"type":"signature_delta","signature":"c2lnbmVk"}""",
            )
        } else {
            ""
        }
    return WireFixture(
        name = name,
        provider = AiProvider.ANTHROPIC,
        model = model,
        reasoningAssistant = AiReasoningLevel.MEDIUM,
        toolTurn =
            CannedAnswer(
                CLAUDE_START + event("""{"type":"ping"}""") + thinking + textBlock(1, "Let me ", "look.") +
                    contentBlock(
                        2,
                        """{"type":"tool_use","id":"toolu_a","name":"search_documents","input":{}}""",
                        """{"type":"input_json_delta","partial_json":""}""",
                        """{"type":"input_json_delta","partial_json":"{\"query\":"}""",
                        """{"type":"input_json_delta","partial_json":"\"invoice\"}"}""",
                    ) +
                    contentBlock(3, """{"type":"tool_use","id":"toolu_b","name":"list_tags","input":{}}""") +
                    claudeEnd("tool_use"),
                WireFixture.SSE,
            ),
        answerTurn = { text ->
            CannedAnswer(CLAUDE_START + textBlock(0, text) + claudeEnd("end_turn"), WireFixture.SSE)
        },
        reply = { text ->
            CannedAnswer(
                """{"id":"msg_1","type":"message","role":"assistant","model":"claude",""" +
                    """"content":[{"type":"text","text":${json(text)}}],"stop_reason":"end_turn",""" +
                    """"stop_sequence":null,"usage":{"input_tokens":101,"output_tokens":12}}""",
            )
        },
        models =
            listOf(
                CannedAnswer(
                    """{"data":[${claudeModel("b")},${claudeModel("a")}],"has_more":false,""" +
                        """"first_id":"b","last_id":"a"}""",
                ),
            ),
        cutOff =
            CLAUDE_START +
                textBlock(0, "Partial").substringBefore("event: content_block_stop"),
        errorFrame = event("""{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}"""),
        malformedFrame = "event: content_block_delta\ndata: {\"type\": \n\n",
    )
}

private fun claudeModel(id: String): String =
    """{"type":"model","id":"$id","display_name":"$id","created_at":"2026-01-01T00:00:00Z"}"""

private const val GOOGLE_USAGE =
    """"usageMetadata":{"promptTokenCount":101,"candidatesTokenCount":12,"totalTokenCount":113}"""

private fun candidate(
    parts: String,
    finish: String? = null,
): String {
    val reason = finish?.let { ""","finishReason":"$it"""" }.orEmpty()
    return """{"candidates":[{"content":{"role":"model","parts":[$parts]}$reason,"index":0}],$GOOGLE_USAGE}"""
}

private fun google(): WireFixture =
    WireFixture(
        name = "google",
        provider = AiProvider.GOOGLE,
        model = "gemini-2.5-flash",
        reasoningAssistant = AiReasoningLevel.MEDIUM,
        toolTurn =
            CannedAnswer(
                sse(
                    candidate("""{"text":"Let me "}"""),
                    candidate("""{"text":"look."}"""),
                    candidate(
                        """{"functionCall":{"name":"search_documents","args":{"query":"invoice"}},""" +
                            """"thoughtSignature":"c2lnbmVk"},{"functionCall":{"name":"list_tags","args":{}}}""",
                        finish = "STOP",
                    ),
                ),
                WireFixture.SSE,
            ),
        answerTurn = { text ->
            CannedAnswer(sse(candidate("""{"text":${json(text)}}""", finish = "STOP")), WireFixture.SSE)
        },
        reply = { text -> CannedAnswer(candidate("""{"text":${json(text)}}""", finish = "STOP")) },
        models =
            listOf(
                CannedAnswer("""{"models":[${geminiModel("b")}],"nextPageToken":"p2"}"""),
                CannedAnswer("""{"models":[${geminiModel("a")}]}"""),
            ),
        cutOff = sse(candidate("""{"text":"Partial"}""")),
        errorFrame = sse("""{"error":{"code":503,"message":"The model is overloaded","status":"UNAVAILABLE"}}"""),
        malformedFrame = "data: {\"candidates\": [\n\n",
    )

private fun geminiModel(id: String): String =
    """{"name":"models/$id","version":"1","displayName":"$id","description":"","inputTokenLimit":1,""" +
        """"outputTokenLimit":1,"supportedGenerationMethods":["generateContent"]}"""

private fun ollamaLine(message: String): String =
    """{"model":"qwen3:8b","created_at":"2026-01-01T00:00:00Z","message":$message,"done":false}""" + "\n"

private const val OLLAMA_END =
    """{"model":"qwen3:8b","created_at":"2026-01-01T00:00:00Z","message":{"role":"assistant","content":""},""" +
        """"done":true,"done_reason":"stop","prompt_eval_count":101,"eval_count":12}""" + "\n"

private const val OLLAMA_DETAILS =
    """{"format":"gguf","family":"qwen3","parameter_size":"8B","quantization_level":"Q4"}"""

private fun ollama(): WireFixture =
    WireFixture(
        name = "ollama",
        provider = AiProvider.OLLAMA,
        model = "qwen3:8b",
        reasoningAssistant = AiReasoningLevel.MEDIUM,
        toolTurn =
            CannedAnswer(
                ollamaLine("""{"role":"assistant","content":"","thinking":"Search first."}""") +
                    ollamaLine("""{"role":"assistant","content":"Let me "}""") +
                    ollamaLine("""{"role":"assistant","content":"look."}""") +
                    ollamaLine(
                        """{"role":"assistant","content":"","tool_calls":[""" +
                            """{"function":{"name":"search_documents","arguments":{"query":"invoice"}}},""" +
                            """{"function":{"name":"list_tags","arguments":{}}}]}""",
                    ) + OLLAMA_END,
                WireFixture.NDJSON,
            ),
        answerTurn = { text ->
            CannedAnswer(
                ollamaLine("""{"role":"assistant","content":${json(text)}}""") + OLLAMA_END,
                WireFixture.NDJSON,
            )
        },
        reply = { text ->
            CannedAnswer(OLLAMA_END.replace(""""content":""""", """"content":${json(text)}"""))
        },
        models =
            listOf(
                CannedAnswer("""{"models":[${ollamaModel("b:latest")},${ollamaModel("a:latest")}]}"""),
                CannedAnswer("""{"capabilities":["completion"],"details":$OLLAMA_DETAILS}"""),
                CannedAnswer("""{"capabilities":["completion"],"details":$OLLAMA_DETAILS}"""),
            ),
        cutOff = ollamaLine("""{"role":"assistant","content":"Partial"}"""),
        errorFrame = """{"error":"an error was encountered while running the model"}""" + "\n",
        malformedFrame = "{\"model\": \n",
        streamType = WireFixture.NDJSON,
    )

private fun ollamaModel(name: String): String =
    """{"name":"$name","model":"$name","size":1,"modified_at":"2026-01-01T00:00:00Z","digest":"d",""" +
        """"details":$OLLAMA_DETAILS}"""
