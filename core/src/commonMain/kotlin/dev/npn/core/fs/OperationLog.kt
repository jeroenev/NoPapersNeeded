package dev.npn.core.fs

/** A multi-step operation on the library folder that takes the document [docId]'s file from its [path]. */
internal sealed interface FileOperation {
    val docId: String
    val path: String

    /** The recovery name beside [path] the file is claimed or kept under on its way out. */
    val aside: String

    /**
     * A trash whose event comes first, then its file at [path], of [size] and [mtimeMillis], goes into
     * the keep store in the episode [episodeMillis], claimed under [aside] to be deleted.
     */
    data class TrashKept(
        override val docId: String,
        override val path: String,
        override val aside: String,
        val size: Long,
        val mtimeMillis: Long,
        val episodeMillis: Long,
    ) : FileOperation

    /** A bake in place at [path], its original moved aside to [aside] for the bytes [baked]. */
    data class Bake(
        override val docId: String,
        override val path: String,
        override val aside: String,
        val baked: String,
    ) : FileOperation
}

/** An [operation] an [OperationLog] holds open under [id], noted at [notedAtMillis]. */
internal class OpenOperation(
    val id: String,
    val notedAtMillis: Long,
    val operation: FileOperation,
)

/**
 * Where [DocumentCustody] notes a multi-step operation on the library folder before its first effect,
 * and closes it after its last: one a crash cuts short is finished or undone at the next open or
 * rescan ([DocumentCustody.recover]).
 */
internal interface OperationLog {
    /** Note [operation], under way from now on; returns the id [done] closes. */
    suspend fun note(operation: FileOperation): String

    /** The operation [id] ended, done or undone: nothing is left to finish. */
    suspend fun done(id: String)

    /**
     * The code running the operation [id] returned or threw, whether or not it called [done]: one
     * it left open (a failure part way) is the next rescan's to settle, as a crash's would be.
     */
    fun release(id: String)

    /** Every operation noted and not done, those under way included. */
    suspend fun open(): List<OpenOperation>

    /** The open operations none under way holds: what a crash or a failure left. */
    suspend fun leftOpen(): List<OpenOperation>

    /** Notes nothing: what a crash cuts short is left to the rescan, as before intents. */
    companion object None : OperationLog {
        override suspend fun note(operation: FileOperation): String = ""

        override suspend fun done(id: String) = Unit

        override fun release(id: String) = Unit

        override suspend fun open(): List<OpenOperation> = emptyList()

        override suspend fun leftOpen(): List<OpenOperation> = emptyList()
    }
}
