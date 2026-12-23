package dev.npn.core.ai

import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import kotlin.test.Test

class UsableToolCallsTest {
    private fun usable(vararg calls: AiPart.ToolCall) = AiMessage.Assistant(calls.toList()).withUsableCalls().toolCalls

    @Test
    fun blankToolNamesAreNotDispatchable() {
        usable(AiPart.ToolCall("call-1", "", "{}"), AiPart.ToolCall("call-2", "   ", "{}")) shouldBe emptyList()
    }

    @Test
    fun validToolCallsAreTrimmedAndGetFallbackIds() {
        val calls =
            usable(AiPart.ToolCall("", " search_documents ", "{}"), AiPart.ToolCall(" ", "search_documents", "{}"))

        calls.map { it.name }.distinct() shouldBe listOf("search_documents")
        calls.forEach { it.id shouldStartWith "call_" }
        calls.map { it.id }.toSet() shouldHaveSize 2
    }
}
