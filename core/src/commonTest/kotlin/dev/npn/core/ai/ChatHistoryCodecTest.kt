package dev.npn.core.ai

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.serialization.SerializationException
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** The stored chat format. Never edit [VERSION_1]: chats stored like that are on users' devices. */
class ChatHistoryCodecTest {
    private val conversation =
        listOf(
            AiMessage.User("Which \"tax\" letters?"),
            AiMessage.Assistant(
                listOf(
                    AiPart.Text("Let me search."),
                    AiPart.ToolCall("call_a", "search_documents", """{"query":"tax"}"""),
                ),
            ),
            AiMessage.ToolResult("call_a", "search_documents", "- [doc:abc] €"),
            AiMessage.Assistant("One letter."),
        )

    @Test
    fun versionOneIsWrittenAndReadExactly() {
        ChatHistoryCodec.encode(conversation) shouldBe VERSION_1
        ChatHistoryCodec.decode(VERSION_1) shouldContainExactly conversation
    }

    @Test
    fun aResponseWithNothingInItIsNotStored() {
        ChatHistoryCodec.encode(conversation + AiMessage.Assistant(emptyList())) shouldBe VERSION_1
    }

    /** Refused rather than read as less than was stored: the next turn would store over the rest. */
    @Test
    fun whatThisBuildDoesNotKnowIsRefused() {
        listOf(
            VERSION_1.replace(""""version":1""", """"version":2"""),
            VERSION_1.replace(""""version":1,""", ""),
            VERSION_1.replace(""""type":"tool_result"""", """"type":"tool_image""""),
            VERSION_1.replace(""""type":"tool_call"""", """"type":"image""""),
            "{}",
            "null",
            "",
        ).forEach { assertFailsWith<SerializationException>(it) { ChatHistoryCodec.decode(it) } }
    }

    private companion object {
        const val VERSION_1 =
            """{"version":1,"messages":[""" +
                """{"type":"user","text":"Which \"tax\" letters?"},""" +
                """{"type":"assistant","parts":[{"type":"text","text":"Let me search."},""" +
                """{"type":"tool_call","id":"call_a","name":"search_documents",""" +
                """"arguments":"{\"query\":\"tax\"}"}]},""" +
                """{"type":"tool_result","callId":"call_a","tool":"search_documents","output":"- [doc:abc] €"},""" +
                """{"type":"assistant","parts":[{"type":"text","text":"One letter."}]}]}"""
    }
}
