package dev.npn.app.ui.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.npn.app.ui.common.ConfirmDialog
import dev.npn.app.ui.common.LoadingIndicator
import dev.npn.app.ui.common.TechnicalDetails
import dev.npn.core.app.DocListItem
import dev.npn.core.model.FieldDef
import dev.npn.core.model.FieldParse
import dev.npn.core.model.FieldType
import dev.npn.core.model.reviewMarkerIsAuthoritative
import no_papers_needed.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * One save model for all editable document fields, in either responsive presentation. Field values
 * go into the document's draft as they are typed and are written by the draft store
 * ([DocumentDrafts.commit]) when a field loses focus, on Ctrl+S, when the app goes to the background
 * and when the document is left; every other action the panel offers is written at once through
 * [writes]. A status line under the panel says what the draft is doing, and offers Undo once a save
 * landed.
 */
@Composable
internal fun DocumentEditor(
    state: MetadataUiState,
    writes: DocumentWrites,
    preview: @Composable (Modifier) -> Unit,
    /**
     * Where the status line's "mark reviewed" button goes once the document is saved as reviewed: the
     * next document, or away when [hasNext] is false. Offered only where the reviewed marker is real.
     */
    onReviewNext: () -> Unit,
    hasNext: Boolean,
    modifier: Modifier = Modifier,
    /**
     * The compact detail's peek sheet state. Null (the wide layout and the side panel) keeps the
     * tabbed metadata panel this editor has always shown.
     */
    peekSheet: PeekSheetState? = null,
) {
    val item = state.document.item
    if (item == null) {
        if (state.document.resolving) {
            LoadingIndicator(modifier)
            return
        }
        // Trashed here, or deleted on another replica while the panel was open: say so rather
        // than leaving the surface empty.
        DocumentUnavailable(modifier)
        return
    }
    val editing = rememberDraftEditing(item.doc.docId, item, state.document.fieldDefs, writes)
    val onReview =
        if (state.document.reviewMode.reviewMarkerIsAuthoritative) {
            { editing.markReviewed(onReviewNext) }
        } else {
            null
        }
    if (peekSheet != null) {
        var pickedTab by rememberSaveable { mutableStateOf<PanelTab?>(null) }
        PeekDocumentSheet(
            item = editing.item,
            tagColors = state.vocabulary.tagColors,
            state = peekSheet,
            preview = preview,
            metadata = { metadataModifier ->
                MetadataTabs(
                    state = state,
                    editing = editing,
                    picked = pickedTab,
                    onPick = { pickedTab = it },
                    previewTab = null,
                    modifier = metadataModifier,
                )
            },
            statusBar = { EditorStatusBar(editing, onReview, hasNext, it) },
            modifier = modifier.imePadding().saveKeys(editing::commitDraft),
        )
        return
    }
    Column(modifier.imePadding().saveKeys(editing::commitDraft)) {
        MetadataPanel(
            state = state,
            editing = editing,
            previewTab = preview,
            modifier = Modifier.fillMaxSize().weight(1f),
        )
        EditorStatusBar(editing, onReview, hasNext)
    }
}

/**
 * The one place a document enters the drafts' "being edited" state: while it is on screen the resume
 * banner leaves its draft alone, and when the last editor showing it goes, the draft is saved (or a
 * failure kept for the banner). Every editor of a document uses this, so the detail screen, the wide
 * preview panel and the triage mode share one autosave and one undo story.
 */
