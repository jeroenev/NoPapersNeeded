package dev.npn.app.ui.nav

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.unit.dp
import dev.npn.app.ui.closing
import dev.npn.app.ui.focusFirst
import dev.npn.app.ui.onUiThread
import dev.npn.app.ui.press
import dev.npn.app.ui.themedScene
import io.kotest.matchers.shouldBe
import kotlin.test.Test

/**
 * The shell's own keys, bound in shared code so a hardware keyboard on Android has them as the
 * desktop window has: the shortcut list lists them under "Everywhere".
 */
class ShellShortcutKeysTest {
    private var locks = 0

    @Test
    fun ctrlShiftLLocksTheApp() =
        onUiThread {
            pressInShell(Key.L, ctrl = true, shift = true, lockable = true)

            locks shouldBe 1
        }

    /** Ctrl+L alone, or Shift+L alone, is not the lock key. */
    @Test
    fun onlyCtrlShiftLLocks() =
        onUiThread {
            pressInShell(Key.L, ctrl = true, lockable = true)
            pressInShell(Key.L, shift = true, lockable = true)

            locks shouldBe 0
        }

    /** With the lock off there is nothing to lock, and the key passes on. */
    @Test
    fun withTheLockOffTheKeyDoesNothing() =
        onUiThread {
            pressInShell(Key.L, ctrl = true, shift = true, lockable = false)

            locks shouldBe 0
        }

    private fun pressInShell(
        key: Key,
        ctrl: Boolean = false,
        shift: Boolean = false,
        lockable: Boolean,
    ) {
        themedScene(SIZE, SIZE) {
            Box(
                Modifier.shellShortcutKeys(
                    onFocusHeld = {},
                    onOpenShortcuts = null,
                    onPalette = {},
                    onLockNow = { locks += 1 }.takeIf { lockable },
                ),
            ) {
                Box(Modifier.size(10.dp).focusable())
            }
        }.closing {
            render()
            focusFirst()
            press(key, ctrl = ctrl, shift = shift)
        }
    }

    private companion object {
        const val SIZE = 100
    }
}
