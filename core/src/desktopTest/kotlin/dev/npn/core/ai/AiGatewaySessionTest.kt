package dev.npn.core.ai

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/** The OpenCode Go gateway refuses a request without an `x-opencode-session` header. */
class AiGatewaySessionTest {
    @Test
    fun everyRequestReportsItsConversationOrOneStableIdWithout() =
        runTest {
            val config = AiConfig(enabled = true, provider = AiProvider.OPENCODE_GO, apiKey = "unused", model = "kimi")
            val reply = CannedAnswer("""{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}""")
            ScriptedEndpoint().use { endpoint ->
                endpoint.answers += List(4) { reply }
                endpoint.transport().use { transport ->
                    AiRuntime.build(config, transport).use { runtime ->
                        for (conversation in listOf(null, "chat-42", "chat-42", null)) {
                            runtime.client.reply(
                                AiRequest("system", listOf(AiMessage.User("hi")), conversation = conversation),
                            )
                        }
                    }
                }
                val sent = endpoint.requests.map { it.headers["x-opencode-session"] }

                // Both turns of one conversation report that conversation, not the fallback.
                sent[1] shouldBe "chat-42"
                sent[2] shouldBe "chat-42"
                // Conversation-less requests still carry a header, and one stable one per client.
                sent[0] shouldNotBe null
                sent[0] shouldNotBe "chat-42"
                sent[3] shouldBe sent[0]
            }
        }
}
