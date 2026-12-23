package dev.npn

import androidx.test.platform.app.InstrumentationRegistry
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.SecurityProvider
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/** Encrypted PDFs open with the BouncyCastle resources the APK leaves out (`packaging.resources`). */
class EncryptedPdfTest {
    @Before
    fun loadFonts() = PDFBoxResourceLoader.init(InstrumentationRegistry.getInstrumentation().targetContext)

    @Test
    fun aPdfReadableWithoutAPasswordOpensUnderEveryEncryption() {
        for ((keyLength, aes) in listOf(40 to false, 128 to false, 128 to true, 256 to true)) {
            PDDocument.load(encryptedPdf(keyLength, aes)).use { document ->
                assertTrue(document.isEncrypted)
                assertEquals("$keyLength bits, AES $aes", TEXT, PDFTextStripper().getText(document).trim())
            }
        }
    }

    @Test
    fun theBouncyCastleProviderWorksWithoutThePostQuantumTables() {
        val provider = SecurityProvider.getProvider()
        val tables = listOf("picnic/lowmc", "sike/p434", "sike/p503", "sike/p610", "sike/p751")
        for (table in tables) {
            assertNull(provider.javaClass.getResource("/org/bouncycastle/pqc/crypto/$table.properties"))
        }

        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding", provider)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(ByteArray(AES_KEY_BYTES), "AES"))
        assertEquals(AES_KEY_BYTES, cipher.doFinal(ByteArray(1)).size)
    }

    private fun encryptedPdf(
        keyLength: Int,
        aes: Boolean,
    ): ByteArray =
        PDDocument().use { document ->
            val page = PDPage()
            document.addPage(page)
            PDPageContentStream(document, page).use { content ->
                content.beginText()
                content.setFont(PDType1Font.HELVETICA, 12f)
                content.newLineAtOffset(50f, 700f)
                content.showText(TEXT)
                content.endText()
            }
            val policy = StandardProtectionPolicy("owner", "", AccessPermission())
            policy.encryptionKeyLength = keyLength
            policy.isPreferAES = aes
            document.protect(policy)
            ByteArrayOutputStream().also { document.save(it) }.toByteArray()
        }

    private companion object {
        const val TEXT = "Electricity invoice"
        const val AES_KEY_BYTES = 16
    }
}