@Composable
internal fun rememberDraftEditing(
    docId: String,
    item: DocListItem,
    fieldDefs: List<FieldDef>,
    writes: DocumentWrites,
): DraftEditing {
    val store = LocalDocumentDrafts.current
    // The document as the library holds it, the type each key is edited as (an unregistered key is
    // text) and the title as its draft shows it, kept per document: leaving one for the next disposes
    // the old document's effect after this composition moved on, and it must still save the old
    // document with the old values.
    val stored = key(docId) { rememberUpdatedState(item) }
    val types = key(docId) { rememberUpdatedState(fieldDefs.associate { it.key to it.type }) }
    val title =
        key(docId) { rememberUpdatedState((store.state[docId] ?: DocumentDraft()).overlay(item).doc.displayTitle) }
    val editing = remember(writes, store, docId) { DraftEditing(writes, store, docId, stored, types, title) }
    // Tell the store this document is on screen while the editor is composed, so the resume banner
    // never offers to open a draft that is already in front of the user (detail route, preview panel
    // or triage), and that the user left it once the last editor showing it goes.
    DisposableEffect(docId) {
        store.registerEditing(docId)
        onDispose {
            store.unregisterEditing(docId)
            store.left(docId, editing.persisted, title.value)
        }
    }
    // The app going to the background (or this screen under another one) is a way of leaving too,
    // and the last chance before the process may be killed.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { editing.commitDraft() }
    return editing
}

/**
 * One document's draft editing, with the autosave, undo and review rules the detail editor and the
 * Inbox triage mode share. As the panel's [MetadataActions], field values and the review flag go
 * into [store]'s draft for the document, measured against what the library holds ([stored]), and
 * everything else goes straight to [writes]. Tags are written at once, and each one that lands joins
 * the document's Undo. [title] is the document's, as its draft shows it, for the notice a save gives;
 * Undo puts back the stored reviewed marker.
 */
internal class DraftEditing(
    private val writes: DocumentWrites,
    private val store: DocumentDrafts,
    private val docId: String,
    private val stored: State<DocListItem>,
    private val types: State<Map<String, FieldType>>,
    private val title: State<String>,
) : MetadataActions,
    DocumentWrites by writes {
    /**
     * The document's draft. Snapshot state, read directly: a keystroke committed through [store]
     * must be visible to the very next composition, which a flow's later dispatch cannot guarantee.
     */
    val draft: DocumentDraft get() = store.state[docId] ?: DocumentDraft()

    /** The document as its draft shows it. */
    val item: DocListItem get() = draft.overlay(stored.value)

    /**
     * While this document cannot be written: a save is in flight, or the draft is not writable yet
     * (an unparseable date). Only controls that *trigger* a write follow it.
     */
    val writeBlocked: Boolean get() = draft.saving || !draft.writable

    /** What the library holds. */
    val persisted: Map<String, String> get() = stored.value.doc.fields

    fun undo() = store.undo(docId)

    fun discard() = store.discard(docId)

    /**
     * The status bar's "mark reviewed", in the detail editor and the triage mode: one save of the
     * draft and the marker, then [onSaved] once both landed. Its Undo puts the marker back along with
     * the fields. A draft that cannot be written, or a save already running, makes this the same
     * no-op or queued save as any other commit.
     */
    fun markReviewed(onSaved: () -> Unit) =
        store.commit(docId, persisted, title.value, reviewed = true, wasReviewed = stored.value.doc.reviewed, onSaved)

    override fun commitField(
        key: String,
        entry: FieldParse,
    ) {
        val type = types.value[key] ?: FieldType.TEXT
        when (entry) {
            is FieldParse.Ok -> store.field(docId, key, entry.canonical, persisted[key], type)
            is FieldParse.Invalid -> store.field(docId, key, entry.raw, persisted[key], type, refused = true)
        }
    }

    override fun commitDraft() = store.commit(docId, persisted, title.value)

    // Removing a field is a finished edit, like a field losing focus.
    override fun removeField(key: String) {
        store.field(docId, key, null, persisted[key])
        commitDraft()
    }

    // Saves the draft along with the flag, like the status line's "reviewed" button.
    override fun setReviewed(reviewed: Boolean) =
        store.commit(docId, persisted, title.value, reviewed = reviewed, wasReviewed = stored.value.doc.reviewed)

    override fun addTag(
        tag: String,
        onLanded: () -> Unit,
    ) = writes.addTag(tag) {
        tagged(tag, added = true)
        onLanded()
    }

    override fun removeTag(
        tag: String,
        onLanded: () -> Unit,
    ) = writes.removeTag(tag) {
        tagged(tag, added = false)
        onLanded()
    }

    override fun addTagWithStyle(
        tag: String,
        color: String?,
        onLanded: () -> Unit,
    ) = writes.addTagWithStyle(tag, color) {
        tagged(tag, added = true)
        onLanded()
    }

    private fun tagged(
        tag: String,
        added: Boolean,
    ) = store.tagged(docId, title.value, tag, added)

    // Once the suggestion lands, the store drops the draft it replaces. A failed write keeps it, and
    // typing during the write is a later edit that the accepted suggestion must not discard.
    override fun acceptAiMetadata(
        key: String,
        onStart: (String) -> Boolean,
        onFinished: (Boolean) -> Unit,
    ) = writes.acceptAiMetadata(
        key,
        onStart = { value -> onStart(value) && store.beginAcceptance(docId, key, value) },
        onFinished = { accepted ->
            store.finishAcceptance(docId, accepted)
            onFinished(accepted)
        },
    )
}

