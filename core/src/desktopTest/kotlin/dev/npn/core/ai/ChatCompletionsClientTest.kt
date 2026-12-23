package dev.npn.core.ai

import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import kotlin.test.Test

/** What becomes of the frames servers send that OpenAI's documentation does not have. */
class ChatCompletionsClientTest {
    private fun config(baseUrl: String) =
        AiConfig(enabled = true, provider = AiProvider.CUSTOM, baseUrl = baseUrl, model = "m")

    private suspend fun stream(vararg frames: String): List<AiStreamEvent> =
        ScriptedEndpoint.streamed(config("http://models.test"), frames.joinToString("") { "$it\n\n" })

    private suspend fun reply(vararg frames: String): AiReply =
        (stream(*frames).last() as AiStreamEvent.Completed).reply

    private fun delta(fields: String) = """data: {"choices":[{"index":0,"delta":{$fields}}]}"""

    /** Neither a gateway's own frames nor keep-alives are part of the answer, nor do they end it. */
    @Test
    fun framesThatAreNoPartOfTheAnswerAreSkipped() =
        runTest {
            val extras =
                listOf(
                    // What the opencode.ai/zen/go gateway appends.
                    """data: {"choices":[],"x-opencode-type":"inference-cost","cost":"0.00008246"}""",
                    """data: {"cost":"0"}""",
                    """data: {"choices":[],"error":null}""",
                    ": OPENROUTER PROCESSING",
                    "event: ping",
                )
            for (extra in extras) {
                withClue(extra) {
                    reply(extra, delta("\"content\":\"hi\""), extra, FINISH, extra, DONE).message shouldBe
                        AiMessage.Assistant("hi")
                }
            }
        }

    /**
     * LiteLLM and vLLM end a stream that failed mid-way with an error chunk and no choices; it must
     * fail the turn with the server's text, not pass for an empty frame.
     */
    @Test
    fun anInBandErrorChunkFailsWithTheServersText() =
        runTest {
            val cases =
                mapOf(
                    """{"error":{"message":"upstream timed out","type":"server_error","code":504}}""" to
                        "upstream timed out",
                    """{"error":"overloaded"}""" to "overloaded",
                    // OpenRouter's has a choice too.
                    """{"error":{"message":"gone"},"choices":[{"delta":{"content":""},"finish_reason":"error"}]}""" to
                        "gone",
                )
            for ((chunk, message) in cases) {
                withClue(chunk) {
                    val text = delta("\"content\":\"hi\"")
                    shouldThrow<AiEndpointException> { stream(text, "data: $chunk") }.message shouldBe message
                    // Nor after the answer said it was finished.
                    shouldThrow<AiEndpointException> { stream(text, FINISH, "data: $chunk", DONE) }
                        .message shouldBe message
                }
            }
        }

    /** Half an answer must not pass for a whole one; a frame after the whole one cannot spoil it. */
    @Test
    fun onlyAFinishedAnswerIsAnAnswer() =
        runTest {
            val text = delta("\"content\":\"hi\"")
            val broken = "data: {\"choices\": ["

            shouldThrow<AiEndpointException> { stream(text) }
            shouldThrow<AiEndpointException> { stream(text, broken, FINISH, DONE) }
            // Not every server sends both ends.
            reply(text, FINISH).message shouldBe AiMessage.Assistant("hi")
            reply(text, DONE).message shouldBe AiMessage.Assistant("hi")
            reply(text, FINISH, broken).message shouldBe AiMessage.Assistant("hi")
        }

    /** Some servers send each call whole, without an index or with the same one for all of them. */
    @Test
    fun parallelCallsAreToldApartHoweverTheyAreNumbered() =
        runTest {
            val expected = listOf(AiPart.ToolCall("a", "one", """{"x":1}"""), AiPart.ToolCall("b", "two", "{}"))
            val streams =
                mapOf(
                    "indexed, in pieces" to
                        listOf(
                            """{"index":0,"id":"a","function":{"name":"one","arguments":""}}""",
                            """{"index":0,"function":{"arguments":"{\"x\""}}""",
                            """{"index":1,"id":"b","function":{"name":"two","arguments":"{}"}}""",
                            """{"index":0,"function":{"arguments":":1}"}}""",
                        ),
                    "all numbered 0" to
                        listOf(
                            """{"index":0,"id":"a","function":{"name":"one","arguments":"{\"x\":1}"}}""",
                            """{"index":0,"id":"b","function":{"name":"two","arguments":"{}"}}""",
                        ),
                    "not numbered, arguments as an object" to
                        listOf(
                            """{"id":"a","function":{"name":"one","arguments":{"x":1}}}""",
                            """{"id":"b","function":{"name":"two","arguments":{}}}""",
                        ),
                )
            for ((name, pieces) in streams) {
                withClue(name) {
                    val frames = pieces.map { delta("\"tool_calls\":[$it]") }
                    reply(*frames.toTypedArray(), FINISH, DONE).message.toolCalls shouldContainExactly expected
                }
            }
        }

    /** Mistral's models think inside `content`: never shown, and sent back in the same form. */
    @Test
    fun thinkingInsideTheContentIsReplayedButNotShown() =
        runTest {
            val thinking = """{"type":"thinking","thinking":[{"type":"text","text":"Hm"}]}"""
            val events =
                stream(
                    delta("\"content\":[$thinking]"),
                    delta("\"content\":[$thinking]"),
                    delta("\"content\":[{\"type\":\"text\",\"text\":\"hi\"}]"),
                    delta("\"content\":\"!\""),
                    FINISH,
                    DONE,
                )

            events.filterIsInstance<AiStreamEvent.TextDelta>().joinToString("") { it.text } shouldBe "hi!"
            val message = (events.last() as AiStreamEvent.Completed).reply.message
            message.text shouldBe "hi!"
            message.parts
                .filterIsInstance<AiPart.Reasoning>()
                .single()
                .replay
                .toString() shouldBe
                """{"content":[{"type":"thinking","thinking":[{"type":"text","text":"HmHm"}]}]}"""
        }

    /** The text shows as it is written, and the user can stop the answer: nothing waits for its end. */
    @Test
    fun textArrivesWhileTheAnswerIsStillBeingWrittenAndCanBeStopped() =
        runTest {
            val stopped = CountDownLatch(1)
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/") { exchange ->
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.write("${delta("\"content\":\"hi\"")}\n\n".toByteArray())
                exchange.responseBody.flush()
                // The rest never comes, for as long as the client would wait.
                stopped.await()
                exchange.close()
            }
            server.start()
            try {
                AiRuntime.build(config("http://127.0.0.1:${server.address.port}")).use { runtime ->
                    val answer = runtime.client.stream(AiRequest("system", listOf(AiMessage.User("hi"))))
                    answer.first() shouldBe AiStreamEvent.TextDelta("hi")
                }
            } finally {
                stopped.countDown()
                server.stop(0)
            }
        }

    private companion object {
        const val DONE = "data: [DONE]"
        const val FINISH = """data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}"""
    }
}
