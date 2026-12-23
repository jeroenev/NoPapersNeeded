package dev.npn.core.ai

import dev.npn.core.db.TempIndexDb
import dev.npn.core.model.FieldKeys
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFails

/**
 * Behaviour of the shipped chat loop: it streams turns, dispatches the library tools
 * against a real (empty) index, and replays each turn into the next request. The client is
 * scripted, so the assertions are about the loop and the requests it assembles — not about any
 * endpoint.
 */
class ChatAgentTest {
    private val temp = TempIndexDb("npn-chat-agent-test")
    private val db = temp.db

    @AfterTest
    fun teardown() = temp.close()

    private fun agent(
        client: AiClient,
        maxIterations: Int = 15,
        tools: List<AiTool> = LibraryAiTools.toolsFor(db, FieldKeys.seedDefinitions()),
    ) = ChatAgent(client, ChatHistoryStore(db.keyValueDao()), tools, AiRequest.NO_PARAMS, "system", maxIterations)

    private fun answer(vararg parts: AiPart) = AiMessage.Assistant(parts.toList())

    private fun call(
        name: String,
        args: String,
        id: String = "call-1",
    ) = AiPart.ToolCall(id, name, args)

    /** The tool calls and results [request] replays. */
    private fun calls(request: AiRequest) =
        request.messages.filterIsInstance<AiMessage.Assistant>().flatMap { it.toolCalls }

    private fun results(request: AiRequest) = request.messages.filterIsInstance<AiMessage.ToolResult>()

    @Test
    fun plainAnswerStreamsTextThenDone() =
        runTest {
            val reply = AiReply(AiMessage.Assistant("Hello"), AiTokenUsage())
            val turn =
                flowOf(
                    AiStreamEvent.TextDelta("Hel"),
                    AiStreamEvent.TextDelta("lo"),
                    AiStreamEvent.Completed(reply),
                )

            agent(ScriptedClient(listOf(turn))).run("hi", "session-1").toList() shouldContainExactly
                listOf(AiChatEvent.TextDelta("Hel"), AiChatEvent.TextDelta("lo"), AiChatEvent.Done("Hello"))
        }

    @Test
    fun answerAfterToolCall() =
        runTest {
            val client =
                ScriptedClient.answering(
                    answer(call("search_documents", "{\"query\":\"tax\"}")),
                    AiMessage.Assistant("Found it"),
                )

            agent(client).run("find tax", "session-1").toList() shouldContainExactly
                listOf(
                    AiChatEvent.ToolCallStarted("search_documents", mapOf("query" to "tax")),
                    AiChatEvent.ToolCallFinished("search_documents", mapOf("query" to "tax"), NO_TAX_MATCH),
                    AiChatEvent.TextDelta("Found it"),
                    AiChatEvent.Done("Found it"),
                )
        }

    /** A tool cancelled under the turn ends the turn; it is not an error to report to the model. */
    @Test
    fun aCancelledToolIsNotReportedAsAToolError() =
        runTest {
            val client =
                ScriptedClient.answering(
                    answer(call("search_documents", "{\"query\":\"tax\"}")),
                    AiMessage.Assistant("Found it"),
                )
            val events = mutableListOf<AiChatEvent>()

            assertFails {
                agent(client, tools = listOf(tool("search_documents") { throw CancellationException("turn stopped") }))
                    .run("find tax", "session-1")
                    .collect { events += it }
            }

            events.filterIsInstance<AiChatEvent.ToolCallFinished>() shouldBe emptyList()
        }

