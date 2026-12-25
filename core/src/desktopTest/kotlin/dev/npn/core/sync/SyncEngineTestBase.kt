package dev.npn.core.sync

import dev.npn.core.app.AppSessionRig
import dev.npn.core.app.ImportOutcome
import dev.npn.core.fs.LibraryFileSystem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/**
 * Shared setup for the engine suites: real sessions over one directory-backed remote, plus the
 * small PDF and import helpers. [withPair] builds the two-device suites (split across
 * [SyncEngineTest] for convergence and the document lifecycle and [SyncEngineGuardTest] for the
 * guards and corruption cases, so neither class grows past the function-count rule); [withCluster]
 * builds two or more devices for the qualification scenarios that add or lose a replica.
 */
internal open class SyncEngineTestBase {
    protected fun pdf(seed: String): ByteArray = "%PDF-1.4\n$seed\n%%EOF\n".encodeToByteArray()

    protected fun withPair(
        reportsHashes: Boolean = false,
        filesOnB: (LibraryFileSystem) -> LibraryFileSystem = { it },
        block: suspend (SyncPair) -> Unit,
    ) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val pair = SyncPair.create(scope, reportsHashes, filesOnB)
        try {
            block(pair)
        } finally {
            pair.close()
            scope.cancel()
        }
    }

    /** [withPair] with two devices that [SyncCluster] can extend or retire, for the S9/S10 scenarios. */
    protected fun withCluster(block: suspend (SyncCluster) -> Unit) =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val cluster = SyncCluster.open(scope)
            try {
                block(cluster)
            } finally {
                cluster.close()
                scope.cancel()
            }
        }

    protected suspend fun SyncPair.importOnA(
        name: String,
        seed: String,
    ): String {
        val outcome = a.session.importPdfBytes(pdf(seed), name)
        return (outcome as ImportOutcome.Imported).docId
    }

    protected suspend fun AppSessionRig.importPdf(
        name: String,
        seed: String,
    ): String {
        val outcome = session.importPdfBytes(pdf(seed), name)
        return (outcome as ImportOutcome.Imported).docId
    }

    /** The PDFs in the library folder, the trash not counted. */
    protected suspend fun AppSessionRig.accountPdfs(): List<String> =
        fs
            .listAllIndexable()
            .filter { !it.isDirectory }
            .map { it.relPath }
}
