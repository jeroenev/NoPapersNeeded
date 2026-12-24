package dev.npn.core.ai

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test

/** Models that refuse a reasoning level, over a local endpoint that refuses it as the real ones do. */
class ReasoningFallbackClientTest {
    private val refusal =
        CannedAnswer(
            """{"error":{"message":"Unrecognized request argument supplied: reasoning_effort"}}""",
            status = 400,
        )
    private val chatReply =
        CannedAnswer("""{"choices":[{"message":{"role":"assistant","content":"Yes"},"finish_reason":"stop"}]}""")
    private val chatStream =
        CannedAnswer(
            """data: {"choices":[{"delta":{"content":"Yes"},"finish_reason":"stop"}]}""" + "\n\ndata: [DONE]\n\n",
            WireFixture.SSE,
        )
    private val tool = ToolSpec("list_tags", "Lists the tags", buildJsonObject { })

    @Test
    fun aRefusedEditIsAskedAgainWithoutTheLevelAndTheRefusalIsRemembered() =
        runTest {
            against(AiProvider.OPENAI) { endpoint, config, client ->
                endpoint.answers += listOf(refusal, chatReply, chatReply)
                repeat(2) { client.reply(edit(config)).message.text shouldBe "Yes" }

                endpoint.levels() shouldContainExactly listOf("\"low\"", null, null)
                val (first, again) = endpoint.requests
                again.body shouldBe JsonObject((first.body as JsonObject) - "reasoning_effort")
            }
        }

    @Test
    fun aRefusedChatIsAskedAgainWithoutTheLevelAndTheRefusalIsRemembered() =
        runTest {
            against(AiProvider.CUSTOM) { endpoint, config, client ->
                endpoint.answers += listOf(refusal.copy(status = 422), chatStream, chatStream)
                repeat(2) {
                    client
                        .stream(chat(config))
                        .toList()
                        .filterIsInstance<AiStreamEvent.TextDelta>()
                        .single()
                        .text shouldBe "Yes"
                }

                endpoint.levels() shouldContainExactly listOf("\"high\"", null, null)
            }
        }

    @Test
    fun theResponsesApiFallsBackToo() =
        runTest {
            against(AiProvider.OPENCODE_GO, "gpt-5.6-luna") { endpoint, config, client ->
                endpoint.answers += refusal
                endpoint.answers +=
                    CannedAnswer(
                        """{"output":[{"type":"message","content":[{"type":"output_text","text":"Yes"}]}]}""",
                    )
                client.reply(edit(config)).message.text shouldBe "Yes"

                endpoint.levels("reasoning") shouldContainExactly listOf("""{"effort":"low"}""", null)
            }
        }

    /** Some of OpenAI's models refuse a level together with tools, and take it without. */
    @Test
    fun aRefusalCountsOnlyForTheSameLevelWithOrWithoutTools() =
        runTest {
            against(AiProvider.OPENAI) { endpoint, config, client ->
                endpoint.answers += listOf(refusal, chatStream, chatReply, chatReply, chatStream)
                client.stream(chat(config)).toList()
                client.reply(AiRequest("system", QUESTION, AiRuntime.chatParams(config)))
                client.reply(edit(config))
                val other = config.copy(reasoningAssistant = AiReasoningLevel.MEDIUM)
                client.stream(chat(other)).toList()

                endpoint.levels() shouldContainExactly listOf("\"high\"", null, "\"high\"", "\"low\"", "\"medium\"")
            }
        }

    @Test
    fun aRefusalForAnotherReasonIsReportedAndNotRemembered() =
        runTest {
            against(AiProvider.OPENAI) { endpoint, config, client ->
                val tooLong = CannedAnswer("""{"error":{"message":"The prompt is too long"}}""", status = 400)
                endpoint.answers += listOf(tooLong, tooLong, tooLong, tooLong, chatReply)
                shouldThrow<AiEndpointException> { client.reply(edit(config)) }.message shouldBe
                    "HTTP 400: The prompt is too long"
                shouldThrow<AiEndpointException> { client.stream(chat(config)).toList() }.message shouldBe
                    "HTTP 400: The prompt is too long"
                client.reply(edit(config))

                endpoint.levels() shouldContainExactly listOf("\"low\"", null, "\"high\"", null, "\"low\"")
            }
        }

    /** Asking again would only repeat these, against a limit or at a price. */
    @Test
    fun otherFailuresAreNotAskedAgain() =
        runTest {
            against(AiProvider.OPENAI) { endpoint, config, client ->
                for (status in listOf(401, 429, 500)) {
                    endpoint.answers += listOf(refusal.copy(status = status), refusal.copy(status = status))
                    shouldThrow<AiEndpointException> { client.reply(edit(config)) }.status shouldBe status
                    shouldThrow<AiEndpointException> { client.stream(chat(config)).toList() }.status shouldBe status
                }
                val brokenOff =
                    CannedAnswer("""data: {"choices":[{"delta":{"content":"Y"}}]}""" + "\n\n", WireFixture.SSE)
                endpoint.answers += brokenOff
                shouldThrow<AiEndpointException> { client.stream(chat(config)).toList() }.status shouldBe null

                endpoint.requests.size shouldBe 7
            }
        }

    @Test
    fun theDefaultLevelSendsNothingAndIsNotAskedAgain() =
        runTest {
            against(AiProvider.OPENAI) { endpoint, config, client ->
                endpoint.answers += refusal
                val byDefault = config.copy(reasoningEdit = AiReasoningLevel.DEFAULT)
                shouldThrow<AiEndpointException> { client.reply(edit(byDefault)) }

                endpoint.levels() shouldContainExactly listOf(null)
            }
        }

    private fun edit(config: AiConfig) = AiRequest("system", QUESTION, AiRuntime.suggestionParams(config))

    private fun chat(config: AiConfig) =
        AiRequest("system", QUESTION, AiRuntime.chatParams(config), tools = listOf(tool))

    /** What each request sent as its level. */
    private fun ScriptedEndpoint.levels(field: String = "reasoning_effort"): List<String?> =
        requests.map { (it.body as JsonObject)[field]?.toString() }

    private suspend fun against(
        provider: AiProvider,
        model: String = "some-model",
        block: suspend (ScriptedEndpoint, AiConfig, AiClient) -> Unit,
    ) {
        val config =
            AiConfig(
                enabled = true,
                provider = provider,
                baseUrl = "http://models.test:9",
                apiKey = "sk-test",
                model = model,
                reasoningAssistant = AiReasoningLevel.HIGH,
            )
        ScriptedEndpoint().use { endpoint ->
            endpoint.transport().use { transport ->
                AiRuntime.build(config, transport).use { block(endpoint, config, it.client) }
            }
        }
    }

    private companion object {
        val QUESTION = listOf(AiMessage.User("Is it?"))
    }
}
