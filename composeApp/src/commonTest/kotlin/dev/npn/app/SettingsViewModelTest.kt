package dev.npn.app

import dev.npn.app.platform.FolderPick
import dev.npn.app.ui.common.uiText
import dev.npn.app.ui.settings.SettingsCategoryId
import dev.npn.core.ai.AiProvider
import dev.npn.core.ai.AiReasoningLevel
import dev.npn.core.model.ViewType
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import no_papers_needed.composeapp.generated.resources.*
import kotlin.test.Test

class SettingsViewModelTest : FakeSessionTest() {
    private fun vm() = settingsVm()

    /**
     * A restored process shows Settings as the user left it: the pane picked on a wide window and
     * the search typed into the list.
     */
    @Test
    fun aRestoredProcessKeepsThePaneAndTheSearch() =
        runTest(dispatcher) {
            val screen = recreatable { settingsVm(settings, session, it) }
            screen.vm.apply {
                pick(SettingsCategoryId.DOCUMENTS)
                searchCategories("field")
            }

            val restored = screen.recreate(this, { model -> combine(model.picked, model.categoryQuery, ::Pair) })
            restored.picked.value shouldBe SettingsCategoryId.DOCUMENTS
            restored.categoryQuery.value shouldBe "field"
        }

    @Test
    fun aWatchedFolderWhoseAccessIsNotKeptLeavesTheOneBeforeAndSaysSo() =
        runTest(dispatcher) {
            settings.updateSettings { it.copy(watchedFolder = "/inbox") }
            val model = vm()
            val messages = collecting(model.messages.map { it.text })

            model.watchedFolderPicked(FolderPick.AccessNotKept)
            advanceUntilIdle()
            settings.settingsFlow.value.watchedFolder shouldBe "/inbox"
            messages shouldContainExactly listOf(uiText(Res.string.common_folder_access_not_kept_watched))

            model.watchedFolderPicked(FolderPick.Location(TREE))
            advanceUntilIdle()
            settings.settingsFlow.value.watchedFolder shouldBe TREE
            messages shouldContainExactly listOf(uiText(Res.string.common_folder_access_not_kept_watched))
        }

    /** A folder in the library holds the library's own files: watching it is refused, and said so. */
    @Test
    fun aWatchedFolderInTheLibraryLeavesTheOneBeforeAndSaysSo() =
        runTest(dispatcher) {
            settings.updateSettings { it.copy(libraryLocation = "/home/lib", watchedFolder = "/inbox") }
            val model = vm()
            val messages = collecting(model.messages.map { it.text })

            model.watchedFolderPicked(FolderPick.Location("/home/lib/scans"))
            advanceUntilIdle()
            model.watchedFolderPicked(FolderPick.Location("/home/lib"))
            advanceUntilIdle()
            settings.settingsFlow.value.watchedFolder shouldBe "/inbox"
            messages shouldContainExactly List(2) { uiText(Res.string.common_folder_in_library_watched) }

            model.watchedFolderPicked(FolderPick.Location("/home/scans"))
            advanceUntilIdle()
            settings.settingsFlow.value.watchedFolder shouldBe "/home/scans"
            messages.size shouldBe 2
        }

    @Test
    fun stateAggregatesAllSettingsFlows() =
        runTest(dispatcher) {
            settings.updateSettings {
                it.copy(
                    libraryLocation = "/home/lib",
                    appLanguage = "nl",
                    ocrLanguage = "nld",
                    defaultViewType = ViewType.GRID,
                    landscapeListColumns = true,
                    aiEnabled = true,
                    aiProvider = AiProvider.OLLAMA,
                    aiBaseUrl = "http://localhost:11434",
                    aiApiKey = "secret",
                    aiModel = "qwen3:8b",
                    aiReasoningAssistant = AiReasoningLevel.MEDIUM,
                    aiReasoningEdit = AiReasoningLevel.NONE,
                    aiMaxTagsPerDoc = 12,
                    aiMaxNewTagsPerDoc = 7,
                )
            }
            val model = vm()
            collecting(model.paneState)
            advanceUntilIdle()
            val s = model.paneState.value.snapshot
            s.libraryLocation shouldBe "/home/lib"
            s.appLanguage shouldBe "nl"
            s.ocrLanguage shouldBe "nld"
            s.defaultViewType shouldBe ViewType.GRID
            s.landscapeListColumns shouldBe true
            s.aiEnabled shouldBe true
            s.aiProvider shouldBe AiProvider.OLLAMA
            s.aiBaseUrl shouldBe "http://localhost:11434"
            s.aiApiKey shouldBe "secret"
            s.aiModel shouldBe "qwen3:8b"
            s.aiReasoningAssistant shouldBe AiReasoningLevel.MEDIUM
            s.aiReasoningEdit shouldBe AiReasoningLevel.NONE
            s.aiMaxTagsPerDoc shouldBe 12
            s.aiMaxNewTagsPerDoc shouldBe 7
        }

    @Test
    fun stateReactsToLaterEmissions() =
        runTest(dispatcher) {
            val model = vm()
            collecting(model.paneState)
            advanceUntilIdle()
            model.paneState.value.snapshot.ocrLanguage shouldBe null
            settings.updateSettings { it.copy(ocrLanguage = "fra") }
            advanceUntilIdle()
            model.paneState.value.snapshot.ocrLanguage shouldBe "fra"
        }

    @Test
    fun editPersistsPlainSettingsThroughRepository() =
        runTest(dispatcher) {
            val model = vm()
            model.edit { it.copy(ocrLanguage = "deu") }
            model.edit { it.copy(defaultViewType = ViewType.GRID) }
            model.edit { it.copy(landscapeListColumns = true) }
            model.edit { it.copy(appLanguage = "nl") }
            advanceUntilIdle()
            val s = settings.settingsFlow.value
            s.ocrLanguage shouldBe "deu"
            s.defaultViewType shouldBe ViewType.GRID
            s.landscapeListColumns shouldBe true
            s.appLanguage shouldBe "nl"
        }

    @Test
    fun clearingLanguageFallsBackToSystem() =
        runTest(dispatcher) {
            val model = vm()
            collecting(model.paneState)
            advanceUntilIdle()
            model.edit { it.copy(appLanguage = "nl") }
            advanceUntilIdle()
            model.paneState.value.snapshot.appLanguage shouldBe "nl"
            model.edit { it.copy(appLanguage = null) }
            advanceUntilIdle()
            model.paneState.value.snapshot.appLanguage shouldBe null
            settings.settingsFlow.value.appLanguage shouldBe null
        }

    private companion object {
        const val TREE = "content://com.example.documents/tree/primary%3AInbox"
    }
}
