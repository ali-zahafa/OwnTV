package tv.own.owntv.features.privateportal

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.em
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
    val scope = rememberCoroutineScope()

    var urlDraft by remember(st.manifestUrl) { mutableStateOf(st.manifestUrl) }
    var tokenDraft by remember(st.accessToken) { mutableStateOf(st.accessToken) }
    var autoSync by remember(st.autoSync) { mutableStateOf(st.autoSync) }
    var notice by remember { mutableStateOf<String?>(null) }

    // Reverse portal pairing session (after URL is known).
    var pairSession by remember { mutableStateOf<PortalPairSession?>(null) }
    var pairBusy by remember { mutableStateOf(false) }
    var pairStatus by remember { mutableStateOf<String?>(null) }

    // Zero-typing local LAN QR setup server (started automatically when unconfigured or on demand).
    var showLanQr by remember { mutableStateOf(!st.configured) }
    var lanServer by remember { mutableStateOf<PrivatePortalLanServer?>(null) }

    val noUrlMsg = stringResource(R.string.private_portal_status_no_url)
    val badUrlMsg = stringResource(R.string.private_portal_status_invalid_url)
    val resetMsg = stringResource(R.string.private_portal_status_reset)
    val lanFailedMsg = stringResource(R.string.private_portal_lan_qr_failed)
    val pairStartingMsg = stringResource(R.string.private_portal_pair_starting)
    val pairWaitingMsg = stringResource(R.string.private_portal_pair_waiting)
    val pairApprovedMsg = stringResource(R.string.private_portal_pair_approved)
    val pairExpiredMsg = stringResource(R.string.private_portal_pair_expired)

    DisposableEffect(showLanQr) {
        if (!showLanQr) {
            onDispose { }
        } else {
            val server = PrivatePortalLanServer { cfg ->
                val normalizedManifest = cfg.portalUrl.trimEnd('/') + "/api/manifest"
                if (cfg.deviceToken.isNotBlank()) {
                    scope.launch(Dispatchers.Main) {
                        urlDraft = normalizedManifest
                        tokenDraft = cfg.deviceToken
                        showLanQr = false
                        pairSession = null
                        notice = pairApprovedMsg
                    }
                    store.saveConfig(normalizedManifest, cfg.deviceToken, autoSync = true)
                    sync.syncAsync()
                    null
                } else {
                    // Start remote pairing automatically and redirect the phone directly to /pair?code=...
                    val session = runCatching { sync.startPairing(cfg.portalUrl) }.getOrNull()
                    scope.launch(Dispatchers.Main) {
                        urlDraft = normalizedManifest
                        showLanQr = false
                        if (session != null) {
                            notice = null
                            pairSession = session
                        } else {
                            notice = pairExpiredMsg
                        }
                    }
                    session?.pairUrl
                }
            }
            if (server.start()) {
                lanServer = server
            } else {
                notice = lanFailedMsg
            }
            onDispose {
                server.close()
                if (lanServer === server) lanServer = null
            }
        }
    }

    LaunchedEffect(pairSession) {
        val active = pairSession ?: return@LaunchedEffect
        pairStatus = pairWaitingMsg
        sync.pollPairingUntilApproved(urlDraft, active) { res ->
            when (res) {
                is PortalPairResult.Approved -> {
                    urlDraft = res.manifestUrl
                    tokenDraft = res.deviceToken
                    pairSession = null
                    pairStatus = null
                    notice = pairApprovedMsg
                }
                PortalPairResult.Expired -> {
                    pairSession = null
                    pairStatus = null
                    notice = pairExpiredMsg
                }
                is PortalPairResult.Error -> {
                    pairSession = null
                    pairStatus = null
                    notice = res.message
                }
                PortalPairResult.Pending -> Unit
            }
        }
    }

    val statusText = pairStatus ?: notice ?: when (val r = syncResult) {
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

    val close = {
        pairSession = null
        showLanQr = false
        lanServer?.close()
        lanServer = null
        uiState.open = false
    }

    StagePopup(
        onDismiss = close,
        title = stringResource(R.string.private_portal_title),
        body = stringResource(R.string.private_portal_dialog_body),
        width = 940.mpx,
        buttons = {
            StageButton(
                stringResource(R.string.common_cancel),
                onClick = close,
                height = 56.mpx,
                textSize = 18,
            )
            StageButton(
                stringResource(R.string.private_portal_pair_qr),
                onClick = {
                    val trimmed = urlDraft.trim()
                    if (trimmed.isEmpty() || showLanQr) {
                        pairSession = null
                        notice = null
                        showLanQr = true
                    } else if (!PrivatePortalManifestParser.isValidManifestUrl(PrivatePortalPairing.deriveBaseUrl(trimmed))) {
                        notice = badUrlMsg
                    } else if (!pairBusy) {
                        showLanQr = false
                        pairBusy = true
                        notice = pairStartingMsg
                        scope.launch {
                            runCatching { sync.startPairing(PrivatePortalPairing.deriveBaseUrl(trimmed)) }
                                .onSuccess {
                                    notice = null
                                    pairSession = it
                                }
                                .onFailure {
                                    // Fall back to LAN QR so the user can re-send URL cleanly.
                                    notice = null
                                    showLanQr = true
                                }
                            pairBusy = false
                        }
                    }
                },
                height = 56.mpx,
                textSize = 18,
            )
            StageButton(
                stringResource(R.string.private_portal_save),
                onClick = {
                    val trimmed = urlDraft.trim()
                    if (trimmed.isNotEmpty() && !PrivatePortalManifestParser.isValidManifestUrl(trimmed)) {
                        notice = badUrlMsg
                    } else {
                        val normalized = if (trimmed.isNotEmpty() && !trimmed.contains("/api/manifest")) {
                            PrivatePortalPairing.deriveBaseUrl(trimmed) + "/api/manifest"
                        } else trimmed
                        store.saveConfig(normalized, tokenDraft.trim(), autoSync)
                        notice = null
                        close()
                    }
                },
                height = 56.mpx,
                textSize = 18,
            )
            StageButton(
                stringResource(R.string.private_portal_sync_now),
                onClick = {
                    val trimmed = urlDraft.trim()
                    val normalized = if (trimmed.isNotEmpty() && !trimmed.contains("/api/manifest")) {
                        PrivatePortalPairing.deriveBaseUrl(trimmed) + "/api/manifest"
                    } else trimmed
                    when {
                        normalized.isEmpty() -> notice = noUrlMsg
                        !PrivatePortalManifestParser.isValidManifestUrl(normalized) -> notice = badUrlMsg
                        else -> {
                            notice = null
                            store.saveConfig(normalized, tokenDraft.trim(), autoSync)
                            sync.syncAsync()
                        }
                    }
                },
                height = 56.mpx,
                textSize = 18,
                tinted = true,
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.mpx)) {
            lanServer?.takeIf { showLanQr && pairSession == null }?.let { srv ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.mpx),
                    horizontalArrangement = Arrangement.spacedBy(24.mpx),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    srv.qrBitmap?.let { bmp ->
                        Box(
                            Modifier.size(188.mpx).clip(RoundedCornerShape(16.mpx)).background(Color.White).padding(10.mpx),
                        ) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = stringResource(R.string.private_portal_pair_qr_desc),
                                contentScale = ContentScale.Fit,
                            )
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.mpx), modifier = Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.private_portal_lan_qr_hint),
                            style = stageText(18, 600),
                            color = StageColors.Text,
                        )
                        Text(
                            srv.url.substringBefore("/p/"),
                            style = stageText(15, 500),
                            color = StageColors.Muted,
                        )
                    }
                }
            }
            pairSession?.let { active ->
                val qrBmp = remember(active.pairUrl) { PrivatePortalPairing.renderQrBitmap(active.pairUrl, 360) }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.mpx),
                    horizontalArrangement = Arrangement.spacedBy(24.mpx),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    qrBmp?.let { bmp ->
                        Box(
                            Modifier.size(176.mpx).clip(RoundedCornerShape(16.mpx)).background(Color.White).padding(10.mpx),
                        ) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = stringResource(R.string.private_portal_pair_qr_desc),
                                contentScale = ContentScale.Fit,
                            )
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.mpx), modifier = Modifier.weight(1f)) {
                        Text(
                            active.code.toCharArray().joinToString(" "),
                            style = stageText(32, 700).copy(letterSpacing = 0.08.em),
                            color = StageColors.Text,
                        )
                        Text(
                            stringResource(R.string.private_portal_pair_scan_hint),
                            style = stageText(16, 500),
                            color = StageColors.Muted,
                        )
                    }
                }
            }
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
