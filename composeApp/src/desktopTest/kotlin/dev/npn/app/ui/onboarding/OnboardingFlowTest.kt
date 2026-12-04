package dev.npn.app.ui.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.ui.ImageComposeScene
import dev.npn.app.NoCloudSetupActions
import dev.npn.app.platform.defaultLibraryLocation
import dev.npn.app.ui.click
import dev.npn.app.ui.closing
import dev.npn.app.ui.common.TestTags
import dev.npn.app.ui.has
import dev.npn.app.ui.hasText
import dev.npn.app.ui.hostedScene
import dev.npn.app.ui.onUiThread
import dev.npn.app.ui.settings.CloudSetupState
import dev.npn.app.ui.tagged
import dev.npn.core.sync.RcloneProvider
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlin.test.Test

/**
 * Onboarding before a library opens: the welcome's two ways in, the one-tap folder on this device,
 * the step kept through a restored process, and a cloud drive offered only by the providers set up
 * in the user's own terms.
 */
class OnboardingFlowTest {
    private val begun = mutableListOf<FirstRunPath>()
    private val recommended = mutableListOf<String>()

    @Test
    fun getStartedThenOneTapKeepsTheLibraryInTheProposedFolder() =
        onUiThread {
            scene().closing {
                settle()
                click(tagged(TestTags.GET_STARTED))
                settle()
                click(tagged(TestTags.USE_RECOMMENDED_FOLDER))
                settle()

                recommended shouldContainExactly listOf(checkNotNull(defaultLibraryLocation()))
                begun shouldContainExactly listOf(FirstRunPath.NEW)
            }
        }

    /** The step the user is on comes back with a restored process, not the welcome again. */
    @Test
    fun theStepSurvivesARestoredProcess() =
        onUiThread {
            var registry = SaveableStateRegistry(null) { true }
            scene(registry).closing {
                settle()
                click(tagged(TestTags.ALREADY_USE))
                settle()
                has(hasText("Connect to your library")) shouldBe true
                val saved = registry.performSave()
                registry = SaveableStateRegistry(saved) { true }
            }
            scene(registry).closing {
                settle()
                has(hasText("Connect to your library")) shouldBe true
                has(tagged(TestTags.GET_STARTED)) shouldBe false
            }
        }

    /** First run's cloud drives are the sign-in ones and WebDAV; the rest wait for Settings. */
    @Test
    fun theCloudDriveChoiceOffersOnlyPlainProviders() =
        onUiThread {
            val providers =
                listOf(
                    RcloneProvider("drive", "Google Drive", "", emptyList(), browserSignIn = true),
                    RcloneProvider("mega", "MEGA", "", emptyList()),
                    RcloneProvider("webdav", "WebDAV / Nextcloud", "", emptyList()),
                    RcloneProvider("s3", "Amazon S3 / compatible", "", emptyList(), advanced = true),
                )
            scene(cloudState = CloudSetupState.Providers(providers)).closing {
                settle()
                has(hasText("Google Drive")) shouldBe true
                has(hasText("Sign in through your browser")) shouldBe true
                has(hasText("WebDAV / Nextcloud")) shouldBe true
                has(hasText("MEGA")) shouldBe false
                has(hasText("Amazon S3 / compatible")) shouldBe false
                has(hasText("More providers are in Settings under Cloud sync, once your library is open.")) shouldBe
                    true
            }
        }

    private fun scene(
        registry: SaveableStateRegistry = SaveableStateRegistry(null) { true },
        cloudState: CloudSetupState? = null,
    ): ImageComposeScene =
        hostedScene(WIDTH, HEIGHT, LocalSaveableStateRegistry provides registry) { Onboarding(cloudState) }

    @Composable
    private fun Onboarding(cloudState: CloudSetupState?) {
        OnboardingScreen(
            failure = null,
            onOpen = {},
            onCreate = { _, _ -> },
            onUseRecommendedFolder = { recommended += it },
            cloudState = cloudState,
            cloudSetup = NoCloudSetupActions,
            onBegin = { begun += it },
        )
    }

    private fun ImageComposeScene.settle() = repeat(FRAMES) { render() }

    private companion object {
        const val WIDTH = 800
        const val HEIGHT = 1600
        const val FRAMES = 3
    }
}
