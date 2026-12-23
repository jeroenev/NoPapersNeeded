package dev.npn.core.model

import dev.npn.core.util.KnownEnumSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** What the library list is ordered by. Fields sort through `document_fields`; the rest are document columns. */
@Serializable
sealed class SortField {
    @Serializable
    @SerialName("name")
    data object Name : SortField()

    /**
     * By [dev.npn.core.app.Doc.createdAt]. Still `added` on the wire, the name of the sort it replaced: a saved view
     * keeps its sort, and an older build reading one sorted this way still knows the name.
     */
    @Serializable
    @SerialName("added")
    data object Created : SortField()

    @Serializable
    @SerialName("size")
    data object Size : SortField()

    /** Sort by one registry field; numeric shadows first when present, else the canonical value. */
    @Serializable
    @SerialName("field")
    data class Field(
        val key: String,
    ) : SortField()

    /** Compact string form for the settings store: `name`, `added`, `size`, `field:<key>`. */
    val wire: String
        get() =
            when (this) {
                Name -> "name"
                Created -> "added"
                Size -> "size"
                is Field -> "field:$key"
            }

    companion object {
        /** Inverse of [wire]; also reads the pre-registry enum names. Null for anything else. */
        fun fromWire(value: String?): SortField? =
            when (value) {
                null -> null
                "name", "NAME" -> Name
                "added", "ADDED" -> Created
                "size", "SIZE" -> Size
                "DOC_DATE" -> Field("docDate")
                else -> value.removePrefix("field:").takeIf { it != value && it.isNotBlank() }?.let(::Field)
            }
    }
}

@Serializable
data class LibrarySort(
    val field: SortField = SortField.Created,
    val ascending: Boolean = false,
)

@Serializable(with = ViewTypeSerializer::class)
enum class ViewType { LIST, GRID }

/**
 * [ViewType] by name. A saved view of a type this build does not know does not decode, so it is not
 * listed here, where a rename or a pin would write it back as the default type.
 */
object ViewTypeSerializer : KnownEnumSerializer<ViewType>("ViewType", ViewType.entries)
