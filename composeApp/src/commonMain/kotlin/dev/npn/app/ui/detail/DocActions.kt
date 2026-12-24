package dev.npn.app.ui.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import dev.npn.app.platform.DocumentSource
import dev.npn.app.platform.PdfPrinter
import dev.npn.app.platform.exportPdf
import dev.npn.app.platform.rememberPdfPrinter
import dev.npn.app.platform.sharePdf
import dev.npn.app.platform.supportsSharing
import dev.npn.app.ui.common.ConfirmDialog
import dev.npn.app.ui.common.TextInputDialog
import dev.npn.app.ui.common.TooltipIconButton
import dev.npn.app.ui.common.TopBarAction
import dev.npn.app.ui.common.TopBarActions
import dev.npn.app.ui.common.formatUsd
import dev.npn.app.ui.common.uiText
import dev.npn.app.ui.icons.Icons
import dev.npn.app.ui.icons.filled.AutoAwesome
import dev.npn.app.ui.icons.filled.ContentCut
import dev.npn.app.ui.icons.filled.Delete
import dev.npn.app.ui.icons.filled.Edit
import dev.npn.app.ui.icons.filled.PictureAsPdf
import dev.npn.app.ui.icons.filled.Print
import dev.npn.app.ui.icons.filled.Refresh
import dev.npn.app.ui.icons.filled.Save
import dev.npn.app.ui.icons.filled.Share
import dev.npn.core.ai.AiRunEstimate
import dev.npn.core.app.AiOcrOffer
import dev.npn.core.app.Doc
import dev.npn.core.app.DocListItem
import dev.npn.core.fs.NpnPaths
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.dialogs.FileKitDialogSettings
import io.github.vinceglb.filekit.dialogs.compose.rememberFileSaverLauncher
import no_papers_needed.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

/** Which document-action dialog is open, if any. */
private enum class DocActionDialog { RENAME, TRASH, BAKE, SPLIT, AI_OCR }

/**
 * What the document actions do, all at once rather than through the document's draft.
 * [DocDetailViewModel] implements it; results are its messages.
 */
interface DocumentActions {
    fun rename(newFileName: String)

    fun reOcr()

    /** Re-read the text with the AI (vision) engine; a long document is confirmed first. */
    fun ocrWithAi()

    /** Split into one document per [segments] entry; the original goes to the trash. */
    fun split(segments: List<IntRange>)

    /** Rewrite the library file with the document's metadata. */
    fun bakeInPlace()

    /**
     * Write a copy carrying the document's metadata through [write] (to a file the user picked), which
     * is false when the copy it was handed could not be read.
     */
    fun exportBakedCopy(write: suspend (DocumentSource) -> Boolean)

    /** Hand such a copy to the platform's share sheet through [share], false as in [exportBakedCopy]. */
    fun shareBakedCopy(share: suspend (DocumentSource) -> Boolean)

    /** Print the document's own bytes through the platform's print service, [printer]. */
    fun printDocument(printer: PdfPrinter)

    /** Move the document to the trash. */
    fun trash()
}

/**
 * [actions] acting on the document as its draft shows it: those that read its metadata (a shared,
 * exported or baked copy, a split, whose parts copy it) save the draft first and run once it landed
 * ([DocumentDrafts.whenSaved]). While a typed value does not fit its field nothing can be saved, so
 * they do not run, and [DocumentDrafts.notices] says why. [persisted] and [title] are the document's,
 * as the library holds it and as its draft shows it.
 */
internal class SavedFirstActions(
    private val actions: DocumentActions,
    private val drafts: DocumentDrafts,
    private val docId: String,
    private val persisted: State<Map<String, String>>,
    private val title: State<String>,
) : DocumentActions by actions {
    private fun afterSave(action: () -> Unit) {
        if (!drafts.whenSaved(docId, persisted.value, title.value, action)) {
            drafts.notices.message(uiText(Res.string.detail_action_needs_saved_draft))
        }
    }

    override fun split(segments: List<IntRange>) = afterSave { actions.split(segments) }

    override fun bakeInPlace() = afterSave(actions::bakeInPlace)

    override fun exportBakedCopy(write: suspend (DocumentSource) -> Boolean) =
        afterSave { actions.exportBakedCopy(write) }

    override fun shareBakedCopy(share: suspend (DocumentSource) -> Boolean) =
        afterSave { actions.shareBakedCopy(share) }
}

/**
 * Shared document actions: a share/export button plus an overflow menu with rename, re-run OCR,
 * split, bake-in-place and trash, and a print action (an icon beside share on a wide bar, a menu
 * item on a compact one). Used by the detail screen's top bar and by the library's side-panel
 * preview header, so both surfaces offer the same operations. Owns the confirmation dialogs;
 * [state] says which actions are busy or offered.
 *
 * A document that left the library (trashed, or split into new documents) says so in
 * [DetailUiState.left], which the host follows to close itself. A [compact] bar keeps every action
 * in the overflow menu.
 */
