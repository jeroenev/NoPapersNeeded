package dev.npn.app.ui.palette

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import dev.npn.app.EnglishLocaleTest
import dev.npn.app.ui.closing
import dev.npn.app.ui.common.LocalReducedMotion
import dev.npn.app.ui.has
import dev.npn.app.ui.node
import dev.npn.app.ui.onUiThread
import dev.npn.app.ui.texts
import dev.npn.app.ui.themedScene
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.shouldBe
import kotlin.test.Test

/** The palette's result list: its rows as a pointer and a screen reader meet them, and its scrolling. */
class PaletteResultsTest : EnglishLocaleTest() {
    private val state =
        PaletteState(
            open = true,
            groups =
                listOf(
                    PaletteGroup(
                        PaletteGroupKind.ACTIONS,
                        List(
                            ITEMS,
                        ) { PaletteItem("item$it", "Item $it", PaletteTarget.Action(PaletteCommandId.IMPORT)) },
                    ),
                ),
        )

    /** A row with no subtitle is still a full touch target, and the selected one says it is. */
    @Test
    fun aRowIsATouchTargetAndTheSelectedOneIsMarkedSelected() =
        onUiThread {
            themedScene(WIDTH, HEIGHT) { PaletteResults(state.copy(selected = 1), NoActions) }.closing {
                render()

                val selected = node { "Item 1" in it.texts() }
                selected.config.getOrNull(SemanticsProperties.Selected) shouldBe true
                selected.size.height shouldBeGreaterThanOrEqualTo MIN_TOUCH_TARGET
                node { "Item 0" in it.texts() }.config.getOrNull(SemanticsProperties.Selected) shouldBe false
            }
        }

    /**
     * A selection moved out of view is brought into it: at once with motion reduced, a glide that
     * takes a few frames otherwise.
     */
    @Test
    fun withMotionReducedTheSelectionJumpsIntoView() =
        onUiThread {
            for (reduced in listOf(true, false)) {
                var shown by mutableStateOf(state)
                val last = "Item ${ITEMS - 1}"
                themedScene(WIDTH, HEIGHT, LocalReducedMotion provides reduced) { PaletteResults(shown, NoActions) }
                    .closing {
                        frames(SETTLE_FRAMES)
                        has { last in it.texts() } shouldBe false

                        shown = state.copy(selected = ITEMS - 1)
                        frames(2)
                        has { last in it.texts() } shouldBe reduced

                        frames(SETTLE_FRAMES)
                        has { last in it.texts() } shouldBe true
                    }
            }
        }

    private var clock = 0L

    private fun ImageComposeScene.frames(count: Int) =
        repeat(count) {
            clock += FRAME_NANOS
            render(clock)
        }

    private object NoActions : CommandPaletteActions {
        override fun onQueryChange(text: String) = Unit

        override fun moveSelection(delta: Int) = Unit

        override fun runSelected() = Unit

        override fun run(item: PaletteItem) = Unit

        override fun close() = Unit
    }

    private companion object {
        const val WIDTH = 600
        const val HEIGHT = 400
        const val ITEMS = 40
        const val FRAME_NANOS = 16_000_000L

        /** Frames enough for any glide to finish. */
        const val SETTLE_FRAMES = 120

        /** Material's minimum touch target, in pixels at the scene's density of 1. */
        const val MIN_TOUCH_TARGET = 48
    }
}
