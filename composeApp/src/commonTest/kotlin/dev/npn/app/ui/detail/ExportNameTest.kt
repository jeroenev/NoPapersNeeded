package dev.npn.app.ui.detail

import dev.npn.core.testing.doc
import dev.npn.core.testing.listItem
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import kotlin.test.Test

/** The name a shared or saved copy gets is one file name made from the title, never a path. */
class ExportNameTest {
    @Test
    fun theNameIsOneFileNameMadeFromTheTitle() {
        val cases =
            listOf(
                Triple("a slash in the title is no folder", "Invoices/October", "Invoices_October"),
                Triple("a title cannot climb out of the folder it is written to", "../cached.pdf", "_cached"),
                Triple("a title of only dots cannot climb out either", "..", "document"),
                Triple("a title cannot name an absolute path", "/abs.pdf", "_abs"),
                Triple("a dot inside the title stays", "Invoice no. 12", "Invoice no. 12"),
                Triple("a trailing .PDF goes", "Report.PDF", "Report"),
                Triple("a blank title falls back to the file name", "   ", "scan"),
                Triple("no title falls back to the file name", null, "scan"),
            )
        for ((name, title, expected) in cases) {
            withClue(name) {
                exportName(listItem(doc("doc-1", fileName = "scan.pdf", title = title))) shouldBe expected
            }
        }
    }
}
