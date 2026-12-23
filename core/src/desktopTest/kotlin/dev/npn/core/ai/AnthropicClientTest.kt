package dev.npn.core.ai

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test

class AnthropicClientTest {
    private suspend fun reply(vararg events: String): AiReply {
        val config = AiConfig(enabled = true, provider = AiProvider.ANTHROPIC, apiKey = "k", model = "claude-opus-5-5")
        val body = events.joinToString("") { "data: $it\n\n" }
        return (ScriptedEndpoint.streamed(config, body).last() as AiStreamEvent.Completed).reply
    }

    private fun block(vararg fields: Pair<String, String>) =
        AiPart.Reasoning(JsonObject(fields.associate { (key, value) -> key to JsonPrimitive(value) }))

    /**
     * Every thinking block, the redacted ones and the empty ones of a model that keeps its thinking
     * to itself included, must go back as it came and where it was, or the next request is refused.
     */
    @Test
    fun thinkingBlocksKeepTheirPlaceAndTheirSignature() =
        runTest {
            val reply =
                reply(
                    START,
                    """{"type":"content_block_start","index":0,"content_block":$REDACTED}""",
                    """{"type":"content_block_stop","index":0}""",
                    """{"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""",
                    """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"Look."}}""",
                    THINKING_START,
                    """{"type":"content_block_delta","index":2,"delta":{"type":"signature_delta","signature":"s"}}""",
                    """{"type":"content_block_start","index":3,"content_block":$TOOL}""",
                    """{"type":"message_stop"}""",
                )

            reply.message.parts shouldContainExactly
                listOf(
                    block("type" to "redacted_thinking", "data" to "x"),
                    AiPart.Text("Look."),
                    block("type" to "thinking", "thinking" to "", "signature" to "s"),
                    AiPart.ToolCall("t", "list_tags", "{}"),
                )
        }

    /** The end of the stream repeats the output count, and may leave the input count out. */
    @Test
    fun cachedInputIsCountedAsInput() =
        runTest {
            reply(START, """{"type":"message_delta","usage":{"output_tokens":9}}""", """{"type":"message_stop"}""")
                .usage shouldBe AiTokenUsage(input = 10 + 20 + 30, output = 9)
        }

    private companion object {
        const val START =
            """{"type":"message_start","message":{"usage":{"input_tokens":10,"cache_creation_input_tokens":20,""" +
                """"cache_read_input_tokens":30,"output_tokens":1}}}"""
        const val THINKING_START =
            """{"type":"content_block_start","index":2,""" +
                """"content_block":{"type":"thinking","thinking":"","signature":""}}"""
        const val REDACTED = """{"type":"redacted_thinking","data":"x"}"""
        const val TOOL = """{"type":"tool_use","id":"t","name":"list_tags","input":{}}"""
    }
}
