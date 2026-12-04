@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.npn.app

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import dev.npn.app.ui.closing
import dev.npn.app.ui.detail.DocumentDrafts
import dev.npn.app.ui.detail.LocalDocumentDrafts
import dev.npn.app.ui.has
import dev.npn.app.ui.hostedScene
import dev.npn.app.ui.onUiThread
import dev.npn.app.ui.texts
import dev.npn.core.model.FieldKeys
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlin.test.AfterTest
import kotlin.test.Test

/** A change of the app's language re-renders the app in it, and loses nothing the user has not saved. */
class LanguageChangeTest : EnglishLocaleTest() {
    private val scope = CoroutineScope(Job())
    private var language by mutableStateOf<String?>(null)
    private val session = FakeLibrarySession()

    @AfterTest
    fun restore() {
        scope.cancel()
    }

    @Test
    fun aLanguageChangeKeepsTheOpenLibrarysUnsavedDrafts() =
        onUiThread {
            var drafts: DocumentDrafts? = null
            val scene =
                scene {
                    LocalizedApp(language, session, scope) { library ->
                        if (library != null) {
                            CompositionLocalProvider(LocalDocumentDrafts provides library.drafts) {
                                drafts =
                                    LocalDocumentDrafts.current
                            }
                        }
                    }
                }
            scene.closing {
                settle()
                val before = checkNotNull(drafts)
                before.field("doc-1", FieldKeys.TITLE, "Unsaved title", persisted = null)

                language = "nl"
                settle()

                drafts shouldBeSameInstanceAs before
                before.state["doc-1"]?.dirty shouldBe true
            }
        }

    /** The user was in Settings, reached from a document: after the change, that is still where they are. */
    @Test
    fun aLanguageChangeKeepsWhereTheOpenLibrarysNavigationStands() =
        onUiThread {
            var shown: LibraryUi? = null
            var subtree: Any? = null
            val scene =
                scene {
                    LocalizedApp(language, session, scope) { library ->
                        shown = library
                        subtree = remember { Any() }
                        if (library != null) {
                            NavHost(library.nav, startDestination = LIBRARY) {
                                composable(LIBRARY) { Text(LIBRARY) }
                                composable(DOCUMENT) { Text(DOCUMENT) }
                                composable(SETTINGS) { Text(SETTINGS) }
                            }
                        }
                    }
                }
            scene.closing {
                settle()
                val before = checkNotNull(shown)
                val subtreeBefore = subtree
                before.browse.setOrder(listOf("doc-1", "doc-2"))
                before.nav.navigate(DOCUMENT)
                settle()
                before.nav.navigate(SETTINGS)
                settle()

                language = "nl"
                settle()

                // The language's key did rebuild what is under it.
                subtree shouldNotBeSameInstanceAs subtreeBefore
                val after = checkNotNull(shown)
                after.nav shouldBeSameInstanceAs before.nav
                after.nav.currentBackStack.value
                    .mapNotNull { it.destination.route } shouldBe listOf(LIBRARY, DOCUMENT, SETTINGS)
                has { SETTINGS in it.texts() } shouldBe true
                after.browse.neighbour("doc-1", 1) shouldBe "doc-2"
            }
        }

    private fun scene(content: @Composable () -> Unit): ImageComposeScene =
        hostedScene(WIDTH, HEIGHT, content = content)

    private fun ImageComposeScene.settle() = repeat(FRAMES) { render() }

    private companion object {
        const val WIDTH = 100
        const val HEIGHT = 100
        const val FRAMES = 3
        const val LIBRARY = "library"
        const val DOCUMENT = "document"
        const val SETTINGS = "settings"
    }
}
