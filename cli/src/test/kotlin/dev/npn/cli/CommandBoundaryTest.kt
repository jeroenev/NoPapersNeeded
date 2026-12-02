package dev.npn.cli

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What keeps a read command from writing: only the hosts and the adapter over a session see a
 * `LibrarySession`; every command sees `LibraryReads` or, through the gate, `LibraryWrites`.
 */
class CommandBoundaryTest {
    private val sources = File("src/main/kotlin/dev/npn/cli")

    /**
     * By name anywhere in a file, so an import, a fully qualified name or an alias all count; and no
     * file takes `dev.npn.core.app` whole, which would bring the session in unnamed.
     */
    @Test
    fun onlyTheAdapterAndTheHostsOverASessionSeeOne() {
        val files = sources.listFiles { file -> file.extension == "kt" }.orEmpty()
        assertTrue(files.size > 5, "No sources under ${sources.absolutePath}")
        val seeing = files.filter { "LibrarySession" in it.readText() }.map { it.name }.toSet()
        assertEquals(setOf("SessionLibrary.kt", "AppCommandLine.kt", "Headless.kt"), seeing)
        val wholePackage = files.filter { "import dev.npn.core.app.*" in it.readText() }.map { it.name }
        assertEquals(emptyList(), wholePackage)
    }

    @Test
    fun noReadCommandTakesTheWritingSide() {
        val reads = File(sources, "ReadCommands.kt").readText()
        assertTrue("LibraryWrites" !in reads, "ReadCommands.kt names LibraryWrites")
        assertTrue("gate.writing" !in reads, "ReadCommands.kt asks the gate for writing")
    }
}