@Composable
fun DocActions(
    item: DocListItem,
    state: DetailUiState,
    actions: DocumentActions,
    compact: Boolean,
) {
    var dialog by rememberSaveable { mutableStateOf<DocActionDialog?>(null) }
    val printer = rememberPdfPrinter()
    val print = { actions.printDocument(printer) }

    // A wide bar offers print beside share/export; a compact one keeps it in the overflow menu with
    // the rest, so the few icons that fit are not crowded out.
    if (!compact) {
        TooltipIconButton(
            icon = Icons.Filled.Print,
            label = stringResource(Res.string.detail_print),
            onClick = print,
            enabled = item.doc.isPrintable && !state.printing,
        )
    }
    ShareOrExportButton(
        exportName = exportName(item),
        onExport = { file -> actions.exportBakedCopy { copy -> exportPdf(file, copy) } },
        onShare = { fileName -> actions.shareBakedCopy { copy -> sharePdf(fileName, copy) } },
    )
    DocActionsMenu(
        compact = compact,
        state = state,
        printable = item.doc.isPrintable,
        actions = actions,
        onPrint = print,
        onOpenDialog = { dialog = it },
    )
    DocActionDialogs(
        dialog = dialog,
        fileName = NpnPaths.stripPdfExtension(NpnPaths.fileName(item.doc.relPath)),
        pageCount = state.pageCount.count,
        aiOcr = state.aiOcr,
        actions = actions,
        onDismiss = { dialog = null },
    )
}

/** Share on platforms with a share sheet (Android), save-to-file elsewhere (desktop). */
@Composable
private fun ShareOrExportButton(
    exportName: String,
    onExport: (PlatformFile) -> Unit,
    onShare: (fileName: String) -> Unit,
) {
    val saver =
        rememberFileSaverLauncher(
            dialogSettings = FileKitDialogSettings.createDefault(),
        ) { file: PlatformFile? ->
            if (file != null) onExport(file)
        }

    if (supportsSharing()) {
        TooltipIconButton(
            icon = Icons.Filled.Share,
            label = stringResource(Res.string.detail_share_baked_copy),
            onClick = { onShare("$exportName.pdf") },
        )
    } else {
        TooltipIconButton(
            icon = Icons.Filled.Save,
            label = stringResource(Res.string.detail_export_baked_copy),
            onClick = { saver.launch(suggestedName = exportName, defaultExtension = "pdf") },
        )
    }
}

@Composable
private fun DocActionsMenu(
    compact: Boolean,
    state: DetailUiState,
    printable: Boolean,
    actions: DocumentActions,
    onPrint: () -> Unit,
    onOpenDialog: (DocActionDialog) -> Unit,
) {
    val reindexing = state.reindexing
    val aiOcr = state.aiOcr
    val rename =
        TopBarAction(
            Icons.Filled.Edit,
            stringResource(Res.string.detail_rename_file),
            onClick = { onOpenDialog(DocActionDialog.RENAME) },
        )
    val reOcr =
        TopBarAction(
            icon = Icons.Filled.Refresh,
            label = stringResource(if (reindexing) Res.string.detail_rerunning_ocr else Res.string.detail_rerun_ocr),
            onClick = actions::reOcr,
            enabled = !reindexing,
        )
    val split =
        TopBarAction(
            icon = Icons.Filled.ContentCut,
            label =
                stringResource(if (state.splitting) Res.string.detail_splitting else Res.string.detail_split_document),
            onClick = { onOpenDialog(DocActionDialog.SPLIT) },
            enabled = state.pageCount.count > 1 && !state.splitting,
        )
    val bake =
        TopBarAction(
            icon = Icons.Filled.PictureAsPdf,
            label =
                stringResource(
                    if (state.baking) Res.string.detail_baking else Res.string.detail_bake_metadata_in_place,
                ),
            onClick = { onOpenDialog(DocActionDialog.BAKE) },
            enabled = !state.baking,
        )
    // Hidden only without an endpoint: there the action can do nothing but explain itself, and this
    // menu is not where AI gets introduced. Length never hides or disables it — a long document is
    // the case the vision model is most wanted for — so the label just says so, and the
    // confirmation carries the cost.
    val aiOcrAction =
        if (aiOcr == AiOcrOffer.Unavailable) {
            null
        } else {
            TopBarAction(
                icon = Icons.Filled.AutoAwesome,
                label =
                    if (aiOcr is AiOcrOffer.Large) {
                        stringResource(Res.string.detail_ai_ocr_large, aiOcr.pages)
                    } else {
                        stringResource(Res.string.detail_ai_ocr)
                    },
                onClick = {
                    if (aiOcr is AiOcrOffer.Large) onOpenDialog(DocActionDialog.AI_OCR) else actions.ocrWithAi()
                },
                enabled = !reindexing,
            )
        }
    val trash =
        TopBarAction(
            Icons.Filled.Delete,
            stringResource(Res.string.detail_trash),
            onClick = { onOpenDialog(DocActionDialog.TRASH) },
        )
    val print =
        TopBarAction(
            icon = Icons.Filled.Print,
            label = stringResource(Res.string.detail_print),
            onClick = onPrint,
            enabled = printable && !state.printing,
        )
    // A wide bar promotes the direct document edits to icons; AI OCR and bake-in-place stay one tap
    // away in the overflow, and print is both beside share/export above and in this menu. A compact
    // bar — and the narrow side-panel header — keep everything in the overflow so the few icons that
    // fit there are not crowded out.
    TopBarActions(
        inline = if (compact) emptyList() else listOf(rename, reOcr, split, trash),
        overflow =
            if (compact) {
                listOfNotNull(rename, reOcr, aiOcrAction, split, print, bake, trash)
            } else {
                listOfNotNull(aiOcrAction, print, bake)
            },
        overflowLabel = stringResource(Res.string.detail_more_actions),
    )
}

