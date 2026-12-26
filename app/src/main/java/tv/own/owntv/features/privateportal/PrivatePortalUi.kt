package tv.own.owntv.features.privateportal

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import org.koin.compose.koinInject
import tv.own.owntv.R
import tv.own.owntv.features.settings.StageFieldRow
import tv.own.owntv.features.shell.components.RootRow
import tv.own.owntv.features.shell.components.SettingsSearchEntry
import tv.own.owntv.features.shell.components.TileTone
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.stage.StageButton
import tv.own.owntv.ui.stage.StagePopup
import tv.own.owntv.ui.theme.StageColors
import tv.own.owntv.ui.theme.mpx
import tv.own.owntv.ui.theme.stageText

@Stable
internal class PrivatePortalUiState {
    val rowFocus = FocusRequester()
    var open by mutableStateOf(false)
}

@Composable
internal fun rememberPrivatePortalUiState(): PrivatePortalUiState = remember { PrivatePortalUiState() }

@Composable
internal fun privatePortalRootRows(
    uiState: PrivatePortalUiState,
    store: PrivatePortalStore = koinInject(),
    onOpen: () -> Unit,
): List<RootRow> {
    val st by store.state.collectAsStateWithLifecycle()
    return listOf(
        RootRow(
            "private_portal_hub",
            TileTone.SECONDARY,
            OwnTVIcon.NETWORK,
            title = stringResource(R.string.private_portal_title),
            desc = stringResource(R.string.private_portal_description),
            chip = stringResource(if (st.configured) R.string.common_on else R.string.common_off),
            chipTone = if (st.configured) TileTone.PRIMARY else TileTone.SECONDARY,
            focus = uiState.rowFocus,
            onClick = { onOpen(); uiState.open = true },
        ),
    )
}

@Composable
internal fun privatePortalSearchEntries(
    uiState: PrivatePortalUiState,
    store: PrivatePortalStore = koinInject(),
    onOpen: () -> Unit,
): List<SettingsSearchEntry> {
    val st by store.state.collectAsStateWithLifecycle()
    val group = stringResource(R.string.settings_group_app)
    return listOf(
        SettingsSearchEntry(
            group,
            stringResource(R.string.private_portal_title),
            stringResource(R.string.private_portal_search_keywords),
            OwnTVIcon.NETWORK,
            TileTone.SECONDARY,
            chip = stringResource(if (st.configured) R.string.common_on else R.string.common_off),
            chipTone = if (st.configured) TileTone.PRIMARY else TileTone.SECONDARY,
        ) { onOpen(); uiState.open = true },
    )
}

@Composable
internal fun PrivatePortalDialogHost(
    uiState: PrivatePortalUiState,
    store: PrivatePortalStore = koinInject(),
    sync: PrivatePortalSync = koinInject(),
) {
    if (!uiState.open) return
    val st by store.state.collectAsStateWithLifecycle()
    val syncResult by sync.result.collectAsStateWithLifecycle()
    var urlDraft by remember(st.manifestUrl) { mutableStateOf(st.manifestUrl) }
    var tokenDraft by remember(st.accessToken) { mutableStateOf(st.accessToken) }
    var autoSync by remember(st.autoSync) { mutableStateOf(st.autoSync) }
    var notice by remember { mutableStateOf<String?>(null) }

    val noUrlMsg = stringResource(R.string.private_portal_status_no_url)
    val badUrlMsg = stringResource(R.string.private_portal_status_invalid_url)
    val resetMsg = stringResource(R.string.private_portal_status_reset)

    val statusText = notice ?: when (val r = syncResult) {
        PrivatePortalSyncResult.Idle -> when {
            st.lastStatus.startsWith("ok:") -> {
                val parts = st.lastStatus.split(":")
                stringResource(
                    R.string.private_portal_status_ok,
                    parts.getOrNull(1)?.toIntOrNull() ?: 0,
                    parts.getOrNull(2)?.toIntOrNull() ?: 0,
                )
            }
            st.lastStatus.startsWith("err:") -> stringResource(R.string.private_portal_status_error, st.lastStatus.removePrefix("err:"))
            else -> stringResource(R.string.private_portal_status_idle)
        }
        PrivatePortalSyncResult.Syncing -> stringResource(R.string.private_portal_syncing)
        is PrivatePortalSyncResult.Success -> stringResource(R.string.private_portal_status_ok, r.added, r.skipped)
        is PrivatePortalSyncResult.Error -> stringResource(R.string.private_portal_status_error, r.message)
    }

    val close = { uiState.open = false }

    StagePopup(
        onDismiss = close,
        title = stringResource(R.string.private_portal_title),
        body = stringResource(R.string.private_portal_dialog_body),
        width = 900.mpx,
        buttons = {
            StageButton(
                stringResource(R.string.common_cancel),
                onClick = close,
                height = 56.mpx,
                textSize = 19,
            )
            StageButton(
                stringResource(R.string.private_portal_save),
                onClick = {
                    val trimmed = urlDraft.trim()
                    if (trimmed.isNotEmpty() && !PrivatePortalManifestParser.isValidManifestUrl(trimmed)) {
                        notice = badUrlMsg
                    } else {
                        store.saveConfig(trimmed, tokenDraft.trim(), autoSync)
                        notice = null
                        close()
                    }
                },
                height = 56.mpx,
                textSize = 19,
            )
            StageButton(
                stringResource(R.string.private_portal_sync_now),
                onClick = {
                    val trimmed = urlDraft.trim()
                    when {
                        trimmed.isEmpty() -> notice = noUrlMsg
                        !PrivatePortalManifestParser.isValidManifestUrl(trimmed) -> notice = badUrlMsg
                        else -> {
                            notice = null
                            store.saveConfig(trimmed, tokenDraft.trim(), autoSync)
                            sync.syncAsync()
                        }
                    }
                },
                height = 56.mpx,
                textSize = 19,
                tinted = true,
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.mpx)) {
            StageFieldRow(
                icon = OwnTVIcon.NETWORK,
                label = stringResource(R.string.private_portal_url_label),
                value = urlDraft,
                onValueChange = { urlDraft = it; notice = null },
                modifier = Modifier.fillMaxWidth(),
                placeholder = stringResource(R.string.private_portal_url_placeholder),
                keyboardType = KeyboardType.Uri,
            )
            StageFieldRow(
                icon = OwnTVIcon.LOCK,
                label = stringResource(R.string.private_portal_token_label),
                value = tokenDraft,
                onValueChange = { tokenDraft = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = stringResource(R.string.private_portal_token_placeholder),
                password = true,
                keyboardType = KeyboardType.Password,
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.mpx),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 16.mpx)) {
                    Text(stringResource(R.string.private_portal_auto_sync), style = stageText(18, 600), color = StageColors.Text)
                    Text(stringResource(R.string.private_portal_auto_sync_desc), style = stageText(14, 400), color = StageColors.Muted)
                }
                StageButton(
                    text = stringResource(if (autoSync) R.string.common_on else R.string.common_off),
                    onClick = { autoSync = !autoSync },
                    height = 46.mpx,
                    textSize = 16,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.mpx),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    statusText,
                    style = stageText(14, 500),
                    color = StageColors.Muted,
                    modifier = Modifier.weight(1f).padding(end = 12.mpx),
                )
                StageButton(
                    text = stringResource(R.string.private_portal_reset_synced),
                    onClick = {
                        store.resetSyncedIds()
                        notice = resetMsg
                    },
                    height = 44.mpx,
                    textSize = 14,
                )
            }
            Spacer(Modifier.height(4.mpx))
        }
    }
}
