package dev.npn.core.app.aiedit

import dev.npn.core.ai.AiConfig
import dev.npn.core.ai.AiEditRequest
import dev.npn.core.ai.AiFacadeImpl
import dev.npn.core.ai.AiFieldConfig
import dev.npn.core.ai.AiProvider
import dev.npn.core.ai.AiRunBudget
import dev.npn.core.ai.FakeSseGateway
import dev.npn.core.db.FtsDocumentEntity
import dev.npn.core.db.TempIndexDb
import dev.npn.core.db.documentEntity
import dev.npn.core.model.FieldKeys
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test

/**
 * The run cap counts paid calls only, through the real facade: a document the facade answers
 * without asking the endpoint (no OCR text for a field extraction) leaves the cap to the
 * documents that are asked about.
 */
class RunCapPaidCallsTest {
    private val temp = TempIndexDb("npn-run-cap-paid-calls")
    private val db = temp.db

    @AfterTest
    fun tearDown() = temp.close()

    @Test
    fun aDocumentWithoutTextForAFieldRunDoesNotSpendTheCap() =
        runTest {
            val noText = "a".repeat(64)
            val withText = "b".repeat(64)
            db.documentDao().upsertAll(
                listOf(
                    documentEntity(noText, relPath = "no-text.pdf"),
                    documentEntity(withText, relPath = "with-text.pdf"),
                ),
            )
            db.ftsDao().upsertContent(FtsDocumentEntity(docId = withText, content = "Invoice from Acme"))
            val gateway = FakeSseGateway(CHAT_COMPLETION).start()
            val config =
                AiConfig(
                    enabled = true,
                    provider = AiProvider.CUSTOM,
                    baseUrl = gateway.baseUrl,
                    apiKey = "k",
                    model = "m",
                )
            val facade = AiFacadeImpl(db, db.keyValueDao()) { config }
            val budget = AiRunBudget(cap = 1)
            try {
                val outcomes =
                    SuggestionRunner(facade).suggest(
                        docIds = listOf(noText, withText),
                        request = AiEditRequest(fields = listOf(AiFieldConfig(FieldKeys.TITLE))),
                        budget = budget,
                    ) { _, suggestion -> suggestion }

                gateway.requestBodies shouldHaveSize 1
                gateway.requestBodies.single() shouldContain "with-text.pdf"
                outcomes.outcomes.map { it.index } shouldBe listOf(0, 1)
                outcomes.outcomes.all { it.outcome.isSuccess } shouldBe true
                outcomes.capReached shouldBe false
                budget.usedRequests() shouldBe 1
            } finally {
                facade.close()
                gateway.stop()
            }
        }

    private companion object {
        /** One non-streamed chat/completions answer proposing no change. */
        const val CHAT_COMPLETION =
            """{"id":"c","object":"chat.completion","created":0,"model":"m",""" +
                """"choices":[{"index":0,"message":{"role":"assistant","content":"{}"},"finish_reason":"stop"}],""" +
                """"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}"""
    }
}
