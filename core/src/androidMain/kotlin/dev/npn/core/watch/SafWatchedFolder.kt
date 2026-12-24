package dev.npn.core.watch

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import dev.npn.core.fs.ExternalSource
import dev.npn.core.fs.NpnPaths
import dev.npn.core.fs.readTail
import dev.npn.core.fs.sha256Hex
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream

/**
 * Android [WatchedFolder] over a SAF tree uri (persistable permission must already be taken).
 * SAF has no file events, so [changes] is empty and imports rely on the importer's poll plus the
 * periodic WorkManager sweep. Listing uses [DocumentFile] — one binder call per child is fine
 * for a scanner-output folder that holds a handful of files.
 */
internal class SafWatchedFolder(
    context: Context,
    private val treeUri: Uri,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : WatchedFolder {
    private val appContext = context.applicationContext

    override suspend fun listPdfs(): List<WatchedFolderFile> =
        withContext(io) {
            val root = DocumentFile.fromTreeUri(appContext, treeUri) ?: return@withContext emptyList()
            root
                .listFiles()
                .filter { it.isFile && isPdf(it) }
                .map { child ->
                    WatchedFolderFile(
                        id = child.uri.toString(),
                        name = child.name ?: "document.pdf",
                        size = child.length(),
                        mtimeMillis = child.lastModified(),
                        source = ExternalSource(child.uri),
                    )
                }
        }

    override suspend fun readTail(
        file: WatchedFolderFile,
        maxBytes: Int,
    ): ByteArray = withContext(io) { open(file.id.toUri()).use { it.readTail(file.size, maxBytes) } }

    override suspend fun delete(
        file: WatchedFolderFile,
        docId: String,
        libraryHolds: suspend () -> Boolean,
    ): Boolean =
        withContext(io) {
            val uri = file.id.toUri()
            val doc = DocumentFile.fromSingleUri(appContext, uri) ?: return@withContext false
            val mayGo =
                file.mayBeDeleted(
                    docId,
                    // Null for a file gone already, by another hand. Each call asks the provider again.
                    stat = { if (doc.exists()) SourceStat(doc.length(), doc.lastModified()) else null },
                    // A provider that reports no mtime (lastModified 0) has the file read and hashed.
                    hash = { open(uri).use { it.sha256Hex() } },
                    libraryHolds = libraryHolds,
                )
            mayGo && (doc.delete() || throw IOException("Could not delete $uri"))
        }

    override fun changes(): Flow<Unit> = emptyFlow()

    private fun open(uri: Uri): InputStream =
        appContext.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open $uri")

    private fun isPdf(file: DocumentFile): Boolean =
        file.type == "application/pdf" || file.name?.let(NpnPaths::isPdf) == true
}
