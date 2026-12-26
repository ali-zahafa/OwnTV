package tv.own.owntv.features.adultfilter

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import org.koin.compose.koinInject
import tv.own.owntv.R
import tv.own.owntv.core.categorylock.PinAttempt
import tv.own.owntv.features.settings.StageFieldRow
import tv.own.owntv.features.shell.components.RootRow
import tv.own.owntv.features.shell.components.SettingsSearchEntry
import tv.own.owntv.features.shell.components.TileTone
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.stage.StageButton
import tv.own.owntv.ui.stage.StagePopup
import tv.own.owntv.ui.stage.StagePopupButton
import tv.own.owntv.ui.theme.PopupFontTheme
import tv.own.owntv.ui.theme.StageColors
import tv.own.owntv.ui.theme.mpx
import tv.own.owntv.ui.theme.stageText
import androidx.tv.material3.Text

internal sealed interface AdultFilterStep {
    /** First-time setup or PIN change: enter a new 6-digit PIN. */
    data class CreatePin(val isChange: Boolean = false) : AdultFilterStep

    /** First-time setup or PIN change: confirm the 6-digit PIN. */
    data class ConfirmPin(
        val first: String,
        val isChange: Boolean = false,
        val mismatch: Boolean = false,
    ) : AdultFilterStep

    /** Verify current 6-digit PIN before opening management / turning off / changing / removing. */
    data class VerifyPin(val then: AdultFilterStep) : AdultFilterStep

    /** Unlocked management menu when the filter is ON. */
    data object ManageOn : AdultFilterStep

    /** Management menu when a PIN is set and the filter is currently OFF. */
    data object ManageOff : AdultFilterStep

    /** Turn off filter action (executed immediately after PIN check). */
    data object TurnOffAction : AdultFilterStep

    /** Remove PIN action (executed immediately after PIN check). */
    data object RemovePinAction : AdultFilterStep

    /** Custom blocked keyword list dialog. */
    data object Keywords : AdultFilterStep
}

@Stable
internal class AdultFilterUiState {
    val rowFocus = FocusRequester()
    var step by mutableStateOf<AdultFilterStep?>(null)
    val open: Boolean get() = step != null

    fun start(state: AdultFilterState) {
        step = when {
            !state.hasPin -> AdultFilterStep.CreatePin(isChange = false)
            state.enabled -> AdultFilterStep.VerifyPin(AdultFilterStep.ManageOn)
            else -> AdultFilterStep.ManageOff
        }
    }
}

@Composable
internal fun rememberAdultFilterUiState(): AdultFilterUiState = remember { AdultFilterUiState() }

/**
 * Settings › App › Adult content filter row.
 *
 * First tap (no PIN yet): prompts the user to create and confirm a 6-digit PIN inside the app,
 * then turns the filter ON globally across all playlists and profiles.
 * Subsequent taps while ON: require the 6-digit PIN before turning off or changing any rule.
 */
@Composable
internal fun adultFilterRootRows(
    uiState: AdultFilterUiState,
    store: AdultFilterStore = koinInject(),
    onOpen: () -> Unit,
): List<RootRow> {
    val filterState by store.state.collectAsStateWithLifecycle()
    val chipText = when {
        filterState.enabled && filterState.customKeywords.isNotEmpty() ->
            "${stringResource(R.string.common_on)} · ${filterState.customKeywords.size}"
        filterState.enabled -> stringResource(R.string.common_on)
        else -> stringResource(R.string.common_off)
    }
    return listOf(
        RootRow(
            "adult_content_filter",
            TileTone.SECONDARY,
            OwnTVIcon.LOCK,
            title = stringResource(R.string.adult_filter_title),
            desc = stringResource(R.string.adult_filter_description),
            chip = chipText,
            chipTone = if (filterState.enabled) TileTone.PRIMARY else TileTone.SECONDARY,
            focus = uiState.rowFocus,
            onClick = { onOpen(); uiState.start(filterState) },
        ),
    )
}

