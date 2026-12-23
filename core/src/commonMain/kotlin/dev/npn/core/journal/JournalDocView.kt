package dev.npn.core.journal

/** One document as the journal's fold has it, for cloud sync's plan and the library check. */
data class JournalDocView(
    /** Where its file is meant to be; null for no storage path, and for a document not shown. */
    val intendedPath: String?,
    /** The fold has it deleted, whatever an unrecorded import made of it on this device. */
    val deleted: Boolean,
    val trashed: Boolean,
    /** The document a relink made of it (a bake's result), its chain followed; null when none did. */
    val supersededBy: String? = null,
)
