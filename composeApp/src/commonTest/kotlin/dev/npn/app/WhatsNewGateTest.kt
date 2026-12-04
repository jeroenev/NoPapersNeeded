package dev.npn.app

import dev.npn.app.ui.whatsnew.WhatsNewGateViewModel
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

class WhatsNewGateTest : MainDispatcherTest() {
    @Test
    fun theNotesShowOnlyForANewVersionWithNotesOfItsOwn() =
        runTest(dispatcher) {
            val cases =
                listOf(
                    Case("a fresh install records, shows nothing", null, "1.0.0", "1.0.0", false, recorded = "1.0.0"),
                    Case("a library sees the first notes", null, "1.0.0", "1.0.0", true, "/library"),
                    Case("the same version shows nothing", "1.0.0", "1.0.0", "1.0.0", false, recorded = "1.0.0"),
                    // Notes left over from an earlier version are not this version's news: nothing pops up.
                    Case("a version without notes of its own", "1.0.0", "1.1.0", "1.0.0", false),
                    Case("unreadable notes show nothing", "1.0.0", "1.1.0", null, false),
                )
            for (case in cases) {
                val settings = FakeSettingsRepository()
                settings.edit { it.copy(lastSeenVersion = case.lastSeen, libraryLocation = case.library) }
                val gate = WhatsNewGateViewModel(settings, currentVersion = case.current, notesVersion = { case.notes })
                advanceUntilIdle()

                withClue(case.name) {
                    gate.show.value shouldBe case.show
                    case.recorded?.let { settings.settings.first().lastSeenVersion shouldBe it }
                }
            }
        }

    @Test
    fun aVersionChangeShowsTheNotesOnce() =
        runTest(dispatcher) {
            val settings = FakeSettingsRepository()
            settings.edit { it.copy(lastSeenVersion = "1.0.0") }

            val gate = WhatsNewGateViewModel(settings, currentVersion = "1.1.0", notesVersion = { "1.1.0" })
            advanceUntilIdle()
            gate.show.value shouldBe true

            gate.dismiss()
            advanceUntilIdle()
            gate.show.value shouldBe false
            settings.settings.first().lastSeenVersion shouldBe "1.1.0"
        }

    private data class Case(
        val name: String,
        val lastSeen: String?,
        val current: String,
        val notes: String?,
        val show: Boolean,
        val library: String? = null,
        /** The last-seen version recorded afterwards, where the case checks it. */
        val recorded: String? = null,
    )
}
