package dev.npn.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.npn.app.ui.common.ConfirmDialog
import dev.npn.app.ui.common.Dropdown
import dev.npn.app.ui.common.ExpanderRow
import dev.npn.app.ui.common.HelpText
import dev.npn.app.ui.common.NavigationRow
import dev.npn.app.ui.common.NumericField
import dev.npn.app.ui.common.SettingsSection
import dev.npn.app.ui.common.SwitchRow
import dev.npn.app.ui.common.TypedTextField
import dev.npn.app.ui.common.formatUsd
import dev.npn.app.ui.common.resolve
import dev.npn.app.ui.common.textRes
import dev.npn.app.ui.icons.Icons
import dev.npn.app.ui.icons.filled.ArrowDropDown
import dev.npn.app.ui.icons.outlined.CheckCircle
import dev.npn.app.ui.icons.outlined.ErrorOutline
import dev.npn.app.ui.icons.outlined.RemoveCircleOutline
import dev.npn.core.ai.AiCheck
import dev.npn.core.ai.AiCheckOutcome
import dev.npn.core.ai.AiCheckStatus
import dev.npn.core.ai.AiProvider
import dev.npn.core.ai.AiReasoningLevel
import dev.npn.core.ai.AiRunCap
import dev.npn.core.ai.AiSpendLimit
import dev.npn.core.ai.AiSpendSummary
import dev.npn.core.ai.AiTagging
import dev.npn.core.ai.AiUsageTotals
import dev.npn.core.ai.spendTotal
import dev.npn.core.ocr.OcrEngineSelector
import dev.npn.core.settings.withoutAiKey
import no_papers_needed.composeapp.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

private val SelfTestSpacing = 8.dp
private val CheckIconSize = 20.dp

/** The AI pane's viewmodel, in the settings screen's store. */
@Composable
internal fun aiSettingsViewModel(host: SettingsPaneHost): AiSettingsViewModel =
    viewModel { AiSettingsViewModel(host.settings, host.session.aiSpend, host.screen.aiDrafts, host.screen.sink) }

@Composable
internal fun AiSettingsPane(
    host: SettingsPaneHost,
    vm: AiSettingsViewModel = aiSettingsViewModel(host),
) {
    val state by vm.state.collectAsStateWithLifecycle()
    AiSettingsContent(state, vm, host.navigation::openAiSpendKind)
}

/**
 * The AI assistant pane: a provider picker (known providers first, the fully manual
 * OpenAI-compatible option last), provider-appropriate endpoint fields, a model picker fed by the
 * provider's live model list, and per-feature reasoning levels.
 *
 * Collapsed to just the enable switch until AI is turned on: the only progressive disclosure in
 * settings that is worth its click, because none of the configuration below means anything with
 * the feature off. Every change persists without an explicit save; what is typed into the endpoint
 * fields once typing pauses or the field is left ([AiSettingsActions.type]).
 */
@Composable
internal fun AiSettingsContent(
    state: AiSettingsState,
    actions: AiSettingsActions,
    onOpenSpendKind: (kind: String) -> Unit,
) {
    SettingsSection(title = null) {
        SwitchRow(
            label = stringResource(Res.string.common_settings_enable_ai),
            help = stringResource(Res.string.common_settings_ai_help),
            checked = state.snapshot.aiEnabled,
            onCheckedChange = { on -> actions.edit { it.copy(aiEnabled = on) } },
        )
        if (state.snapshot.aiEnabled) {
            AiEndpointSettings(state, actions)
            AiBehaviourSettings(state, actions)
            // Last, because it is a verdict on everything above it.
            AiSelfTestSection(state.aiConfigured, state.selfTest, onRun = actions::runAiSelfTest)
            AiSpendSection(
                spend = state.spend,
                onOpenKind = onOpenSpendKind,
                onReset = actions::resetAiSpend,
            )
        }
    }
}

