package dev.npn.core.journal

import dev.npn.core.fs.sha256Bytes
import dev.npn.core.journal.JournalSourceRead.Retryable
import dev.npn.core.journal.JournalSourceRead.Unsupported
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class JournalSourceReadersTest {
    private val actor = "12345678-1234-4234-9234-123456789abc"
    private val doc = "a".repeat(64)

    private fun event(seq: Long = 1L) =
        JournalEvent(
            version = JournalEventVersions.V1,
            seq = seq,
            hlc = Hlc(1000L, seq.toInt(), actor),
            dev = actor,
            doc = doc,
            op = JournalOp.TagAdd("invoice"),
        )

    private fun objectPath(bytes: ByteArray): String = JournalPaths.objectPath(sha256Bytes(bytes))

    /**
     * What [StorageV2Reader] makes of an object's text at its own path: a version is required and no
     * prefix of a torn object applies; an unknown op or event version blocks the source rather than
     * being skipped.
     */
    @Test
    fun v2ReadsEachObjectAsItsTextSays() {
        val encoded = JournalCodec.encode(event())
        val unknownOp =
            """{"v":1,"seq":1,"hlc":{"t":1,"c":0,"d":"$actor"},"dev":"$actor","doc":null,"op":"future","p":{}}"""
        val cases: List<Triple<String, String, KClass<out JournalSourceRead>>> =
            listOf(
                Triple("a line without a version", encoded.replaceFirst("\"v\":1,", ""), Retryable::class),
                Triple("a torn last line", "$encoded\n{", Retryable::class),
                Triple("an unknown event version", encoded.replaceFirst("\"v\":1", "\"v\":99"), Unsupported::class),
                Triple("a gap in the sequence", JournalCodec.encodeLines(listOf(event(1), event(3))), Retryable::class),
                Triple("duplicate JSON keys", unknownOp.replaceFirst("\"v\":1,", "\"v\":1,\"v\":1,"), Retryable::class),
                Triple("an unknown operation", unknownOp, Unsupported::class),
                Triple("a string version", unknownOp.replace("\"v\":1", "\"v\":\"1\""), Retryable::class),
            )
        for ((name, text, expected) in cases) {
            val bytes = text.encodeToByteArray()
            assertEquals(expected, StorageV2Reader.read(objectPath(bytes), bytes)::class, name)
        }
    }

    @Test
    fun v2RejectsHashMismatch() {
        val valid = JournalCodec.encode(event()).encodeToByteArray()
        assertIs<Retryable>(StorageV2Reader.read(JournalPaths.objectPath("0".repeat(64)), valid))
    }

    @Test
    fun v2AcceptsACompleteTransaction() {
        val events = listOf(event(1), event(2))
        val bytes = JournalCodec.encodeLines(events).encodeToByteArray()
        val accepted = assertIs<JournalSourceRead.Accepted>(StorageV2Reader.read(objectPath(bytes), bytes))
        assertEquals(events, accepted.events.map { it.event })
    }

    @Test
    fun v2ChecksTheHashItIsHandedRatherThanHashingAgain() {
        val bytes = JournalCodec.encode(event()).encodeToByteArray()

        // The bytes match their path; only the handed hash does not, so a reader that re-hashed
        // would accept them.
        assertIs<Retryable>(
            StorageV2Reader.read(objectPath(bytes), bytes, contentHash = "0".repeat(64)),
        )
        assertIs<JournalSourceRead.Accepted>(StorageV2Reader.read(objectPath(bytes), bytes, sha256Bytes(bytes)))
    }

    @Test
    fun unknownOperationPayloadIsPreserved() {
        val line =
            """{"v":1,"seq":1,"hlc":{"t":1,"c":0,"d":"$actor"},"dev":"$actor","doc":null,"op":"future","p":{"x":true}}"""
        val decoded = EventDecoderRegistry.decode(line).event.op
        assertIs<JournalOp.Unknown>(decoded)
        assertTrue(decoded.payload.containsKey("x"))
        assertTrue(JournalCodec.encode(event().copy(op = decoded)).contains("\"x\":true"))
    }
}