    /** What went wrong with a call is for the model to work around, so the turn goes on. */
    @Test
    fun aCallThatCannotRunIsAnsweredWithWhy() =
        runTest {
            val client =
                ScriptedClient.answering(
                    answer(call("broken", "{}", "a"), call("made_up", "{}", "b"), call("get_document", "[1", "c")),
                    AiMessage.Assistant("Sorry"),
                )
            val tools = LibraryAiTools.toolsFor(db, FieldKeys.seedDefinitions()) + tool("broken") { error("disk full") }

            agent(client, tools = tools).run("q", "session-1").toList().last() shouldBe AiChatEvent.Done("Sorry")

            val outputs = results(client.requests[1]).map { it.output }
            outputs.take(2) shouldContainExactly
                listOf("Error running broken: disk full", "Error: unknown tool \"made_up\".")
            outputs[2].startsWith("Error running get_document: ") shouldBe true
            // The arguments that were no JSON went to the tool as they were, but are not replayed.
            calls(client.requests[1]).map { it.arguments } shouldContainExactly listOf("{}", "{}", "{}")
        }

    private fun tool(
        name: String,
        run: suspend () -> String,
    ): AiTool =
        object : AiTool {
            override val spec = ToolSpec(name, "", AiRequest.NO_PARAMS)

            override suspend fun call(argsJson: String): String = run()
        }

    @Test
    fun multiToolIteration() =
        runTest {
            val client =
                ScriptedClient.answering(
                    answer(call("search_documents", "{\"query\":\"x\"}", "a"), call("list_tags", "{}", "b")),
                    AiMessage.Assistant("done"),
                )
            val events = agent(client).run("q", "session-1").toList()

            events.filterIsInstance<AiChatEvent.ToolCallStarted>().map { it.name } shouldContainExactly
                listOf("search_documents", "list_tags")
            events.last().shouldBeInstanceOf<AiChatEvent.Done>().fullText shouldBe "done"
        }

    @Test
    fun iterationCapEndsWithDone() =
        runTest {
            // Every turn calls a tool again, so the loop only stops at the cap.
            val client = ScriptedClient.answering(*Array(10) { answer(call("list_tags", "{}")) })
            val events = agent(client, maxIterations = 3).run("q", "session-1").toList()

            events.filterIsInstance<AiChatEvent.ToolCallStarted>() shouldContainExactly
                List(3) { AiChatEvent.ToolCallStarted("list_tags", emptyMap()) }
            events.last().shouldBeInstanceOf<AiChatEvent.Done>()
        }

    /**
     * Calls without an id get fallback ids unique in the whole stored conversation: within one
     * response, across the iterations of one turn and across turns, since every turn replays the
     * ones before.
     */
    @Test
    fun fallbackToolCallIdsAreUniqueAcrossIterationsAndTurns() =
        runTest {
            val search = call("search_documents", "{\"query\":\"x\"}", id = "")
            val client =
                ScriptedClient.answering(
                    answer(search, search),
                    answer(search),
                    AiMessage.Assistant("one"),
                    answer(search),
                    AiMessage.Assistant("two"),
                )
            agent(client).run("first", "session-1").toList()
            agent(client).run("second", "session-1").toList()

            val ids = calls(client.requests.last()).map { it.id }
            ids.toSet() shouldHaveSize 4
            results(client.requests.last()).map { it.callId } shouldContainExactly ids
        }

    /**
     * A turn that narrates and then calls two tools is replayed as ONE assistant message, its parts
     * as they came: strict OpenAI-compatible gateways (verified live: DeepSeek via
     * opencode.ai/zen/go) refuse consecutive assistant tool-call messages, and signed reasoning is
     * bound to its place.
     */
    @Test
    fun oneTurnsToolCallsReplayAsASingleGroupedAssistantMessage() =
        runTest {
            val first =
                answer(
                    AiPart.Reasoning(AiRequest.NO_PARAMS),
                    AiPart.Text("Let me look."),
                    call("search_documents", "{\"query\":\"x\"}", "call_a"),
                    call("list_tags", "{}", "call_b"),
                )
            val client = ScriptedClient.answering(first, AiMessage.Assistant("done"))
            agent(client).run("q", "session-1").toList()

            val replay = client.requests[1].messages
            replay.take(2) shouldContainExactly listOf(AiMessage.User("q"), first)
            replay.drop(2).map { (it as AiMessage.ToolResult).callId } shouldContainExactly listOf("call_a", "call_b")
        }

