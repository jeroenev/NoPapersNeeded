package dev.npn.core.mail

import kotlinx.coroutines.test.runTest
import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import java.util.Locale
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MailPdfTest {
    private val message =
        MailMessage(
            MailEnvelope(
                uid = 7,
                from = "Sender <sender@example.com>",
                to = "Me <me@example.com>",
                subject = "Invoice March",
                dateMillis = 1_700_000_000_000,
                attachments = emptyList(),
            ),
            bodyText = "Hello,\n\nPlease find the invoice attached.\n\nRegards",
            attachments = emptyList(),
        )

    @Test
    fun thePdfShowsHeadersAndThePlainTextBody() =
        runTest {
            val bytes = assertNotNull(PdfBoxMailPdfRenderer().render(message))
            Loader.loadPDF(bytes).use { document ->
                val text = PDFTextStripper().getText(document)
                assertTrue(text.contains("From: Sender <sender@example.com>"), text)
                assertTrue(text.contains("To: Me <me@example.com>"), text)
                assertTrue(text.contains("Subject: Invoice March"), text)
                assertTrue(text.contains("Date: "), text)
                assertTrue(text.contains("Please find the invoice attached."), text)
            }
        }

    @Test
    fun theSameMessageAlwaysMakesTheSameBytes() =
        runTest {
            val renderer = PdfBoxMailPdfRenderer()
            assertContentEquals(assertNotNull(renderer.render(message)), assertNotNull(renderer.render(message)))
        }

    /**
     * The same email read on devices in other time zones, or with other languages, is the same
     * document: a message without a Message-ID is known again only by its bytes.
     */
    @Test
    fun theBytesDoNotDependOnTheDevicesZoneOrLocale() =
        runTest {
            val renderer = PdfBoxMailPdfRenderer()
            val inBrussels = underDefaults("Europe/Brussels", Locale.GERMANY) { renderer.render(message) }
            val inHonolulu = underDefaults("Pacific/Honolulu", Locale.US) { renderer.render(message) }
            assertContentEquals(assertNotNull(inBrussels), assertNotNull(inHonolulu))
        }

    /** The date is the sender's, with the offset its Date header gave, whatever this device's zone. */
    @Test
    fun theDateIsTheSendersWithItsOffset() =
        runTest {
            // 1_700_000_000_000 is 2023-11-14 22:13 UTC.
            val sentFromBrussels = message.copy(dateOffsetSeconds = 3600)
            val sentFromHonolulu = message.copy(dateOffsetSeconds = -10 * 3600)
            val text =
                underDefaults("Asia/Tokyo", Locale.JAPAN) {
                    text(assertNotNull(PdfBoxMailPdfRenderer().render(sentFromBrussels))) +
                        text(assertNotNull(PdfBoxMailPdfRenderer().render(sentFromHonolulu))) +
                        text(assertNotNull(PdfBoxMailPdfRenderer().render(message)))
                }
            assertTrue(text.contains("Date: 2023-11-14 23:13 UTC+01:00"), text)
            assertTrue(text.contains("Date: 2023-11-14 12:13 UTC-10:00"), text)
            // No offset known (no Date header, or one without a zone): UTC, said so.
            assertTrue(text.contains("Date: 2023-11-14 22:13 UTC+00:00"), text)
        }

    /** [block] with the JVM's default zone and locale set as another device's would be. */
    private suspend fun <T> underDefaults(
        zone: String,
        locale: Locale,
        block: suspend () -> T,
    ): T {
        val zoneBefore = TimeZone.getDefault()
        val localeBefore = Locale.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(zone))
            Locale.setDefault(locale)
            return block()
        } finally {
            TimeZone.setDefault(zoneBefore)
            Locale.setDefault(localeBefore)
        }
    }

    /** No font draws a tab or a control character: they printed as `?`. */
    @Test
    fun tabsAndControlCharactersDoNotPrintAsQuestionMarks() =
        runTest {
            val tabbed =
                message.withEnvelope { copy(subject = "Invoice\tMarch") }.copy(
                    bodyText = "Item\tPrice\nPaper\t3\u000C\u200B\uFEFF euro",
                )
            val text = text(assertNotNull(PdfBoxMailPdfRenderer().render(tabbed)))
            assertFalse(text.contains('?'), text)
            assertTrue(text.contains("Item"), text)
            assertTrue(text.contains("euro"), text)
        }

    private fun text(bytes: ByteArray): String = Loader.loadPDF(bytes).use { PDFTextStripper().getText(it) }

    @Test
    fun textBeyondLatinIsKeptAndWhatTheFontLacksIsMarked() =
        runTest {
            val greek =
                message
                    .withEnvelope {
                        copy(
                            subject = "Τιμολόγιο",
                        )
                    }.copy(bodyText = "Счёт № 42 · Zürich 12,50 € · 請求書")
            val bytes = assertNotNull(PdfBoxMailPdfRenderer().render(greek))
            Loader.loadPDF(bytes).use { document ->
                val text = PDFTextStripper().getText(document)
                assertTrue(text.contains("Subject: Τιμολόγιο"), text)
                assertTrue(text.contains("Счёт № 42 · Zürich 12,50 €"), text)
                assertTrue(text.contains("???"), text)
            }
        }

    /** A body that is one long unbroken token (an encoded blob in a text part) is cut into lines at once. */
    @Test
    fun aVeryLongWordIsWrappedInLinearTime() =
        runTest {
            val blob = "A".repeat(400_000)
            val started = System.nanoTime()
            val bytes = assertNotNull(PdfBoxMailPdfRenderer().render(message.copy(bodyText = blob)))
            val seconds = (System.nanoTime() - started) / 1e9
            assertTrue(seconds < 20, "took $seconds s")
            Loader.loadPDF(bytes).use { document -> assertTrue(document.numberOfPages > 10) }
        }
}
