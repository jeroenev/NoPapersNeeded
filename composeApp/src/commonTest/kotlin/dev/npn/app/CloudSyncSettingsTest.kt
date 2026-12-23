package dev.npn.app

import androidx.lifecycle.ViewModelStore
import dev.npn.app.ui.settings.CloudOAuthApps
import dev.npn.app.ui.settings.CloudSetupState
import dev.npn.app.ui.settings.CloudSyncSettingsViewModel
import dev.npn.app.ui.settings.FolderProblem
import dev.npn.core.sync.CloudSyncConfig
import dev.npn.core.sync.ConflictKind
import dev.npn.core.sync.FolderContents
import dev.npn.core.sync.OAuthStatus
import dev.npn.core.sync.RcloneOption
import dev.npn.core.sync.RcloneProvider
import dev.npn.core.sync.SetupFailure
import dev.npn.core.sync.SetupStep
import dev.npn.core.sync.SyncConflict
import dev.npn.core.sync.SyncFailure
import dev.npn.core.sync.SyncHealth
import dev.npn.core.sync.SyncOutcome
import dev.npn.core.sync.SyncReport
import dev.npn.core.sync.SyncRunSummary
import dev.npn.core.sync.SyncStatus
import dev.npn.core.sync.TransportAvailability
import dev.npn.core.testing.doc
import dev.npn.core.testing.listItem
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import no_papers_needed.composeapp.generated.resources.*
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