    @Test
    fun theAnswerIsStoredWithoutItsReasoning() =
        runTest {
            val client =
                ScriptedClient.answering(answer(AiPart.Reasoning(AiRequest.NO_PARAMS), AiPart.Text("Hi there")))
            agent(client).run("hi", "session-1").toList()

            ChatHistoryStore(db.keyValueDao()).load("session-1") shouldContainExactly
                listOf(AiMessage.User("hi"), AiMessage.Assistant("Hi there"))
        }

    /**
     * A long session must not re-send every old tool output with each question: the request
     * replays only the latest turns' results in full. The stored history keeps all of them, since
     * the reopened transcript shows them.
     */
    @Test
    fun oldToolResultsAreStubbedInTheRequestButKeptInTheHistory() =
        runTest {
            val output = "r".repeat(2_000)
            val earlier =
                (1..3).flatMap { n ->
                    listOf(
                        AiMessage.User("question $n"),
                        AiMessage.Assistant(listOf(AiPart.ToolCall("call-$n", "search_documents", "{}"))),
                        AiMessage.ToolResult("call-$n", "search_documents", output),
                        AiMessage.Assistant("answer $n"),
                    )
                }
            ChatHistoryStore(db.keyValueDao()).store("session-1", earlier)
            val client = ScriptedClient.answering(AiMessage.Assistant("answer 4"))

            agent(client).run("question 4", "session-1").toList()

            // Sent: the previous turn's result in full, the older two as stubs.
            results(client.requests.single()).map { it.output == output } shouldContainExactly
                listOf(false, false, true)
            // Kept: every result as it was.
            ChatHistoryStore(db.keyValueDao())
                .load("session-1")
                .filterIsInstance<AiMessage.ToolResult>()
                .map { it.output } shouldContainExactly List(3) { output }
        }

    /**
     * A provider that reports no usage is estimated from what was sent, and every call carries the
     * tool schemas as well as the messages: the estimate must count them.
     */
    @Test
    fun theUsageEstimateCountsTheToolSchemasSentWithEveryCall() =
        runTest {
            val usages = mutableListOf<ChatUsageInfo>()
            val client = ScriptedClient.answering(AiMessage.Assistant("hello"))

            agent(client).run("hi", "session-1", onUsage = { usages += it }).toList()

            val schemas =
                LibraryAiTools.toolsFor(db, FieldKeys.seedDefinitions()).sumOf { tool ->
                    tool.spec.description.length
                }
            val messages = "system".length + "hi".length
            usages.single().promptChars shouldBeGreaterThan messages + schemas
        }

    /** A turn the user stops while the answer streams was still paid for; the chat is left as it was. */
    @Test
    fun aTurnStoppedBeforeItsEndIsStillRecorded() =
        runTest {
            val usages = mutableListOf<ChatUsageInfo>()
            val stopped =
                flow {
                    emit(AiStreamEvent.TextDelta("partial"))
                    throw CancellationException("stopped")
                }
            val agent = agent(ScriptedClient(listOf(stopped)))

            assertFails { agent.run("hi", "session-1", onUsage = { usages += it }).toList() }

            val usage = usages.single()
            usage.reported shouldBe null
            usage.answerChars shouldBe "partial".length
            ChatHistoryStore(db.keyValueDao()).has("session-1") shouldBe false
        }

    /** A call the endpoint refused before answering (a 429) was not paid for, so nothing is recorded. */
    @Test
    fun aCallRefusedBeforeItStreamsIsNotRecorded() =
        runTest {
            val usages = mutableListOf<ChatUsageInfo>()
            val refused = flow<AiStreamEvent> { error("429 Too Many Requests") }
            val agent = agent(ScriptedClient(listOf(refused)))

            assertFails { agent.run("hi", "session-1", onUsage = { usages += it }).toList() }

            usages shouldBe emptyList()
        }

    private companion object {
        /** What the real `search_documents` tool answers for "tax" against an empty index. */
        const val NO_TAX_MATCH = "No documents match \"tax\". Try fewer or different terms."
    }
}
