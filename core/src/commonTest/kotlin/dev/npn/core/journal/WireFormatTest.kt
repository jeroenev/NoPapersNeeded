package dev.npn.core.journal

import dev.npn.core.model.SystemProperty
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WireFormatTest {
    private val sha = "a".repeat(64)
    private val sha2 = "b".repeat(64)
    private val hlc = Hlc(1720000000000, 0, "dev1")

    private fun event(
        doc: String?,
        op: JournalOp,
        seq: Long = 1,
    ) = JournalEvent(1, seq, hlc, "dev1", doc, op)

    private fun fields(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

    @Test
    fun envelopeFieldNamesExact() {
        val e = event(sha, JournalOp.TagAdd("invoice"))
        val obj = fields(JournalCodec.encode(e))
        assertEquals(setOf("v", "seq", "hlc", "dev", "doc", "op", "p"), obj.keys)
        assertEquals(1, obj["v"]!!.jsonPrimitive.content.toInt())
        assertEquals(1L, obj["seq"]!!.jsonPrimitive.content.toLong())
        assertEquals("dev1", obj["dev"]!!.jsonPrimitive.content)
        assertEquals(sha, obj["doc"]!!.jsonPrimitive.content)
        assertEquals("tag-add", obj["op"]!!.jsonPrimitive.content)

        val hlcObj = obj["hlc"]!!.jsonObject
        assertEquals(setOf("t", "c", "d"), hlcObj.keys)
        assertEquals(1720000000000L, hlcObj["t"]!!.jsonPrimitive.content.toLong())
        assertEquals(0, hlcObj["c"]!!.jsonPrimitive.content.toInt())
        assertEquals("dev1", hlcObj["d"]!!.jsonPrimitive.content)

        assertEquals("invoice", obj["p"]!!.jsonObject["tag"]!!.jsonPrimitive.content)
    }

    @Test
    fun nullDocForLibraryOps() {
        val e = event(null, JournalOp.TagRename("a", "b"))
        val obj = fields(JournalCodec.encode(e))
        assertTrue(obj["doc"] is JsonNull)
        val p = obj["p"]!!.jsonObject
        assertEquals("a", p["from"]!!.jsonPrimitive.content)
        assertEquals("b", p["to"]!!.jsonPrimitive.content)
    }

    @Test
    fun roundtripAllOps() {
        val ops =
            listOf(
                event(sha, JournalOp.TagAdd("t")),
                event(sha, JournalOp.TagRemove("t", listOf(Dot("d2", 7), Dot("d3", 9)))),
                event(sha, JournalOp.PropSet(SystemProperty.REVIEWED, "true")),
                event(sha, JournalOp.PropSet(SystemProperty.OCR_ENGINE, null)),
                event(sha, JournalOp.FieldSet("amount", "42.50")),
                event(sha, JournalOp.FieldSet("amount", null)),
                event(sha, JournalOp.DocTrash("/lib/x.pdf")),
                event(sha, JournalOp.DocTrash("/lib/x.pdf", FileStat(size = 1234, mtimeMillis = 1719999999000))),
                event(sha, JournalOp.DocRestore),
                event(sha, JournalOp.DocDelete),
                event(sha, JournalOp.DocUndelete),
                event(sha, JournalOp.Relink(sha2)),
                event(null, JournalOp.TagRename("a", "b")),
                event(null, JournalOp.TagMerge("a", "b")),
                event(null, JournalOp.TagStyle("a", "#fff", "icon")),
                event(null, JournalOp.TagStyle("a", null, null)),
                event(null, JournalOp.SettingSet("reviewMode", "inbox-workflow")),
                event(null, JournalOp.SettingSet("reviewMode", null)),
            )
        for (e in ops) {
            val parsed = JournalCodec.decodeLineOrNull(JournalCodec.encode(e))
            assertEquals(e, parsed, "roundtrip failed for ${e.op}")
        }
    }

    /**
     * A trash that moved the document's file records its stat as `stat`; one that moved none writes
     * the payload it always did, so its bytes, and its object's name, are as before.
     */
    @Test
    fun docTrashWritesItsStatOnlyWhenItMovedAFile() {
        val moved = fields(JournalCodec.encode(event(sha, JournalOp.DocTrash("a.pdf", FileStat(12, 3_000)))))
        val p = moved["p"]!!.jsonObject
        assertEquals(setOf("origPath", "stat"), p.keys)
        val stat = p["stat"]!!.jsonObject
        assertEquals(setOf("size", "mtime"), stat.keys)
        assertEquals(12L, stat["size"]!!.jsonPrimitive.content.toLong())
        assertEquals(3_000L, stat["mtime"]!!.jsonPrimitive.content.toLong())
        assertEquals(false, stat["size"]!!.jsonPrimitive.isString)

        assertEquals(
            """{"v":1,"seq":1,"hlc":{"t":1720000000000,"c":0,"d":"dev1"},"dev":"dev1","doc":"$sha",""" +
                """"op":"doc-trash","p":{"origPath":"a.pdf"}}""",
            JournalCodec.encode(event(sha, JournalOp.DocTrash("a.pdf"))),
        )
    }

    /**
     * A `stat` this build cannot read (not an object of two integers, a negative size) leaves the
     * trash as one that recorded none rather than failing the line: it only adds to the event.
     */
    @Test
    fun aDocTrashStatThisBuildCannotReadIsDropped() {
        fun trashWith(stat: String) =
            """{"v":1,"seq":1,"hlc":{"t":1,"c":0,"d":"dev1"},"dev":"dev1","doc":"$sha",""" +
                """"op":"doc-trash","p":{"origPath":"a.pdf","stat":$stat}}"""
        val unreadable =
            listOf(
                "null",
                "7",
                "\"x\"",
                "{}",
                """{"size":1}""",
                """{"size":"1","mtime":2}""",
                """{"size":-1,"mtime":2}""",
            )
        for (bad in unreadable) {
            assertEquals(JournalOp.DocTrash("a.pdf"), JournalCodec.decodeLineOrNull(trashWith(bad))!!.op, bad)
        }
        assertEquals(
            JournalOp.DocTrash("a.pdf", FileStat(1, -2)),
            JournalCodec.decodeLineOrNull(trashWith("""{"size":1,"mtime":-2,"extra":true}"""))!!.op,
        )
    }

    @Test
    fun opWireNamesArePinned() {
        // A new op makes older builds refuse every object that holds it (see JournalOp).
        fun pinned(op: JournalOp): String? =
            when (op) {
                is JournalOp.TagAdd -> "tag-add"
                is JournalOp.TagRemove -> "tag-remove"
                is JournalOp.PropSet -> "prop-set"
                is JournalOp.FieldSet -> "field-set"
                is JournalOp.FieldDefSet -> "field-def"
                is JournalOp.DocTrash -> "doc-trash"
                JournalOp.DocRestore -> "doc-restore"
                JournalOp.DocDelete -> "doc-delete"
                JournalOp.DocUndelete -> "doc-undelete"
                is JournalOp.Relink -> "relink"
                is JournalOp.TagRename -> "tag-rename"
                is JournalOp.TagMerge -> "tag-merge"
                is JournalOp.TagStyle -> "tag-style"
                is JournalOp.SettingSet -> "setting-set"
                is JournalOp.Unknown -> null
            }
        val ops =
            listOf(
                JournalOp.TagAdd("t"),
                JournalOp.TagRemove("t", emptyList()),
                JournalOp.PropSet(SystemProperty.REVIEWED, null),
                JournalOp.FieldSet("amount", null),
                JournalOp.FieldDefSet("amount", null),
                JournalOp.DocTrash("x.pdf"),
                JournalOp.DocRestore,
                JournalOp.DocDelete,
                JournalOp.DocUndelete,
                JournalOp.Relink(sha2),
                JournalOp.TagRename("a", "b"),
                JournalOp.TagMerge("a", "b"),
                JournalOp.TagStyle("a", null, null),
                JournalOp.SettingSet("reviewMode", null),
            )
        for (op in ops) assertEquals(pinned(op), op.wire)
        assertEquals(
            setOf(
                "tag-add",
                "tag-remove",
                "prop-set",
                "field-set",
                "field-def",
                "doc-trash",
                "doc-restore",
                "doc-delete",
                "doc-undelete",
                "relink",
                "tag-rename",
                "tag-merge",
                "tag-style",
                "setting-set",
            ),
            ops.map { it.wire }.toSet(),
        )
    }

    @Test
    fun tagRemoveDotsWireShape() {
        val e = event(sha, JournalOp.TagRemove("t", listOf(Dot("d2", 7))))
        val p = fields(JournalCodec.encode(e))["p"]!!.jsonObject
        val dots = p["dots"]!!.jsonArray
        val first = dots[0].jsonArray
        assertEquals("d2", first[0].jsonPrimitive.content)
        assertEquals(7L, first[1].jsonPrimitive.content.toLong())
    }

    @Test
    fun propSetNullValueIsJsonNull() {
        val e = event(sha, JournalOp.PropSet(SystemProperty.OCR_ENGINE, null))
        val p = fields(JournalCodec.encode(e))["p"]!!.jsonObject
        assertTrue(p["value"] is JsonNull)
        val parsed = JournalCodec.decodeLineOrNull(JournalCodec.encode(e))!!
        assertEquals(null, (parsed.op as JournalOp.PropSet).value)
    }

    @Test
    fun fieldSetWireShapeAndRoundtrip() {
        val e = event(sha, JournalOp.FieldSet("amount", "42.50"))
        val p = fields(JournalCodec.encode(e))["p"]!!.jsonObject
        assertEquals("amount", p["key"]!!.jsonPrimitive.content)
        assertEquals("42.50", p["value"]!!.jsonPrimitive.content)
        val parsed = JournalCodec.decodeLineOrNull(JournalCodec.encode(e))!!
        assertEquals(e, parsed)
        // Null value clears.
        val cleared = event(sha, JournalOp.FieldSet("amount", null))
        val pc = fields(JournalCodec.encode(cleared))["p"]!!.jsonObject
        assertTrue(pc["value"] is JsonNull)
    }

    private fun propSetLine(
        key: String,
        value: String,
    ) = """{"v":1,"seq":1,"hlc":{"t":1,"c":0,"d":"x"},"dev":"x","doc":"$sha",""" +
        """"op":"prop-set","p":{"key":"$key","value":"$value"}}"""

    /**
     * What one line decodes to: an op this build does not know parses as [JournalOp.Unknown] (compared
     * here by its wire name), a structurally broken or blank line as nothing. Libraries written before
     * the field registry hold prop-set events for the well-known five: those keys decode as the
     * FieldSet they would be written as today, so metadata survives, while system-state keys stay
     * PropSet and unknown keys degrade to Unknown.
     */
    @Test
    fun eachLineDecodesToItsOpOrToNothing() {
        val cases =
            listOf(
                Triple(
                    "an unknown op parses as Unknown, not a crash",
                    """{"v":1,"seq":5,"hlc":{"t":1,"c":0,"d":"x"},"dev":"x","doc":null,""" +
                        """"op":"future-op","p":{"whatever":true}}""",
                    JournalOp.Unknown("future-op"),
                ),
                Triple(
                    "an unknown op with an empty payload parses as Unknown",
                    """{"v":1,"seq":6,"hlc":{"t":1,"c":0,"d":"x"},"dev":"x","doc":null,"op":"future-op","p":{}}""",
                    JournalOp.Unknown("future-op"),
                ),
                Triple(
                    "a known op parses as itself",
                    JournalCodec.encode(event(sha, JournalOp.TagAdd("t"))),
                    JournalOp.TagAdd("t"),
                ),
                Triple("garbage parses as nothing", "not json at all", null),
                Triple(
                    "an unknown prop-set key becomes an Unknown op",
                    propSetLine("bogus", "z"),
                    JournalOp.Unknown("prop-set"),
                ),
                Triple(
                    "a legacy title prop-set decodes as FieldSet",
                    propSetLine("title", "Invoice"),
                    JournalOp.FieldSet("title", "Invoice"),
                ),
                Triple(
                    "a legacy docDate prop-set decodes as FieldSet",
                    propSetLine("docDate", "2024-01-02"),
                    JournalOp.FieldSet("docDate", "2024-01-02"),
                ),
                Triple(
                    "a reviewed prop-set stays a PropSet",
                    propSetLine("reviewed", "true"),
                    JournalOp.PropSet(SystemProperty.REVIEWED, "true"),
                ),
                Triple("an empty line decodes as nothing", "", null),
                Triple("a blank line decodes as nothing", "   ", null),
            )
        for ((name, line, expected) in cases) {
            val op = JournalCodec.decodeLineOrNull(line)?.op
            assertEquals(expected, if (op is JournalOp.Unknown) JournalOp.Unknown(op.wire) else op, name)
        }
    }
}
