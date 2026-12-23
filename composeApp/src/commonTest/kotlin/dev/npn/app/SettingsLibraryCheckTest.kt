package dev.npn.app

import androidx.lifecycle.viewModelScope
import dev.npn.app.ui.common.uiText
import dev.npn.app.ui.settings.LibrarySettingsViewModel
import dev.npn.core.app.LibraryVerificationProblem
import dev.npn.core.app.LibraryVerificationProgress
import dev.npn.core.app.LibraryVerificationReport
import dev.npn.core.app.VerificationPhase
import dev.npn.core.app.VerificationProblemKind
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import no_papers_needed.composeapp.generated.resources.*
import kotlin.test.Test

/** The library check as the Library settings pane drives it: progress, a result, cancel and failure. */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsLibraryCheckTest : FakeSessionTest() {
    private fun TestScope.vm(): LibrarySettingsViewModel = librarySettingsVm(session).also { collecting(it.state) }

    private fun report(): LibraryVerificationReport =
        LibraryVerificationReport(
            startedAt = 1_000,
            durationMillis = 20,
            documentsChecked = 2,
            objectsChecked = 3,
            problems =
                listOf(
                    LibraryVerificationProblem(
                        kind = VerificationProblemKind.DOCUMENT_MISSING,
                        docId = "a".repeat(64),
                        fileName = "Invoice.pdf",
                        relPath = "Invoice.pdf",
                    ),
                ),
        )

    @Test
    fun aCheckReportsProgressAndThenItsResult() =
        runTest(dispatcher) {
            val model = vm()
            val progress = LibraryVerificationProgress(VerificationPhase.DOCUMENTS, 1, 2)
            session.maintenance.verifyProgress = listOf(progress)
            session.maintenance.verificationReport = report()

            model.verifyLibrary()
            advanceUntilIdle()

            session.maintenance.verificationRuns shouldBe 1
            val state = model.state.value.verification
            state.running shouldBe false
            state.progress.shouldBeNull()
            state.report shouldBe session.maintenance.verificationReport
        }

    @Test
    fun aCheckOutlivesTheScreenThatStartedItAndItsResultWaitsForTheNext() =
        runTest(dispatcher) {
            val gate = CompletableDeferred<Unit>()
            session.maintenance.verifyGate = gate
            session.maintenance.verificationReport = report()
            val first = vm()
            first.verifyLibrary()
            runCurrent()
            // The screen goes away, as navigating off settings clears its viewmodel.
            first.viewModelScope.cancel()

            gate.complete(Unit)
            advanceUntilIdle()
            val next = vm()
            advanceUntilIdle()

            session.maintenance.verificationRuns shouldBe 1
            next.state.value.verification.report shouldBe session.maintenance.verificationReport
        }

    @Test
    fun cancellingARunDropsItsProgressAndSaysSo() =
        runTest(dispatcher) {
            val model = vm()
            val gate = CompletableDeferred<Unit>()
            session.maintenance.verifyGate = gate
            val messages = collecting(model.messages.map { it.text })

            model.verifyLibrary()
            runCurrent()
            model.state.value.verification.running shouldBe true

            model.cancelLibraryVerification()
            advanceUntilIdle()

            model.state.value.verification.running shouldBe false
            model.state.value.verification.report
                .shouldBeNull()
            messages shouldBe listOf(uiText(Res.string.common_settings_verify_cancelled))
            gate.complete(Unit)
        }

    @Test
    fun aFailedRunIsReportedAndLeavesNoReport() =
        runTest(dispatcher) {
            val screen = settingsVm(session = session)
            val model = librarySettingsVm(session, sink = screen.sink).also { collecting(it.state) }
            session.maintenance.verifyFailure = { error("library is on fire") }
            val messages = collecting(model.messages.map { it.text })

            model.verifyLibrary()
            advanceUntilIdle()

            model.state.value.verification.running shouldBe false
            model.state.value.verification.report
                .shouldBeNull()
            messages.single() shouldBe failure(Res.string.common_settings_verify_failed, "library is on fire")
        }

    /** A check goes on after its pane is left: one that fails is said whichever pane is open by then. */
    @Test
    fun aRunThatFailsWithoutItsPaneOpenIsReported() =
        runTest(dispatcher) {
            val screen = settingsVm(session = session)
            val messages = collecting(screen.messages.map { it.text })
            session.maintenance.verifyFailure = { error("library is on fire") }

            session.maintenance.startVerification()
            advanceUntilIdle()

            messages.single() shouldBe failure(Res.string.common_settings_verify_failed, "library is on fire")
        }

    @Test
    fun dismissingTheResultKeepsThePaneButDropsTheDialog() =
        runTest(dispatcher) {
            val model = vm()
            session.maintenance.verificationReport = report()

            model.verifyLibrary()
            advanceUntilIdle()
            model.state.value.verification.report shouldBe session.maintenance.verificationReport

            model.dismissLibraryVerification()
            advanceUntilIdle()
            model.state.value.verification.report
                .shouldBeNull()
            model.state.value.verification.running shouldBe false
        }

    @Test
    fun copyingTheOpenReportSaysSoWhereTheUserIsLooking() =
        runTest(dispatcher) {
            session.maintenance.verificationReport = report()
            val copied = mutableListOf<String>()
            val modelWithCopy = librarySettingsVm(session, copy = { copied += it })
            collecting(modelWithCopy.state)

            modelWithCopy.verifyLibrary()
            advanceUntilIdle()
            modelWithCopy.copyLibraryVerificationReport("a report")
            advanceUntilIdle()

            copied shouldBe listOf("a report")
            modelWithCopy.state.value.verification.reportCopied shouldBe true
        }

    @Test
    fun aFailedCopyIsReportedInsteadOfClaimingTheReportWasCopied() =
        runTest(dispatcher) {
            session.maintenance.verificationReport = report()
            val model = librarySettingsVm(session, copy = { error("clipboard closed") })
            collecting(model.state)
            val messages = collecting(model.messages.map { it.text })

            model.copyLibraryVerificationReport("a report")
            advanceUntilIdle()

            messages.single() shouldBe failure(Res.string.common_settings_verify_copy_failed, "clipboard closed")
            model.state.value.verification.reportCopied shouldBe false
        }

    @Test
    fun cancellingBeforeTheJobEverStartsStillClearsTheProgress() =
        runTest(dispatcher) {
            val model = vm()
            val gate = CompletableDeferred<Unit>()
            session.maintenance.verifyGate = gate

            model.verifyLibrary()
            // No runCurrent(): the job exists but has not run its body yet.
            model.cancelLibraryVerification()

            model.state.value.verification.running shouldBe false
            model.state.value.verification.progress
                .shouldBeNull()
            gate.complete(Unit)
        }

    @Test
    fun aSecondStartWhileOneRunsDoesNotStartAnother() =
        runTest(dispatcher) {
            val model = vm()
            val gate = CompletableDeferred<Unit>()
            session.maintenance.verifyGate = gate

            model.verifyLibrary()
            runCurrent()
            model.verifyLibrary()
            runCurrent()

            session.maintenance.verificationRuns shouldBe 1
            gate.complete(Unit)
            advanceUntilIdle()
            model.state.value.verification.report
                ?.problems
                .orEmpty()
                .shouldBeEmpty()
        }
}
