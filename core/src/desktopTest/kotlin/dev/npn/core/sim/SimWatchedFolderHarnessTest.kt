package dev.npn.core.sim

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.nio.file.Path
import kotlin.test.Test

/**
 * The simulated watched folder serves the bytes of the paths it lists on every platform, so a seed
 * imports the same files on Windows as on Linux.
 */
class SimWatchedFolderHarnessTest {
    private val folder = SimWatchedFolder("r1", { 0L }, { false }, Losses())

    @Test
    fun servesTheFilesItListsWhateverTheSeparator() =
        runTest {
            val bytes = SimPdf.bytes("letter", "x", SIZE)
            folder.write("Letter.pdf", bytes)
            val listed =
                folder
                    .listPdfs()
                    .single()
                    .source.path

            folder.bytesFor(listed)?.toList() shouldBe bytes.toList()
            val windows = printedWithBackslashes(listed)
            windows.toString() shouldBe "\\sim-watched\\r1\\Letter.pdf"
            folder.bytesFor(windows)?.toList() shouldBe bytes.toList()
        }

    @Test
    fun servesNothingOutsideItsOwnFolder() {
        folder.write("Letter.pdf", SimPdf.bytes("letter", "x", SIZE))

        folder.bytesFor(Path.of("/sim-watched/r2/Letter.pdf")) shouldBe null
        folder.bytesFor(Path.of("/sim-watched/r1/sub/Letter.pdf")) shouldBe null
        folder.bytesFor(Path.of("/sim-watched/r1/Other.pdf")) shouldBe null
    }

    /**
     * [path] as Windows prints it, `\` between its names, and otherwise [path] itself: the same
     * names, parent and file name. The default file system here only parses `/`.
     */
    private fun printedWithBackslashes(path: Path): Path =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Path::class.java)) { _, method, args ->
            if (method.name == "toString") {
                path.toString().replace('/', '\\')
            } else {
                try {
                    method.invoke(path, *args.orEmpty())
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            }
        } as Path

    private companion object {
        const val SIZE = 64
    }
}