@Composable
internal fun adultFilterSearchEntries(
    uiState: AdultFilterUiState,
    store: AdultFilterStore = koinInject(),
    onOpen: () -> Unit,
): List<SettingsSearchEntry> {
    val filterState by store.state.collectAsStateWithLifecycle()
    val group = stringResource(R.string.settings_group_app)
    val keywords = stringResource(R.string.adult_filter_search_keywords)
    return listOf(
        SettingsSearchEntry(
            group,
            stringResource(R.string.adult_filter_title),
            keywords,
            OwnTVIcon.LOCK,
            TileTone.SECONDARY,
            chip = stringResource(if (filterState.enabled) R.string.common_on else R.string.common_off),
            chipTone = if (filterState.enabled) TileTone.PRIMARY else TileTone.SECONDARY,
        ) { onOpen(); uiState.start(filterState) },
    )
}

@Composable
internal fun AdultFilterDialogHost(
    uiState: AdultFilterUiState,
    store: AdultFilterStore = koinInject(),
) {
    val step = uiState.step ?: return
    val filterState by store.state.collectAsStateWithLifecycle()
    val close = { uiState.step = null }

    when (step) {
        is AdultFilterStep.CreatePin -> key("adult_create_${step.isChange}") {
            SixDigitPinDialog(
                title = stringResource(R.string.adult_filter_pin_create_title),
                hint = if (step.isChange) null else stringResource(R.string.adult_filter_pin_create_hint),
                onSubmit = { entered ->
                    uiState.step = AdultFilterStep.ConfirmPin(first = entered, isChange = step.isChange)
                },
                onDismiss = close,
            )
        }

        is AdultFilterStep.ConfirmPin -> key("adult_confirm_${step.isChange}_${step.mismatch}") {
            SixDigitPinDialog(
                title = stringResource(
                    if (step.mismatch) R.string.adult_filter_pin_mismatch
                    else R.string.adult_filter_pin_confirm_title,
                ),
                hint = null,
                onSubmit = { entered ->
                    if (entered == step.first) {
                        if (step.isChange) {
                            store.changePin(entered)
                            uiState.step = if (filterState.enabled) AdultFilterStep.ManageOn else AdultFilterStep.ManageOff
                        } else {
                            store.enableWithNewPin(entered)
                            close()
                        }
                    } else {
                        uiState.step = step.copy(mismatch = true)
                    }
                },
                onDismiss = close,
            )
        }

        is AdultFilterStep.VerifyPin -> {
            AdultFilterPinVerifyDialog(
                store = store,
                onUnlock = {
                    when (step.then) {
                        AdultFilterStep.TurnOffAction -> {
                            store.disable()
                            close()
                        }
                        AdultFilterStep.RemovePinAction -> {
                            store.removePin()
                            close()
                        }
                        else -> uiState.step = step.then
                    }
                },
                onDismiss = close,
            )
        }

        AdultFilterStep.TurnOffAction -> LaunchedEffect(Unit) {
            store.disable()
            close()
        }

        AdultFilterStep.RemovePinAction -> LaunchedEffect(Unit) {
            store.removePin()
            close()
        }

        AdultFilterStep.ManageOn -> StagePopup(
            onDismiss = close,
            title = stringResource(R.string.adult_filter_title),
            body = stringResource(R.string.adult_filter_manage_on_body),
            width = 860.mpx,
            buttons = {
                StageButton(stringResource(R.string.adult_filter_done), onClick = close, height = 56.mpx, textSize = 19)
                StageButton(
                    stringResource(R.string.adult_filter_turn_off),
                    onClick = { store.disable(); close() },
                    height = 56.mpx,
                    textSize = 19,
                )
            },
        ) {
            val kwCount = filterState.customKeywords.size
            val kwDesc = if (kwCount == 0) {
                stringResource(R.string.adult_filter_keywords_desc)
            } else {
                pluralStringResource(R.plurals.adult_filter_keywords_count, kwCount, kwCount)
            }
            Column(verticalArrangement = Arrangement.spacedBy(10.mpx)) {
                AdultOptionRow(
                    title = stringResource(R.string.adult_filter_filter_titles),
                    desc = stringResource(R.string.adult_filter_filter_titles_desc),
                    chip = stringResource(if (filterState.filterTitles) R.string.common_on else R.string.common_off),
                    onClick = { store.setFilterTitles(!filterState.filterTitles) },
                )
                AdultOptionRow(
                    title = stringResource(R.string.adult_filter_keywords_title),
                    desc = kwDesc,
                    chip = kwCount.toString(),
                    onClick = { uiState.step = AdultFilterStep.Keywords },
                )
                AdultOptionRow(
                    title = stringResource(R.string.adult_filter_change_pin),
                    desc = stringResource(R.string.adult_filter_pin_label),
                    chip = "••••••",
                    onClick = { uiState.step = AdultFilterStep.CreatePin(isChange = true) },
                )
            }
        }

        AdultFilterStep.ManageOff -> StagePopup(
            onDismiss = close,
            title = stringResource(R.string.adult_filter_title),
            body = stringResource(R.string.adult_filter_manage_off_body),
            width = 860.mpx,
            buttons = {
                StageButton(stringResource(R.string.common_cancel), onClick = close, height = 56.mpx, textSize = 19)
                StageButton(
                    stringResource(R.string.adult_filter_turn_on),
                    onClick = { store.enableExisting(); close() },
                    height = 56.mpx,
                    textSize = 19,
                    tinted = true,
                )
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.mpx)) {
                AdultOptionRow(
                    title = stringResource(R.string.adult_filter_keywords_title),
                    desc = stringResource(R.string.adult_filter_keywords_desc),
                    chip = filterState.customKeywords.size.toString(),
                    onClick = { uiState.step = AdultFilterStep.VerifyPin(AdultFilterStep.Keywords) },
                )
                AdultOptionRow(
                    title = stringResource(R.string.adult_filter_change_pin),
                    desc = stringResource(R.string.adult_filter_pin_label),
                    chip = "••••••",
                    onClick = { uiState.step = AdultFilterStep.VerifyPin(AdultFilterStep.CreatePin(isChange = true)) },
                )
                AdultOptionRow(
                    title = stringResource(R.string.adult_filter_remove_pin),
                    desc = stringResource(R.string.adult_filter_description),
                    chip = null,
                    onClick = { uiState.step = AdultFilterStep.VerifyPin(AdultFilterStep.RemovePinAction) },
                )
            }
        }

        AdultFilterStep.Keywords -> AdultFilterKeywordsDialog(
            keywords = filterState.customKeywords.sorted(),
            onAdd = store::addKeyword,
            onRemove = store::removeKeyword,
            onBack = {
                uiState.step = if (filterState.enabled) AdultFilterStep.ManageOn else AdultFilterStep.ManageOff
            },
        )
    }
}

