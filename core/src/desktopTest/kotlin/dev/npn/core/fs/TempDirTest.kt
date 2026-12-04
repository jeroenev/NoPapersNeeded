package dev.npn.core.fs

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest

/** A test over a fresh temporary directory, [root], deleted after each test; [fs] is a library file system over it. */
abstract class TempDirTest(
    prefix: String,
) {
    protected val root: Path = Files.createTempDirectory(prefix)
    internal val fs: JvmLibraryFileSystem by lazy { JvmLibraryFileSystem(root, PathExternalIo) }

    @AfterTest
    fun deleteTempDir() {
        root.toFile().deleteRecursively()
    }
}