/** Which service the requests go to, and with what credentials. */
@Composable
private fun AiEndpointSettings(
    state: AiSettingsState,
    actions: AiSettingsActions,
) {
    // setAiProvider stays a named method (it clears the stale model list), unlike the plain
    // field edits below.
    Dropdown(
        selected = stringResource(Res.string.common_settings_ai_provider, state.snapshot.aiProvider.displayName),
        options = AiProvider.entries,
        // Provider names are product names, so displayName is deliberately not localized.
        optionLabel = { it.displayName },
        onSelect = actions::setAiProvider,
    )
    HelpText(stringResource(Res.string.common_settings_ai_provider_help))
    if (state.snapshot.aiProvider.editableBaseUrl) {
        AiBaseUrlField(
            provider = state.snapshot.aiProvider,
            baseUrl = state.snapshot.aiBaseUrl,
            onSetBaseUrl = { url -> actions.type(TextSetting.AI_BASE_URL, url) },
            onDone = { actions.doneTyping(TextSetting.AI_BASE_URL) },
        )
    }
    if (state.snapshot.aiProvider.acceptsApiKey) {
        AiApiKeyField(
            provider = state.snapshot.aiProvider,
            apiKey = state.snapshot.aiApiKey,
            unreadable = state.snapshot.aiApiKeyUnreadable,
            onSetApiKey = { key -> actions.type(TextSetting.AI_API_KEY, key) },
            onDone = { actions.doneTyping(TextSetting.AI_API_KEY) },
            onForget = { actions.edit { it.withoutAiKey() } },
        )
    }
    AiModelField(
        provider = state.snapshot.aiProvider,
        model = state.snapshot.aiModel,
        models = state.models,
        onSetModel = { model -> actions.type(TextSetting.AI_MODEL, model) },
        onDone = { actions.doneTyping(TextSetting.AI_MODEL) },
        onLoadModels = actions::loadAiModels,
    )
}

