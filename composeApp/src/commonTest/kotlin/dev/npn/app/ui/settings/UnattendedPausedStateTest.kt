package dev.npn.app.ui.settings

import dev.npn.core.ai.AiProvider
import dev.npn.core.ai.AiSpendSummary
import dev.npn.core.ai.AiUsageKind
import dev.npn.core.ai.AiUsageTotals
import dev.npn.core.settings.SettingsSnapshot
import io.kotest.matchers.shouldBe
import kotlin.test.Test

/** When the AI pane says the spending limit has paused automatic AI. */
class UnattendedPausedStateTest {
    private val snapshot =
        SettingsSnapshot(
            installationId = "i",
            aiEnabled = true,
            aiProvider = AiProvider.OPENAI,
            aiApiKey = "k",
            aiModel = "gpt-5",
            aiOcrAuto = true,
            aiUnattendedLimitUsd = 10,
        )

    private fun spent(usd: Double?) =
        AiSpendSummary(
            last30Days =
                listOf(
                    AiUsageTotals(
                        provider = "OPENAI",
                        model = "gpt-5",
                        kind = AiUsageKind.OCR,
                        requests = 1,
                        inputTokens = 0,
                        outputTokens = 0,
                        estimatedCostUsd = usd,
                        unpricedRequests = if (usd == null) 1 else 0,
                        estimatedRequests = 0,
                    ),
                ),
        )

    @Test
    fun theLimitReachedWithAutomaticAiOnShowsThePause() {
        AiSettingsState(snapshot = snapshot, spend = spent(10.0)).aiUnattendedPaused shouldBe true
        AiSettingsState(snapshot = snapshot, spend = spent(9.99)).aiUnattendedPaused shouldBe false
    }

    @Test
    fun noPauseIsShownWithoutAutomaticAiOrWithoutALimit() {
        AiSettingsState(snapshot = snapshot.copy(aiOcrAuto = false), spend = spent(50.0)).aiUnattendedPaused shouldBe
            false
        AiSettingsState(snapshot = snapshot.copy(aiUnattendedLimitUsd = 0), spend = spent(50.0))
            .aiUnattendedPaused shouldBe false
    }
}