@Composable
private fun AdultOptionRow(
    title: String,
    desc: String,
    chip: String?,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.mpx),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 16.mpx)) {
            Text(title, style = stageText(19, 600), color = StageColors.Text)
            Text(desc, style = stageText(14, 400), color = StageColors.Muted)
        }
        StageButton(
            text = chip ?: title,
            onClick = onClick,
            height = 48.mpx,
            textSize = 17,
        )
    }
}

@Composable
private fun AdultFilterPinVerifyDialog(
    store: AdultFilterStore,
    onUnlock: () -> Unit,
    onDismiss: () -> Unit,
) {
    var wrong by remember { mutableStateOf(false) }
    var waitSeconds by remember { mutableIntStateOf(store.pinWaitSeconds) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(waitSeconds > 0) {
        while (waitSeconds > 0) {
            delay(1_000)
            waitSeconds = store.pinWaitSeconds
        }
    }
    val title = when {
        waitSeconds > 0 -> stringResource(R.string.adult_filter_pin_wait, waitSeconds)
        wrong -> stringResource(R.string.adult_filter_pin_wrong)
        else -> stringResource(R.string.adult_filter_pin_enter_title)
    }
    key(attempt) {
        SixDigitPinDialog(
            title = title,
            hint = null,
            onSubmit = { entered ->
                when (val result = store.verifyPin(entered)) {
                    PinAttempt.Accepted -> onUnlock()
                    PinAttempt.Wrong -> {
                        wrong = true
                        attempt++
                    }
                    is PinAttempt.Wait -> {
                        wrong = false
                        waitSeconds = result.seconds
                        attempt++
                    }
                }
            },
            onDismiss = onDismiss,
        )
    }
}

/**
 * TV-remote-friendly dialog requiring an EXACT 6-digit numeric PIN.
 */
@Composable
private fun SixDigitPinDialog(
    title: String,
    hint: String?,
    onSubmit: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    PopupFontTheme {
        var pin by remember { mutableStateOf("") }
        val fieldFocus = remember { FocusRequester() }
        val cancelFocus = remember { FocusRequester() }
        val okFocus = remember { FocusRequester() }
        LaunchedEffect(Unit) { runCatching { fieldFocus.requestFocus() } }

        StagePopup(
            onDismiss = onDismiss,
            title = title,
            body = hint,
            width = 620.mpx,
            buttons = {
                StagePopupButton(
                    stringResource(R.string.common_cancel),
                    onClick = onDismiss,
                    modifier = Modifier.focusRequester(cancelFocus).focusProperties { end = okFocus },
                    primary = false,
                )
                StagePopupButton(
                    stringResource(R.string.common_ok),
                    onClick = { if (AdultFilterStore.isValidSixDigitPin(pin)) onSubmit(pin) },
                    modifier = Modifier.focusRequester(okFocus).focusProperties { start = cancelFocus },
                    enabled = AdultFilterStore.isValidSixDigitPin(pin),
                )
            },
        ) {
            StageFieldRow(
                icon = OwnTVIcon.LOCK,
                label = stringResource(R.string.adult_filter_pin_label),
                value = pin,
                onValueChange = { value ->
                    if (value.length <= AdultFilterStore.PIN_LENGTH && value.all(Char::isDigit)) {
                        pin = value
                    }
                },
                modifier = Modifier.fillMaxWidth().focusRequester(fieldFocus),
                placeholder = stringResource(R.string.adult_filter_pin_placeholder),
                password = true,
                keyboardType = KeyboardType.NumberPassword,
                onDone = {
                    if (AdultFilterStore.isValidSixDigitPin(pin)) onSubmit(pin)
                },
            )
            Spacer(Modifier.height(8.mpx))
            Text(
                text = stringResource(R.string.adult_filter_pin_progress, pin.length),
                style = stageText(14, 500),
                color = StageColors.Muted,
            )
        }
    }
}

@Composable
private fun AdultFilterKeywordsDialog(
    keywords: List<String>,
    onAdd: (String) -> Unit,
    onRemove: (String) -> Unit,
    onBack: () -> Unit,
) {
    var draft by remember { mutableStateOf("") }
    StagePopup(
        onDismiss = onBack,
        title = stringResource(R.string.adult_filter_keywords_title),
        body = stringResource(R.string.adult_filter_keywords_desc),
        width = 860.mpx,
        scroll = false,
        buttons = {
            StageButton(stringResource(R.string.adult_filter_done), onClick = onBack, height = 56.mpx, textSize = 19)
            StageButton(
                stringResource(R.string.adult_filter_keywords_add),
                onClick = {
                    if (draft.trim().length >= 2) {
                        onAdd(draft.trim())
                        draft = ""
                    }
                },
                height = 56.mpx,
                textSize = 19,
                tinted = true,
            )
        },
    ) {
        StageFieldRow(
            icon = OwnTVIcon.SEARCH,
            label = stringResource(R.string.adult_filter_keywords_add),
            value = draft,
            onValueChange = { draft = it },
            modifier = Modifier.fillMaxWidth(),
            placeholder = stringResource(R.string.adult_filter_keywords_placeholder),
            onDone = {
                if (draft.trim().length >= 2) {
                    onAdd(draft.trim())
                    draft = ""
                }
            },
        )
        Spacer(Modifier.height(14.mpx))
        if (keywords.isEmpty()) {
            Text(
                stringResource(R.string.adult_filter_keywords_empty),
                style = stageText(16, 400),
                color = StageColors.Muted,
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(8.mpx),
            ) {
                items(keywords, key = { it }) { word ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(word, style = stageText(18, 500), color = StageColors.Text, modifier = Modifier.weight(1f))
                        StageButton(
                            text = stringResource(R.string.adult_filter_keywords_remove),
                            onClick = { onRemove(word) },
                            height = 44.mpx,
                            textSize = 15,
                        )
                    }
                }
            }
        }
    }
}