/**
 * What the document's draft is doing, under the panel, and the "mark reviewed" button. Shown only
 * when there is something to say: a draft that cannot be written yet (with Discard), a save that
 * failed (with Retry and Discard), a save running, or one that landed (with Undo). A draft the
 * editor will save by itself says nothing.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EditorStatusBar(
    editing: DraftEditing,
    onReview: (() -> Unit)?,
    hasNext: Boolean,
    modifier: Modifier = Modifier,
) {
    val draft = editing.draft
    var confirmDiscard by rememberSaveable { mutableStateOf(false) }
    val status =
        when {
            !draft.writable -> stringResource(Res.string.detail_draft_invalid)
            draft.error != null -> stringResource(Res.string.ux_save_failed_summary)
            draft.saving -> stringResource(Res.string.detail_saving)
            draft.undo != null || draft.saved -> stringResource(Res.string.detail_saved)
            else -> null
        }
    if (status == null && onReview == null) return
    val problem = draft.error != null || !draft.writable
    val statusColor = if (problem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    Column(modifier) {
        HorizontalDivider()
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                status?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = statusColor,
                        // Announce save progress and outcome to assistive tech as it changes; an error is
                        // assertive so it interrupts, the rest are polite. The text itself is the message.
                        modifier =
                            Modifier.semantics {
                                liveRegion =
                                    if (draft.error != null) LiveRegionMode.Assertive else LiveRegionMode.Polite
                            },
                    )
                }
                if (draft.undo != null && !draft.saving) {
                    TextButton(onClick = editing::undo) { Text(stringResource(Res.string.library_undo)) }
                }
                if (draft.error != null && draft.writable) {
                    TextButton(
                        onClick = editing::commitDraft,
                        enabled = !draft.saving,
                    ) { Text(stringResource(Res.string.common_retry)) }
                }
                if (problem && draft.dirty) {
                    TextButton(onClick = { confirmDiscard = true }, enabled = !draft.saving) {
                        Text(stringResource(Res.string.ux_discard_short))
                    }
                }
            }
            if (draft.error != null) TechnicalDetails(draft.error)
            onReview?.let {
                Button(onClick = it, enabled = !draft.saving && draft.writable) {
                    Text(stringResource(if (hasNext) Res.string.ux_review_next else Res.string.ux_review_finish))
                }
            }
        }
        if (confirmDiscard) {
            ConfirmDialog(
                title = stringResource(Res.string.ux_discard),
                message = stringResource(Res.string.ux_discard_prompt),
                confirmLabel = stringResource(Res.string.ux_discard),
                onConfirm = {
                    confirmDiscard = false
                    editing.discard()
                },
                onDismiss = { confirmDiscard = false },
            )
        }
    }
}