@Composable
private fun DocActionDialogs(
    dialog: DocActionDialog?,
    /** The document's file name without `.pdf`, which a rename adds back. */
    fileName: String,
    pageCount: Int,
    aiOcr: AiOcrOffer,
    actions: DocumentActions,
    onDismiss: () -> Unit,
) {
    when (dialog) {
        DocActionDialog.RENAME -> {
            TextInputDialog(
                title = stringResource(Res.string.detail_rename_file),
                label = stringResource(Res.string.detail_new_file_name),
                initial = fileName,
                confirmLabel = stringResource(Res.string.detail_rename),
                confirmEnabled = { it.isNotBlank() && it.trim() != fileName },
                onConfirm = {
                    actions.rename(it)
                    onDismiss()
                },
                onDismiss = onDismiss,
            )
        }

        DocActionDialog.TRASH -> {
            ConfirmDialog(
                title = stringResource(Res.string.detail_trash_document),
                message = stringResource(Res.string.detail_trash_prompt),
                confirmLabel = stringResource(Res.string.detail_trash),
                destructive = true,
                onConfirm = {
                    onDismiss()
                    actions.trash()
                },
                onDismiss = onDismiss,
            )
        }

        DocActionDialog.BAKE -> {
            ConfirmDialog(
                title = stringResource(Res.string.detail_bake_metadata_in_place),
                message = stringResource(Res.string.detail_bake_prompt),
                confirmLabel = stringResource(Res.string.detail_bake_in_place),
                onConfirm = {
                    onDismiss()
                    actions.bakeInPlace()
                },
                onDismiss = onDismiss,
            )
        }

        DocActionDialog.AI_OCR -> {
            // Only reachable for a long document; a plain one runs straight off the menu item.
            val large = aiOcr as? AiOcrOffer.Large
            val pages = large?.pages ?: pageCount
            val estimate = large?.estimate
            ConfirmDialog(
                title = stringResource(Res.string.detail_ai_ocr),
                confirmLabel = stringResource(Res.string.detail_ai_ocr_confirm),
                onConfirm = {
                    onDismiss()
                    actions.ocrWithAi()
                },
                onDismiss = onDismiss,
            ) {
                androidx.compose.foundation.layout.Column(
                    verticalArrangement =
                        androidx.compose.foundation.layout.Arrangement
                            .spacedBy(4.dp),
                ) {
                    androidx.compose.material3.Text(stringResource(Res.string.detail_ai_ocr_large_prompt, pages))
                    if (estimate != null) AiOcrEstimate(estimate)
                }
            }
        }

        DocActionDialog.SPLIT -> {
            SplitDialog(
                pageCount = pageCount,
                onConfirm = { segments ->
                    onDismiss()
                    actions.split(segments)
                },
                onDismiss = onDismiss,
            )
        }

        null -> {}
    }
}

/**
 * Whether [this] can be printed: a PDF whose file the library still has. A missing document keeps
 * its metadata but has no bytes to send, and the library never prints anything else.
 */
internal val Doc.isPrintable: Boolean
    get() = !missing && NpnPaths.isPdf(relPath)

/**
 * The name, without its extension, that a shared or saved copy of [item] gets: its title as one
 * file name, never a path. A separator becomes `_`, leading and trailing dots go (no `..`, no
 * hidden file), and a dot inside the title stays; a title with nothing left gives "document".
 */
internal fun exportName(item: DocListItem): String =
    NpnPaths.sanitizeSegment(NpnPaths.stripPdfExtension(item.doc.displayTitle)).ifBlank { "document" }

/** The OCR estimate does not promise a cap: page processing is not bounded by the edit-run cap. */
@Composable
internal fun AiOcrEstimate(estimate: AiRunEstimate) {
    val cost = estimate.estimatedCostUsd
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (estimate.priceKnown && cost != null) {
            Text(stringResource(Res.string.ai_spend_estimate_tokens, estimate.inputTokens))
            Text(stringResource(Res.string.ai_spend_estimate_cost, formatUsd(cost)))
        } else {
            Text(stringResource(Res.string.ai_spend_estimate_tokens_only, estimate.inputTokens))
        }
    }
}
