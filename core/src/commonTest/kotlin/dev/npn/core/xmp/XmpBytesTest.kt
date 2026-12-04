package dev.npn.core.xmp

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import kotlin.test.Test

class XmpBytesTest {
    private val packet = "<?xpacket?><npn:documentId>abc</npn:documentId>"

    @Test
    fun decodesThePacketWhateverItsEncodingAndBom() {
        val cases =
            listOf(
                "plain UTF-8" to packet.encodeToByteArray(),
                "UTF-8 with a byte BOM, stripped" to byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
                    packet.encodeToByteArray(),
                // A source that carried U+FEFF as data (no byte-level BOM) still parses cleanly.
                "an encoded leading U+FEFF without a byte BOM, stripped" to "\uFEFF$packet".encodeToByteArray(),
                "UTF-16 BE with a BOM" to utf16WithBom(packet, bigEndian = true),
                "UTF-16 LE with a BOM" to utf16WithBom(packet, bigEndian = false),
            )
        for ((name, bytes) in cases) withClue(name) { decodeXmpBytes(bytes) shouldBe packet }
    }

    @Test
    fun utf16BeRoundTripsThroughParser() {
        val xml = "<x><dc:subject><rdf:Bag><rdf:li>invoice</rdf:li></rdf:Bag></dc:subject></x>"
        val decoded = decodeXmpBytes(utf16WithBom(xml, bigEndian = true))
        XmpParser.parse(decoded).tags shouldBe listOf("invoice")
    }

    private fun utf16WithBom(
        text: String,
        bigEndian: Boolean,
    ): ByteArray {
        val body = ByteArray(text.length * 2)
        for ((i, ch) in text.withIndex()) {
            val high = ((ch.code shr 8) and 0xFF).toByte()
            val low = (ch.code and 0xFF).toByte()
            body[i * 2] = if (bigEndian) high else low
            body[i * 2 + 1] = if (bigEndian) low else high
        }
        val bom = byteArrayOf(0xFE.toByte(), 0xFF.toByte())
        return (if (bigEndian) bom else bom.reversedArray()) + body
    }
}
