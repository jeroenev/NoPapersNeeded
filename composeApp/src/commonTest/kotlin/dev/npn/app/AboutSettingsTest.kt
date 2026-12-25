package dev.npn.app

import dev.npn.app.ui.diagnostics.ProblemReportState
import dev.npn.app.ui.settings.TextSetting
import dev.npn.core.app.LibraryDiagnostics
import dev.npn.core.diagnostics.Diagnostics
import dev.npn.core.util.NpnLog
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import no_papers_needed.composeapp.generated.resources.*
import kotlin.test.Test

/** The About settings pane's problem report. */
class AboutSettingsTest : FakeSessionTest() {
    @Test
    fun reportingAProblemBuildsAReadyBundleAndClearsItOnceHandedOff() =
        runTest(dispatcher) {
            session.maintenance.diagnosticsValue = LibraryDiagnostics(liveDocuments = 3, tags = 2, journalObjects = 9)
            val model = aboutSettingsVm(settings, session, settingsVm(), dispatcher)
            collecting(model.problemReporter.state)
            advanceUntilIdle()

            model.problemReporter.reportProblem()
            advanceUntilIdle()

            val ready = model.problemReporter.state.value as ProblemReportState.Ready
            ready.fileName shouldBe "npn-diagnostics-${BuildInfo.VERSION}.txt"
            ready.text shouldContain "Documents: 3"
            ready.text shouldContain "Journal objects: 9"
            ready.issueUrl shouldContain Diagnostics.ISSUE_BASE

            model.problemReporter.problemReportHandled()
            advanceUntilIdle()
            model.problemReporter.state.value shouldBe ProblemReportState.Idle
        }

    /**
     * A broken library is what a report is often for: counting it fails, and the bundle still
     * comes, without the library's section and with the log that says why.
     */
    @Test
    fun aLibraryThatCannotBeCountedStillGivesABundle() =
        runTest(dispatcher) {
            session.maintenance.failDiagnostics = { throw IllegalStateException("journal unreadable") }
            val logged = mutableListOf<String>()
            session.log = NpnLog { _, message, _ -> logged += message }
            val model = aboutSettingsVm(settings, session, settingsVm(), dispatcher)
            collecting(model.problemReporter.state)
            advanceUntilIdle()

            model.problemReporter.reportProblem()
            advanceUntilIdle()

            val ready = model.problemReporter.state.value as ProblemReportState.Ready
            ready.text shouldContain "Version: ${BuildInfo.VERSION}"
            ready.text shouldNotContain "## Library"
            ready.text shouldContain "## Cloud sync"
            logged shouldContainExactly listOf("Collecting the library counts for a problem report failed")
        }

    @Test
    fun failedReportSaveShowsTheReasonAndAllowsRetry() =
        runTest(dispatcher) {
            val model = aboutSettingsVm(settings, session, settingsVm(), dispatcher)
            collecting(model.problemReporter.state)
            val messages = collecting(model.messages.map { it.text })
            model.problemReporter.reportProblem()
            advanceUntilIdle()

            model.problemReporter.problemReportFailed(IllegalStateException("disk full"))
            advanceUntilIdle()
            model.problemReporter.state.value shouldBe ProblemReportState.Idle
            messages shouldContainExactly listOf(failure(Res.string.common_settings_report_problem_failed, "disk full"))

            model.problemReporter.reportProblem()
            advanceUntilIdle()
            (model.problemReporter.state.value is ProblemReportState.Ready) shouldBe true
        }

    /** The keyring's prompt is unanswered, or hidden: a report does not wait for it. */
    @Test
    fun aReportDoesNotWaitForALockedKeyring() =
        runTest(dispatcher) {
            settings.keyGate = CompletableDeferred()
            val model = aboutSettingsVm(settings, session, settingsVm(), dispatcher)
            collecting(model.problemReporter.state)

            model.problemReporter.reportProblem()
            advanceUntilIdle()

            (model.problemReporter.state.value is ProblemReportState.Ready) shouldBe true
        }

    /** A key typed into the AI pane and not saved yet is a secret already: the log may quote it. */
    @Test
    fun aReportNamesTheModelAndScrubsTheKeyAsTyped() =
        runTest(dispatcher) {
            val screen = settingsVm()
            val ai = aiSettingsVm(settings, screen)
            val line = "2026-11-22T10:01:00Z WARN Asking the endpoint with hunter2-typed failed"
            val about = aboutSettingsVm(settings, session, screen, dispatcher, readLog = { line })

            ai.type(TextSetting.AI_API_KEY, "hunter2-typed")
            ai.type(TextSetting.AI_MODEL, "typed-model")
            about.problemReporter.reportProblem()
            runCurrent()

            settings.settings.value.aiApiKey shouldBe ""
            val text = (about.problemReporter.state.value as ProblemReportState.Ready).text
            text shouldContain "typed-model"
            text shouldContain "WARN Asking the endpoint with"
            text shouldNotContain "hunter2-typed"
        }
}