/** How hard the model thinks, how many tags it may propose, and whether it runs unattended. */
@Composable
private fun AiBehaviourSettings(
    state: AiSettingsState,
    actions: AiSettingsActions,
) {
    // The unattended post-OCR enrichment switch. It lives here (and is therefore only reachable
    // once AI is on) because it spends the same endpoint; the help text spells out that it writes
    // without a review step, which is what separates it from an AI edit run.
    SwitchRow(
        label = stringResource(Res.string.common_settings_ai_auto_on_ocr),
        help = stringResource(Res.string.common_settings_ai_auto_on_ocr_help),
        checked = state.snapshot.aiAutoOnOcr,
        onCheckedChange = { on -> actions.edit { it.copy(aiAutoOnOcr = on) } },
    )
    // Making the vision model the default OCR engine. Kept next to the switch above because both
    // spend the endpoint unattended, but this one is charged per PAGE rather than per document, and
    // it also re-transcribes documents a local engine already did — so the help text leads with the
    // cost, and "OCR with AI" on a single document stays available whether this is on or off.
    SwitchRow(
        label = stringResource(Res.string.common_settings_ai_ocr_auto),
        help =
            stringResource(
                Res.string.common_settings_ai_ocr_auto_help,
                OcrEngineSelector.DEFAULT_LARGE_DOCUMENT_PAGES,
            ),
        checked = state.snapshot.aiOcrAuto,
        onCheckedChange = { on -> actions.edit { it.copy(aiOcrAuto = on) } },
    )
    // The budget both switches above spend from, next to them rather than under Advanced: it is
    // what keeps them from running up a bill nobody watches.
    NumericField(
        value = state.snapshot.aiUnattendedLimitUsd,
        onValueChange = { value -> actions.edit { it.copy(aiUnattendedLimitUsd = value) } },
        range = AiSpendLimit.RANGE,
        label = stringResource(Res.string.common_settings_ai_unattended_limit),
        supportingText =
            stringResource(
                Res.string.common_settings_ai_unattended_limit_help,
                state.snapshot.aiUnattendedLimitUsd,
                AiSpendLimit.RANGE.first,
                AiSpendLimit.MAX_USD,
            ),
    )
    if (state.aiUnattendedPaused) {
        Text(
            text =
                stringResource(
                    Res.string.common_settings_ai_unattended_paused,
                    formatUsd(
                        state.spend.last30Days
                            .spendTotal()
                            .pricedUsd,
                    ),
                    formatUsd(state.snapshot.aiUnattendedLimitUsd.toDouble()),
                ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    // Tuning knobs most people never need: sensible defaults are picked for them, and the tag caps
    // stay available per run. Last in the section so the common path stays short.
    var advanced by rememberAdvancedExpanded()
    ExpanderRow(advanced, onToggle = { advanced = !advanced }) {
        Text(stringResource(Res.string.common_settings_advanced), Modifier.weight(1f))
    }
    if (advanced) {
        AiReasoningDropdown(
            label = { level -> stringResource(Res.string.common_settings_reasoning_assistant, level) },
            current = state.snapshot.aiReasoningAssistant,
            onSelect = { level -> actions.edit { it.copy(aiReasoningAssistant = level) } },
        )
        AiReasoningDropdown(
            label = { level -> stringResource(Res.string.common_settings_reasoning_edit, level) },
            current = state.snapshot.aiReasoningEdit,
            onSelect = { level -> actions.edit { it.copy(aiReasoningEdit = level) } },
        )
        HelpText(stringResource(Res.string.common_settings_reasoning_help))
        AiTagCapDefaults(
            maxTagsPerDoc = state.snapshot.aiMaxTagsPerDoc,
            onSetMaxTagsPerDoc = { value -> actions.edit { it.copy(aiMaxTagsPerDoc = value) } },
            maxNewTagsPerDoc = state.snapshot.aiMaxNewTagsPerDoc,
            onSetMaxNewTagsPerDoc = { value -> actions.edit { it.copy(aiMaxNewTagsPerDoc = value) } },
        )
        NumericField(
            value = state.snapshot.aiMaxRunRequests,
            onValueChange = { value -> actions.edit { it.copy(aiMaxRunRequests = value) } },
            range = AiRunCap.RANGE,
            label = stringResource(Res.string.common_settings_max_run_requests),
            supportingText =
                stringResource(
                    Res.string.common_settings_max_run_requests_help,
                    state.snapshot.aiMaxRunRequests,
                    AiRunCap.MIN_REQUESTS,
                    AiRunCap.MAX_REQUESTS,
                ),
        )
    }
    HelpText(stringResource(Res.string.common_settings_ai_request_help))
}

/**
 * Diagnosis of the setup above: one button, and one line per check once a run has finished.
 *
 * Three lines rather than one verdict because the three failures have three different fixes (wrong
 * key, wrong model id, model without vision), and a single "AI is not working" would leave the user
 * guessing which. Disabled until the endpoint is complete, since there is nothing to test yet.
 */
@Composable
private fun AiSelfTestSection(
    configured: Boolean,
    selfTest: AiSelfTestState,
    onRun: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(SelfTestSpacing)) {
        OutlinedButton(onClick = onRun, enabled = configured && !selfTest.running) {
            Text(
                text =
                    stringResource(
                        when {
                            selfTest.running -> Res.string.common_settings_ai_test_running
                            selfTest.report != null -> Res.string.common_settings_ai_test_again
                            else -> Res.string.common_settings_ai_test
                        },
                    ),
            )
        }
        if (selfTest.running) LinearProgressIndicator(Modifier.fillMaxWidth())
        selfTest.report?.outcomes?.forEach { AiCheckRow(it) }
        if (selfTest.aiOcrTurnedOff) {
            Text(
                text =
                    stringResource(
                        Res.string.common_settings_ai_test_ocr_disabled,
                        stringResource(Res.string.common_settings_ai_ocr_auto),
                    ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        HelpText(stringResource(Res.string.common_settings_ai_test_help))
    }
}

/**
 * One check's verdict. [AiCheckOutcome.detail] is quoted from the endpoint (an error message, or
 * the answer that was wrong), so it is shown verbatim and untranslated — it is evidence, not copy. A
 * key the system's keyring did not give out is the app's own failure, and said in the user's language.
 */
@Composable
private fun AiCheckRow(outcome: AiCheckOutcome) {
    val (icon, tint) =
        when (outcome.status) {
            AiCheckStatus.PASSED -> Icons.Outlined.CheckCircle to MaterialTheme.colorScheme.primary
            AiCheckStatus.FAILED -> Icons.Outlined.ErrorOutline to MaterialTheme.colorScheme.error
            AiCheckStatus.SKIPPED -> Icons.Outlined.RemoveCircleOutline to MaterialTheme.colorScheme.outline
        }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Icon(
            imageVector = icon,
            contentDescription = stringResource(checkStatusLabel(outcome.status)),
            tint = tint,
            modifier = Modifier.padding(end = SelfTestSpacing).size(CheckIconSize),
        )
        Column(Modifier.weight(1f)) {
            Text(text = stringResource(checkLabel(outcome.check)), style = MaterialTheme.typography.bodyMedium)
            val detail = outcome.keyFailure?.let { stringResource(it.textRes()) } ?: outcome.detail
            HelpText(
                detail?.let { stringResource(checkStatusDetail(outcome.status), it) }
                    ?: stringResource(checkStatusLabel(outcome.status)),
            )
        }
    }
}

private fun checkLabel(check: AiCheck): StringResource =
    when (check) {
        AiCheck.API -> Res.string.common_settings_ai_check_api
        AiCheck.MESSAGES -> Res.string.common_settings_ai_check_messages
        AiCheck.VISION -> Res.string.common_settings_ai_check_vision
    }

private fun checkStatusLabel(status: AiCheckStatus): StringResource =
    when (status) {
        AiCheckStatus.PASSED -> Res.string.common_settings_ai_check_passed
        AiCheckStatus.FAILED -> Res.string.common_settings_ai_check_failed
        AiCheckStatus.SKIPPED -> Res.string.common_settings_ai_check_skipped
    }

/** The verdict together with the endpoint's own words for it, as one sentence. */
private fun checkStatusDetail(status: AiCheckStatus): StringResource =
    when (status) {
        AiCheckStatus.PASSED -> Res.string.common_settings_ai_check_passed_detail
        AiCheckStatus.FAILED -> Res.string.common_settings_ai_check_failed_detail
        AiCheckStatus.SKIPPED -> Res.string.common_settings_ai_check_skipped_detail
    }

@Composable
private fun AiBaseUrlField(
    provider: AiProvider,
    baseUrl: String,
    onSetBaseUrl: (String) -> Unit,
    onDone: () -> Unit,
) {
    TypedTextField(
        value = baseUrl,
        onValueChange = onSetBaseUrl,
        onDone = onDone,
        label = stringResource(Res.string.common_settings_server_url),
        supportingText = {
            Text(
                text =
                    if (provider.genericEndpoint) {
                        stringResource(
                            Res.string.common_settings_server_url_help,
                            "https://api.openai.com",
                            "http://localhost:11434",
                            "/v1/chat/completions",
                        )
                    } else {
                        stringResource(
                            Res.string.common_settings_server_url_ollama_help,
                            provider.defaultBaseUrl.orEmpty(),
                        )
                    },
            )
        },
    )
}

@Composable
private fun AiApiKeyField(
    provider: AiProvider,
    apiKey: String,
    unreadable: Boolean,
    onSetApiKey: (String) -> Unit,
    onDone: () -> Unit,
    onForget: () -> Unit,
) {
    @Suppress("DEPRECATION") // Deprecated in Compose 1.13; moving to SecureTextField is #146.
    TypedTextField(
        value = apiKey,
        onValueChange = onSetApiKey,
        onDone = onDone,
        label = stringResource(Res.string.common_settings_api_key),
        visualTransformation = PasswordVisualTransformation(),
        supportingText = {
            Text(
                text =
                    when {
                        unreadable -> stringResource(Res.string.common_settings_api_key_unreadable)
                        provider.requiresApiKey -> stringResource(Res.string.common_settings_api_key_help_provider)
                        else -> stringResource(Res.string.common_settings_api_key_help)
                    },
            )
        },
    )
    // The field is empty already, so clearing it cannot say this.
    if (unreadable) {
        TextButton(onClick = onForget) { Text(stringResource(Res.string.common_settings_api_key_forget)) }
    }
}

/**
 * Model id with a dropdown fed by the provider's live model list ([AiModelListState]); loading
 * starts on demand via the trailing arrow so no request fires before the user asks for it.
 * Typing a model id manually always works; a fetch failure is only surfaced as a hint. A model picked
 * from the list is saved at once.
 */
@Composable
private fun AiModelField(
    provider: AiProvider,
    model: String,
    models: AiModelListState,
    onSetModel: (String) -> Unit,
    onDone: () -> Unit,
    onLoadModels: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        TypedTextField(
            value = model,
            onValueChange = onSetModel,
            onDone = onDone,
            label = stringResource(Res.string.common_settings_model),
            trailingIcon = {
                IconButton(onClick = {
                    onLoadModels()
                    expanded = true
                }) {
                    Icon(
                        Icons.Filled.ArrowDropDown,
                        contentDescription = stringResource(Res.string.common_settings_load_models),
                    )
                }
            },
            supportingText = { AiModelSupportingText(provider, models) },
        )
        DropdownMenu(
            expanded = expanded && (models.loading || models.models.isNotEmpty()),
            onDismissRequest = { expanded = false },
        ) {
            if (models.loading) {
                DropdownMenuItem(
                    text = { Text(text = stringResource(Res.string.common_settings_models_loading)) },
                    enabled = false,
                    onClick = {},
                )
            }
            models.models.forEach { id ->
                DropdownMenuItem(
                    text = { Text(text = id) },
                    onClick = {
                        onSetModel(id)
                        onDone()
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun AiModelSupportingText(
    provider: AiProvider,
    models: AiModelListState,
) {
    when {
        models.error != null -> {
            Text(
                text = stringResource(Res.string.common_settings_models_error, models.error.resolve()),
                color = MaterialTheme.colorScheme.error,
            )
        }

        provider.genericEndpoint -> {
            Text(
                text =
                    stringResource(
                        Res.string.common_settings_model_help,
                        "/v1/models",
                        "gpt-4.1-mini",
                        "qwen3:8b",
                    ),
            )
        }

        else -> {
            Text(text = stringResource(Res.string.common_settings_model_pick_help))
        }
    }
}

@Composable
private fun AiReasoningDropdown(
    label: @Composable (String) -> String,
    current: AiReasoningLevel,
    onSelect: (AiReasoningLevel) -> Unit,
) {
    Dropdown(
        selected = label(reasoningLevelLabel(current)),
        options = AiReasoningLevel.entries,
        optionLabel = { reasoningLevelLabel(it) },
        onSelect = onSelect,
    )
}

@Composable
private fun reasoningLevelLabel(level: AiReasoningLevel): String =
    when (level) {
        AiReasoningLevel.DEFAULT -> stringResource(Res.string.common_settings_reasoning_default)
        AiReasoningLevel.NONE -> stringResource(Res.string.common_settings_reasoning_none)
        AiReasoningLevel.LOW -> stringResource(Res.string.common_settings_reasoning_low)
        AiReasoningLevel.MEDIUM -> stringResource(Res.string.common_settings_reasoning_medium)
        AiReasoningLevel.HIGH -> stringResource(Res.string.common_settings_reasoning_high)
    }

/** Default per-run tag caps for the AI assistant (overridable on the AI edit page). */
@Composable
private fun AiTagCapDefaults(
    maxTagsPerDoc: Int,
    onSetMaxTagsPerDoc: (Int) -> Unit,
    maxNewTagsPerDoc: Int,
    onSetMaxNewTagsPerDoc: (Int) -> Unit,
) {
    NumericField(
        value = maxTagsPerDoc,
        onValueChange = onSetMaxTagsPerDoc,
        range = AiTagging.RANGE,
        label = stringResource(Res.string.common_settings_max_suggested_tags),
        supportingText =
            stringResource(
                Res.string.common_settings_max_suggested_tags_help,
                AiTagging.MIN_TAGS_PER_DOC,
                AiTagging.MAX_TAGS_PER_DOC,
            ),
    )
    NumericField(
        value = maxNewTagsPerDoc,
        onValueChange = onSetMaxNewTagsPerDoc,
        range = AiTagging.NEW_TAGS_RANGE,
        label = stringResource(Res.string.common_settings_max_new_tags),
        supportingText =
            stringResource(
                Res.string.common_settings_max_new_tags_help,
                AiTagging.MIN_NEW_TAGS_PER_DOC,
                AiTagging.MAX_NEW_TAGS_PER_DOC,
            ),
    )
}

/**
 * This library's spend ledger on this device: the total of the rolling last 30 days and of
 * everything recorded, then one row per kind of work that opens its own page ([AiSpendKindScreen]),
 * where it is broken down per provider and model. Reset asks first; the ledger is not synced and
 * cannot be recovered.
 */
@Composable
private fun AiSpendSection(
    spend: AiSpendSummary,
    onOpenKind: (kind: String) -> Unit,
    onReset: () -> Unit,
) {
    var confirming by rememberSaveable { mutableStateOf(false) }
    Column {
        SettingsSection(title = stringResource(Res.string.common_settings_ai_spend)) {
            SpendTotal(stringResource(Res.string.common_settings_ai_spend_last30), spend.last30Days)
            SpendTotal(stringResource(Res.string.common_settings_ai_spend_all_time), spend.allTime)
            val kinds = AiSpendKinds.kindsIn(spend.allTime)
            if (kinds.isNotEmpty()) {
                Text(
                    stringResource(Res.string.common_settings_ai_spend_by_kind),
                    style = MaterialTheme.typography.titleSmall,
                )
                kinds.forEach { kind ->
                    NavigationRow(
                        headline = SpendText.kindLabel(kind).resolve(),
                        supporting = SpendText.total(AiSpendKinds.linesOf(spend.allTime, kind)).resolve(),
                        onClick = { onOpenKind(AiSpendKinds.key(kind)) },
                    )
                }
            }
            HelpText(stringResource(Res.string.common_settings_ai_spend_estimated))
            OutlinedButton(onClick = { confirming = true }) {
                Text(stringResource(Res.string.common_settings_ai_spend_reset))
            }
        }
        if (confirming) {
            ConfirmDialog(
                title = stringResource(Res.string.common_settings_ai_spend_reset_title),
                message = stringResource(Res.string.common_settings_ai_spend_reset_message),
                confirmLabel = stringResource(Res.string.common_settings_ai_spend_reset_confirm),
                destructive = true,
                onConfirm = {
                    confirming = false
                    onReset()
                },
                onDismiss = { confirming = false },
            )
        }
    }
}

@Composable
private fun SpendTotal(
    title: String,
    totals: List<AiUsageTotals>,
) {
    Column {
        Text(title, style = MaterialTheme.typography.titleSmall)
        if (totals.isEmpty()) {
            HelpText(stringResource(Res.string.common_settings_ai_spend_empty))
        } else {
            Text(SpendText.total(totals).resolve(), style = MaterialTheme.typography.bodyMedium)
        }
    }
}
