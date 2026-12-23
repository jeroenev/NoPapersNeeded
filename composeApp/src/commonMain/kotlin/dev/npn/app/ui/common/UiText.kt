package dev.npn.app.ui.common

import androidx.compose.material3.SnackbarDuration
import androidx.compose.runtime.Composable
import dev.npn.core.index.MetadataWriteBlocked
import dev.npn.core.index.WriteBlock
import dev.npn.core.secrets.SecretFailure
import dev.npn.core.secrets.SecretStoreException
import kotlinx.coroutines.flow.MutableStateFlow
import no_papers_needed.composeapp.generated.resources.*
import org.jetbrains.compose.resources.PluralStringResource
import org.jetbrains.compose.resources.ResourceEnvironment
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * Text a viewmodel hands the UI, which resolves it in the app's language. [Res] and [Plural] name
 * a whole-sentence resource and the arguments for its placeholders, in order; an argument may be a
 * [UiText] itself, resolved first. [Raw] is text that is never translated: the user's own, such as
 * a file name, or a failure's message.
 */
sealed interface UiText {
    data class Res(
        val res: StringResource,
        val args: List<Any> = emptyList(),
    ) : UiText

    /** A plural resource, its form picked by [quantity]. */
    data class Plural(
        val res: PluralStringResource,
        val quantity: Int,
        val args: List<Any> = emptyList(),
    ) : UiText

    data class Raw(
        val value: String,
    ) : UiText
}

/**
 * One-shot message presented by the UI, normally in a snackbar, with an optional [action] such as
 * Undo. See [MessagesViewModel] for how messages are sent and [SnackbarMessages] for how they show.
 */
data class UiMessage(
    val text: UiText,
    val action: Action? = null,
) {
    /**
     * The snackbar's action button: [label], and [onPerform] run when the user taps it. A message
     * with an action stays up [duration]; the default is Long rather than Material's indefinite,
     * since a snackbar nobody dismisses would hold up every later message.
     *
     * An [undo] reverses the write it reports, so only the latest one may be offered: a newer Undo
     * sent through the same [MessageSink] marks this one [superseded], and [SnackbarMessages] takes
     * it off screen, or skips it while it waits. Every other action waits its turn.
     */
    class Action(
        val label: UiText,
        val duration: SnackbarDuration = SnackbarDuration.Long,
        val undo: Boolean = false,
        val onPerform: () -> Unit,
    ) {
        /** Set once a newer Undo was sent after this one ([undo] only). */
        internal val superseded = MutableStateFlow(false)
    }
}

/** The Undo of a write: it replaces an earlier Undo still offered ([UiMessage.Action.undo]). */
fun undoAction(onPerform: () -> Unit): UiMessage.Action =
    UiMessage.Action(uiText(Res.string.library_undo), undo = true, onPerform = onPerform)

fun uiText(
    res: StringResource,
    vararg args: Any,
): UiText = UiText.Res(res, args.toList())

fun uiText(
    res: PluralStringResource,
    quantity: Int,
    vararg args: Any,
): UiText = UiText.Plural(res, quantity, args.toList())

/**
 * This failure's reason as message text, for the "%s" of a "Could not …: %s" sentence: a localized
 * reason for a write refused because a newer version of the app changed the library, or for a
 * failure of the system's keyring, else its
 * message, else its class name, else a localized "unknown error".
 */
fun Throwable.reasonText(): UiText =
    (this as? MetadataWriteBlocked)?.block?.reasonText()
        ?: (this as? SecretStoreException)?.reason?.textRes()?.let { uiText(it) }
        ?: message?.takeIf { it.isNotBlank() }?.let(UiText::Raw)
        ?: this::class.simpleName?.let(UiText::Raw)
        ?: uiText(Res.string.common_unknown_error)

/** Why the system's keyring could not be used, for the "%s" of a "Could not …: %s" sentence. */
internal fun SecretFailure.textRes(): StringResource =
    when (this) {
        SecretFailure.UNSUPPORTED -> Res.string.common_keyring_unsupported
        SecretFailure.UNAVAILABLE -> Res.string.common_keyring_unavailable
        SecretFailure.STORE_FAILED -> Res.string.common_keyring_store_failed
    }

/**
 * Why writes are refused, in the user's terms: only a newer app reads the library, the journal is
 * missing an object (one sync has yet to deliver, or one that was lost), or reading it failed. The
 * library stays readable meanwhile. The technical cause, which names journal objects, goes to the
 * log where the refusal is reported ([MessageSink.reporting]), never into the sentence. Both the
 * reason of a refused write and the read-only banner say it this way.
 */
fun WriteBlock.reasonText(): UiText =
    when (this) {
        WriteBlock.NEWER_FORMAT -> uiText(Res.string.common_writes_need_newer_app)
        WriteBlock.JOURNAL_DAMAGED -> uiText(Res.string.common_writes_journal_incomplete)
        WriteBlock.RECONCILE_FAILED -> uiText(Res.string.common_writes_reconcile_failed)
    }

/** This text in [environment]'s language, outside a composition (see [SnackbarMessages]). */
suspend fun UiText.resolve(environment: ResourceEnvironment): String =
    when (this) {
        is UiText.Res -> getString(environment, res, *args.resolved { it.resolve(environment) })
        is UiText.Plural -> getPluralString(environment, res, quantity, *args.resolved { it.resolve(environment) })
        is UiText.Raw -> value
    }

/** This text in the composition's language. */
@Composable
fun UiText.resolve(): String =
    when (this) {
        is UiText.Res -> stringResource(res, *args.resolved { it.resolve() })
        is UiText.Plural -> pluralStringResource(res, quantity, *args.resolved { it.resolve() })
        is UiText.Raw -> value
    }

private inline fun List<Any>.resolved(text: (UiText) -> String): Array<Any> =
    map { if (it is UiText) text(it) else it }.toTypedArray()