/**
 * The Cloud sync settings pane ([CloudSyncSettingsViewModel]): probing the transfer engine, the
 * library's own remote and schedule, the setup wizard and asking for a pass, all against
 * [FakeSyncFacade].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CloudSyncSettingsTest : FakeSessionTest() {
    private val setup = FakeCloudSetup()

    /** A viewmodel over [session] whose pane state is collected, as the screen collects it. */
    private fun TestScope.vm(oauthApps: CloudOAuthApps = CloudOAuthApps.NONE): CloudSyncSettingsViewModel =
        cloudSyncSettingsVm(session, oauthApps).also { collecting(it.state) }

    /** A [vm] whose library sets up a cloud remote through [setup]; without one the wizard is unavailable. */
    private fun TestScope.wizardVm(oauthApps: CloudOAuthApps = CloudOAuthApps.NONE): CloudSyncSettingsViewModel {
        session.sync.setup = setup
        return vm(oauthApps)
    }

    /** Open the wizard and choose [provider], sending its form when [submit]; the caller runs what follows. */
    private fun TestScope.choose(
        model: CloudSyncSettingsViewModel,
        provider: RcloneProvider,
        submit: Boolean = true,
    ) {
        model.cloud.start()
        advanceUntilIdle()
        model.cloud.chooseProvider(provider)
        if (submit) model.cloud.submit()
    }

    @Test
    fun onlyTheLatestProbeMayAnswer() =
        runTest(dispatcher) {
            val model = vm()
            val gate = CompletableDeferred<Unit>()

            // A probe for a half-typed path that never comes back...
            session.sync.availabilityGate = gate
            model.probeTransport()
            runCurrent()
            session.sync.probes shouldBe 1
            model.state.value.transport
                .shouldBeNull()

            // ...and the one for the finished path, which answers straight away.
            session.sync.availabilityGate = null
            session.sync.availability = TransportAvailability.Available("v1.70")
            model.probeTransport()
            advanceUntilIdle()
            model.state.value.transport shouldBe TransportAvailability.Available("v1.70")

            // The stale probe finishing late must not write over that answer.
            session.sync.availability = TransportAvailability.NotInstalled("/half/typed")
            gate.complete(Unit)
            advanceUntilIdle()
            model.state.value.transport shouldBe TransportAvailability.Available("v1.70")
            session.sync.probes shouldBe 2
        }

    @Test
    fun aThrowingFacadeEndsAsAFailedOutcomeInsteadOfACrash() =
        runTest(dispatcher) {
            val model = vm()
            session.sync.syncNowFailure = IllegalStateException("engine exploded")

            model.syncNow()
            advanceUntilIdle()

            model.state.value.outcome shouldBe SyncOutcome.Failed(SyncFailure.UNKNOWN, "engine exploded")
            session.sync.manualSyncs shouldBe 1
        }

    @Test
    fun aLaterPassStartingClearsTheManualOutcome() =
        runTest(dispatcher) {
            val model = vm()
            val report = SyncReport(startedAt = 1L, durationMillis = 2L, uploadedDocuments = 1)
            session.sync.outcome = SyncOutcome.Completed(report)

            model.syncNow()
            advanceUntilIdle()
            model.state.value.outcome shouldBe SyncOutcome.Completed(report)

            // An automatic pass starts: its result is what the status shows from here on.
            session.sync.statusFlow.value = SyncStatus(running = true)
            advanceUntilIdle()
            model.state.value.outcome
                .shouldBeNull()
            model.state.value.status.running shouldBe true
        }

    /** The outcome goes with a pass that starts while another pane is open, and its status unobserved. */
    @Test
    fun aLaterPassClearsTheOutcomeWithoutThePaneOpen() =
        runTest(dispatcher) {
            val model = cloudSyncSettingsVm(session)
            val outcome = SyncOutcome.Completed(SyncReport(startedAt = 1L, durationMillis = 2L))
            session.sync.outcome = outcome
            model.syncNow()
            advanceUntilIdle()
            model.state.first { it.outcome != null }.outcome shouldBe outcome
            advanceTimeBy(1.minutes)

            session.sync.statusFlow.value = SyncStatus(running = true)
            advanceUntilIdle()
            session.sync.statusFlow.value = SyncStatus()
            advanceUntilIdle()

            collecting(model.state)
            advanceUntilIdle()
            model.state.value.outcome
                .shouldBeNull()
        }

    @Test
    fun conflictDocumentsFollowEditsAndRemoval() =
        runTest(dispatcher) {
            val conflict = SyncConflict("a", "a.pdf", ConflictKind.TARGET_OCCUPIED)
            val report = SyncReport(startedAt = 1, durationMillis = 1, conflicts = listOf(conflict))
            session.sync.healthFlow.value = SyncHealth(lastPass = SyncRunSummary(1, 2, report))
            session.documents.documents.value = listOf(listItem(doc("a", title = "Before")))
            val model = vm()
            advanceUntilIdle()
            model.state.value.conflictDocuments["a"]
                ?.title shouldBe "Before"

            session.documents.documents.value = listOf(listItem(doc("a", title = "After")))
            advanceUntilIdle()
            model.state.value.conflictDocuments["a"]
                ?.title shouldBe "After"

            session.documents.documents.value = emptyList()
            advanceUntilIdle()
            model.state.value.conflictDocuments shouldBe emptyMap()
        }

    @Test
    fun theWizardLoadsProvidersAndBeginsTheFormWithTheDefaults() =
        runTest(dispatcher) {
            val chosen = provider()
            setup.providersResult = listOf(chosen)
            setup.beginResult = { question("client_id", "state-1") }
            val model = wizardVm()

            model.cloud.available shouldBe true
            model.cloud.start()
            advanceUntilIdle()
            model.state.value.setup shouldBe CloudSetupState.Providers(listOf(chosen))

            model.cloud.chooseProvider(chosen)
            model.cloud.setValue("client_secret", "sekret")
            model.cloud.submit()
            advanceUntilIdle()

            // Every setup names its remote afresh, so it never overwrites another one's sign-in.
            setup.begins.single() shouldBe
                FakeCloudSetup.BeginCall(
                    name = "drive-1",
                    type = "drive",
                    params = mapOf("client_id" to "default-id", "client_secret" to "sekret"),
                )
            // The question rclone asked is what the form shows next.
            (model.state.value.setup as CloudSetupState.Form).question?.option?.name shouldBe "client_id"
        }

    @Test
    fun aBrowserSignInQuestionIsAnsweredForTheUserAndItsUrlSurfaces() =
        runTest(dispatcher) {
            val chosen = provider(options = emptyList())
            val gate = CompletableDeferred<Unit>()
            setup.answerGate = gate
            setup.beginResult = { question("config_is_local", "oauth-state") }
            setup.answerResult = { SetupStep.Done("drive") }
            setup.oauthStatusResult = OAuthStatus(running = true, authUrl = "http://127.0.0.1:53682/auth")
            val model = wizardVm()

            choose(model, chosen)
            // The blocking answer is held on the gate; the poll runs while it waits.
            runCurrent()

            setup.answers.single() shouldBe FakeCloudSetup.AnswerCall("drive", "oauth-state", "true")
            (model.state.value.setup as CloudSetupState.SigningIn).authUrl shouldBe "http://127.0.0.1:53682/auth"
            setup.oauthStatusCalls shouldBe 1

            gate.complete(Unit)
            advanceUntilIdle()
            model.state.value.setup shouldBe CloudSetupState.Folders(remote = "drive:", path = "")
        }

    @Test
    fun aBrowserProviderSkipsTheFormAndAnswersRclonesOwnQuestions() =
        runTest(dispatcher) {
            val chosen = provider(options = emptyList(), browserSignIn = true)
            setup.beginResult = { question("config_shared_client_id", "client_id_warning") }
            setup.answerResult = { call ->
                if (call.state == "client_id_warning") {
                    question("config_is_local", "oauth-state")
                } else {
                    SetupStep.Done("drive")
                }
            }
            val model = wizardVm()

            choose(model, chosen, submit = false)
            advanceUntilIdle()

            // No form is ever shown: the wizard starts the conversation with no parameters...
            setup.begins.single() shouldBe FakeCloudSetup.BeginCall("drive-1", "drive", emptyMap())
            // ...answers Drive's shared-client warning itself, then the browser prompt too.
            setup.answers shouldBe
                listOf(
                    FakeCloudSetup.AnswerCall("drive", "client_id_warning", "true"),
                    FakeCloudSetup.AnswerCall("drive", "oauth-state", "true"),
                )
            model.state.value.setup shouldBe CloudSetupState.Folders(remote = "drive:", path = "")
        }

    @Test
    fun aBuildWithItsOwnDriveAppSignsInThroughItScopedToItsOwnFiles() =
        runTest(dispatcher) {
            val chosen = provider(options = emptyList(), browserSignIn = true)
            setup.beginResult = { question("config_is_local", "oauth-state") }
            setup.answerResult = { SetupStep.Done("drive") }
            val model = wizardVm(oauthApps = CloudOAuthApps.of("id.apps.googleusercontent.com", "test-secret"))

            choose(model, chosen, submit = false)
            advanceUntilIdle()

            setup.begins.single() shouldBe
                FakeCloudSetup.BeginCall(
                    "drive-1",
                    "drive",
                    mapOf(
                        "client_id" to "id.apps.googleusercontent.com",
                        "client_secret" to "test-secret",
                        "scope" to "drive.file",
                    ),
                )
            setup.answers.single() shouldBe FakeCloudSetup.AnswerCall("drive", "oauth-state", "true")
            model.state.value.setup shouldBe CloudSetupState.Folders(remote = "drive:", path = "")
        }

    @Test
    fun anotherProviderKeepsRclonesAppWhenTheBuildOnlyHasADriveOne() =
        runTest(dispatcher) {
            val chosen = provider(type = "dropbox", name = "Dropbox", options = emptyList(), browserSignIn = true)
            setup.beginResult = { question("config_is_local", "oauth-state") }
            setup.answerResult = { SetupStep.Done("dropbox") }
            val model = wizardVm(oauthApps = CloudOAuthApps.of("id.apps.googleusercontent.com", "test-secret"))

            choose(model, chosen, submit = false)
            advanceUntilIdle()

            setup.begins.single() shouldBe FakeCloudSetup.BeginCall("dropbox-1", "dropbox", emptyMap())
        }

    @Test
    fun aGenericQuestionMapsToAnAnswer() =
        runTest(dispatcher) {
            val chosen = provider()
            setup.beginResult = { question("client_secret", "state-1") }
            setup.answerResult = { SetupStep.Done("drive") }
            val model = wizardVm()

            choose(model, chosen)
            advanceUntilIdle()
            model.cloud.setValue("client_secret", "abc")
            model.cloud.submit()
            advanceUntilIdle()

            setup.answers.single() shouldBe FakeCloudSetup.AnswerCall("drive", "state-1", "abc")
            model.state.value.setup shouldBe CloudSetupState.Folders(remote = "drive:", path = "")
        }

    @Test
    fun choosingAFolderPersistsItAsTheLibrarysRemote() =
        runTest(dispatcher) {
            val chosen = provider(options = emptyList())
            setup.beginResult = { SetupStep.Done("drive") }
            setup.foldersResult = { listOf("NoPapersNeeded", "Archive") }
            val model = wizardVm()

            choose(model, chosen)
            advanceUntilIdle()
            model.state.value.setup shouldBe
                CloudSetupState.Folders(
                    remote = "drive:",
                    path = "",
                    folders = listOf("NoPapersNeeded", "Archive"),
                )

            model.cloud.openFolder("NoPapersNeeded")
            advanceUntilIdle()
            setup.folderLists.last() shouldBe FakeCloudSetup.FolderCall("drive:", "NoPapersNeeded")

            model.cloud.useFolder()
            advanceUntilIdle()

            // The library's own setting on this device, not the device's: another library keeps its own.
            session.sync.configFlow.value.remote shouldBe "drive:NoPapersNeeded"
            model.state.value.config.remote shouldBe "drive:NoPapersNeeded"
            model.state.value.setup
                .shouldBeNull()
            // Its remote is the library's now: closing the wizard later leaves it be.
            model.cloud.start()
            advanceUntilIdle()
            model.cloud.cancel()
            advanceUntilIdle()
            setup.deletedRemotes.shouldBeEmpty()
        }

    @Test
    fun theTopLevelAndAFolderOfOtherFilesAreNeverTheLibrarysFolder() =
        runTest(dispatcher) {
            setup.beginResult = { SetupStep.Done("drive") }
            setup.foldersResult = { listOf("Documents") }
            setup.contentsResult = { FolderContents.OTHER_FILES }
            val model = wizardVm()
            choose(model, provider(options = emptyList()))
            advanceUntilIdle()

            // The drive's top level: everything the user stores, so not offered at all.
            (model.state.value.setup as CloudSetupState.Folders).usable shouldBe false
            model.cloud.useFolder()
            advanceUntilIdle()
            session.sync.configFlow.value.remote
                .shouldBeNull()

            // A folder of the user's other files: refused, and said why.
            model.cloud.openFolder("Documents")
            advanceUntilIdle()
            model.cloud.useFolder()
            advanceUntilIdle()
            (model.state.value.setup as CloudSetupState.Folders).problem shouldBe FolderProblem.OTHER_FILES
            session.sync.configFlow.value.remote
                .shouldBeNull()

            // An empty folder, or a library's, is taken.
            setup.contentsResult = { FolderContents.LIBRARY }
            model.cloud.useFolder()
            advanceUntilIdle()
            session.sync.configFlow.value.remote shouldBe "drive:Documents"
        }

    @Test
    fun aFolderThatCannotBeCreatedSaysWhy() =
        runTest(dispatcher) {
            setup.beginResult = { SetupStep.Done("drive") }
            setup.makeFolderFailure = IllegalStateException("quota exceeded")
            val model = wizardVm()
            choose(model, provider(options = emptyList()))
            advanceUntilIdle()

            model.cloud.createFolder("NoPapersNeeded")
            advanceUntilIdle()

            val folders = model.state.value.setup as CloudSetupState.Folders
            folders.problem shouldBe FolderProblem.CREATE_FAILED
            folders.detail shouldBe "quota exceeded"
            folders.path shouldBe ""
        }

    @Test
    fun changingTheFolderBrowsesTheConfiguredRemote() =
        runTest(dispatcher) {
            session.sync.configFlow.value = CloudSyncConfig(remote = "drive-1:Lib/Sub")
            val model = wizardVm()

            model.cloud.changeFolder()
            advanceUntilIdle()
            setup.folderLists.last() shouldBe FakeCloudSetup.FolderCall("drive-1:", "Lib/Sub")

            // A connection string has no folder part: its whole text is the remote.
            session.sync.configFlow.value = CloudSyncConfig(remote = ":s3,provider=AWS:")
            model.cloud.changeFolder()
            advanceUntilIdle()
            setup.folderLists.last() shouldBe FakeCloudSetup.FolderCall(":s3,provider=AWS:", "")
        }

    @Test
    fun startingAgainMidSignInStopsTheSignInFirst() =
        runTest(dispatcher) {
            setup.answerGate = CompletableDeferred()
            setup.beginResult = { question("config_is_local", "oauth-state") }
            val model = wizardVm()
            choose(model, provider(options = emptyList()))
            runCurrent()
            (model.state.value.setup is CloudSetupState.SigningIn) shouldBe true

            model.cloud.start()
            advanceUntilIdle()

            setup.stopOauthCalls shouldBe 1
            model.state.value.setup shouldBe CloudSetupState.Providers(emptyList())
        }

    @Test
    fun theScheduleIsTheLibrarysOwnAndAFailedWriteIsReported() =
        runTest(dispatcher) {
            session.sync.configFlow.value = CloudSyncConfig(remote = "drive-1:Lib")
            val model = vm()
            val messages = collecting(model.messages.map { it.text })

            model.setCloudAutomatic(true)
            model.setCloudInterval(60)
            advanceUntilIdle()
            model.state.value.config shouldBe
                CloudSyncConfig(enabled = true, remote = "drive-1:Lib", intervalMinutes = 60)

            session.sync.configureFailure = IllegalStateException("disk full")
            model.setCloudInterval(30)
            advanceUntilIdle()
            messages shouldContainExactly listOf(failure(Res.string.common_save_setting_failed, "disk full"))
        }

    @Test
    fun creatingAFolderOpensIt() =
        runTest(dispatcher) {
            val chosen = provider(options = emptyList())
            setup.beginResult = { SetupStep.Done("drive") }
            setup.foldersResult = { emptyList() }
            val model = wizardVm()

            choose(model, chosen)
            advanceUntilIdle()

            model.cloud.createFolder("NoPapersNeeded")
            advanceUntilIdle()

            setup.madeFolders.single() shouldBe FakeCloudSetup.FolderCall("drive:", "NoPapersNeeded")
            // "Use this folder" then means the folder just made, not the top level beside it.
            setup.folderLists.last() shouldBe FakeCloudSetup.FolderCall("drive:", "NoPapersNeeded")
            (model.state.value.setup as CloudSetupState.Folders).usable shouldBe true
        }

    @Test
    fun cancellingABrowserSignInStopsIt() =
        runTest(dispatcher) {
            val chosen = provider(options = emptyList())
            setup.answerGate = CompletableDeferred()
            setup.beginResult = { question("config_is_local", "oauth-state") }
            setup.oauthStatusResult = OAuthStatus(running = true, authUrl = "http://127.0.0.1:53682/auth")
            val model = wizardVm()

            choose(model, chosen)
            runCurrent()

            model.cloud.cancel()
            advanceUntilIdle()

            model.state.value.setup
                .shouldBeNull()
            setup.stopOauthCalls shouldBe 1
        }

    @Test
    fun cancellingAQuestionAskedAfterSignInForgetsTheRemote() =
        runTest(dispatcher) {
            // Drive asks about a shared drive once the sign-in, and its token, are saved.
            setup.beginResult = { question("config_change_team_drive", "teamdrive", type = "bool") }
            val model = wizardVm()

            choose(model, provider(options = emptyList(), browserSignIn = true), submit = false)
            advanceUntilIdle()
            (model.state.value.setup as CloudSetupState.Form).question?.option?.name shouldBe "config_change_team_drive"

            model.cloud.cancel()
            advanceUntilIdle()

            setup.deletedRemotes shouldContainExactly listOf("drive-1")
        }

    /**
     * Leaving the screen at a question after sign-in clears the viewmodel, whose scope goes with
     * it: the remote is forgotten on the app's scope all the same.
     */
    @Test
    fun leavingTheScreenAfterSignInForgetsTheRemote() =
        runTest(dispatcher) {
            session.sync.setup = setup
            setup.beginResult = { question("config_change_team_drive", "teamdrive", type = "bool") }
            val model = cloudSyncSettingsVm(session, outliving = backgroundScope)
            val store = ViewModelStore().apply { put("settings", model) }
            collecting(model.state)

            choose(model, provider(options = emptyList(), browserSignIn = true), submit = false)
            advanceUntilIdle()
            setup.deletedRemotes.shouldBeEmpty()

            store.clear()
            advanceUntilIdle()

            setup.deletedRemotes shouldContainExactly listOf("drive-1")
        }

    @Test
    fun startingOverAfterAFailureForgetsTheRemoteThatRunCreated() =
        runTest(dispatcher) {
            setup.beginResult = { SetupStep.Failed(SetupFailure.ENGINE, "quota") }
            val chosen = provider()
            setup.providersResult = listOf(chosen)
            val model = wizardVm()

            choose(model, chosen)
            advanceUntilIdle()
            model.state.value.setup shouldBe CloudSetupState.Failed(SetupFailure.ENGINE, "quota")

            model.cloud.start()
            advanceUntilIdle()

            setup.deletedRemotes shouldContainExactly listOf("drive-1")
            model.state.value.setup shouldBe CloudSetupState.Providers(listOf(chosen))
            // The next run's remote is forgotten on its own way out, and only once.
            model.cloud.chooseProvider(chosen)
            model.cloud.submit()
            advanceUntilIdle()
            model.cloud.cancel()
            advanceUntilIdle()
            setup.deletedRemotes shouldContainExactly listOf("drive-1", "drive-1")
        }

    @Test
    fun aFailedSetupSurfacesAndRetryReloadsTheProviders() =
        runTest(dispatcher) {
            setup.providersFailure = IllegalStateException("engine down")
            val model = wizardVm()

            model.cloud.start()
            advanceUntilIdle()
            model.state.value.setup shouldBe CloudSetupState.Failed(SetupFailure.ENGINE, "engine down")

            setup.providersFailure = null
            val chosen = provider()
            setup.providersResult = listOf(chosen)
            model.cloud.start()
            advanceUntilIdle()
            model.state.value.setup shouldBe CloudSetupState.Providers(listOf(chosen))
        }

    @Test
    fun withoutASetupFacadeTheWizardIsUnavailable() =
        runTest(dispatcher) {
            val model = vm()

            model.cloud.available shouldBe false
            model.cloud.start()
            advanceUntilIdle()
            model.state.value.setup
                .shouldBeNull()
        }

    @Test
    fun disconnectForgetsTheRemoteItsSignInAndTheAutomaticToggle() =
        runTest(dispatcher) {
            session.sync.configFlow.value = CloudSyncConfig(enabled = true, remote = "drive-1:NoPapersNeeded")
            val model = wizardVm()

            model.cloud.disconnect()
            advanceUntilIdle()

            session.sync.configFlow.value shouldBe CloudSyncConfig(enabled = false, remote = null)
            // The remote the wizard made for this library goes from the engine's configuration,
            // and with it the sign-in token.
            setup.deletedRemotes shouldContainExactly listOf("drive-1")
            model.state.value.setup
                .shouldBeNull()
        }

    private fun provider(
        type: String = "drive",
        name: String = "Google Drive",
        options: List<RcloneOption> =
            listOf(
                RcloneOption(
                    name = "client_id",
                    help = "Client id",
                    type = "string",
                    required = true,
                    defaultValue = "default-id",
                ),
            ),
        browserSignIn: Boolean = false,
    ) = RcloneProvider(
        type = type,
        name = name,
        description = "$name storage",
        options = options,
        browserSignIn = browserSignIn,
    )

    private fun question(
        option: String,
        state: String,
        type: String = "string",
    ) = SetupStep.Question(
        remoteName = "drive",
        state = state,
        option = RcloneOption(name = option, help = "$option help", type = type),
    )
}
