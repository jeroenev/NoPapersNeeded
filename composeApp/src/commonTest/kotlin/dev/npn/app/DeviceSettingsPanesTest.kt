package dev.npn.app

import dev.npn.app.platform.FolderPick
import dev.npn.app.ui.common.uiText
import dev.npn.app.ui.settings.AppearanceSettingsViewModel
import dev.npn.core.model.ViewType
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import no_papers_needed.composeapp.generated.resources.*
import kotlin.test.Test

/** The two settings panes that only change this device's settings: Import and Appearance. */
class DeviceSettingsPanesTest : FakeSessionTest() {
    @Test
    fun aWatchedFolderWhoseAccessIsNotKeptLeavesTheOneBeforeAndSaysSo() =
        runTest(dispatcher) {
            settings.updateSettings { it.copy(watchedFolder = "/inbox") }
            val model = importSettingsVm(settings)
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
            val model = importSettingsVm(settings)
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
    fun stateReactsToLaterEmissions() =
        runTest(dispatcher) {
            val model = importSettingsVm(settings)
            collecting(model.snapshot)
            advanceUntilIdle()
            model.snapshot.value.ocrLanguage shouldBe null
            settings.updateSettings { it.copy(ocrLanguage = "fra") }
            advanceUntilIdle()
            model.snapshot.value.ocrLanguage shouldBe "fra"
        }

    @Test
    fun editPersistsPlainSettingsThroughRepository() =
        runTest(dispatcher) {
            val model = importSettingsVm(settings)
            val appearance = AppearanceSettingsViewModel(settings)
            model.edit { it.copy(ocrLanguage = "deu") }
            appearance.edit { it.copy(defaultViewType = ViewType.GRID) }
            appearance.edit { it.copy(landscapeListColumns = true) }
            appearance.edit { it.copy(appLanguage = "nl") }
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
            val appearance = AppearanceSettingsViewModel(settings)
            advanceUntilIdle()
            appearance.edit { it.copy(appLanguage = "nl") }
            advanceUntilIdle()
            appearance.snapshot.value.appLanguage shouldBe "nl"
            appearance.edit { it.copy(appLanguage = null) }
            advanceUntilIdle()
            appearance.snapshot.value.appLanguage shouldBe null
            settings.settingsFlow.value.appLanguage shouldBe null
        }

    @Test
    fun thePanesShowTheDevicesSettings() =
        runTest(dispatcher) {
            settings.updateSettings {
                it.copy(
                    appLanguage = "nl",
                    ocrLanguage = "nld",
                    defaultViewType = ViewType.GRID,
                    landscapeListColumns = true,
                )
            }

            importSettingsVm(settings).snapshot.value.ocrLanguage shouldBe "nld"
            val s = AppearanceSettingsViewModel(settings).snapshot.value
            s.appLanguage shouldBe "nl"
            s.defaultViewType shouldBe ViewType.GRID
            s.landscapeListColumns shouldBe true
        }

    private companion object {
        const val TREE = "content://com.example.documents/tree/primary%3AInbox"
    }
}
