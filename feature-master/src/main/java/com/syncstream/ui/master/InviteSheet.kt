package com.syncstream.ui.master

import android.Manifest
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PersistableBundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.syncstream.core.JoinLink
import com.syncstream.hotspot.HotspotState
import com.syncstream.ui.components.BannerTone
import com.syncstream.ui.components.ConfirmDialog
import com.syncstream.ui.components.GuestAvatar
import com.syncstream.ui.components.InfoBanner
import com.syncstream.ui.components.JoinQr
import com.syncstream.ui.components.PrimaryButton
import com.syncstream.ui.components.SecondaryButton
import com.syncstream.ui.theme.SyncSpacing
import com.syncstream.ui.theme.SyncTextStyles

/**
 * Invite sheet: join QR, room code, guest list, manual-connect fallback, hotspot sharing and
 * End room.
 *
 * [endpoint] is the master's `"ip:port"` (from `MasterViewModel.endpoint`); null while the room is
 * not live yet. [fingerprint] is the master's TLS certificate fingerprint, embedded in the join
 * QR so guests pin the master's identity. When [hotspot] is active its credentials are also
 * embedded in the join QR so a guest app can connect to the master's own network and join in one
 * scan. [playing] hides the "Play for everyone" button once playback has started.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun InviteSheet(
    endpoint: String?,
    pin: String,
    fingerprint: String?,
    guests: List<String>,
    playing: Boolean,
    hotspot: HotspotState,
    onCreateHotspot: () -> Unit,
    onStopHotspot: () -> Unit,
    onPlayForEveryone: () -> Unit,
    onEndRoom: () -> Unit,
    onDismiss: () -> Unit,
) {
    val host = remember(endpoint) { endpoint?.substringBeforeLast(':', "")?.takeIf { it.isNotBlank() } }
    val port = remember(endpoint) { endpoint?.substringAfterLast(':', "")?.toIntOrNull() }
    val ready = host != null && port != null && pin.isNotBlank()
    val hotspotInfo = (hotspot as? HotspotState.Active)?.info
    val joinLink = remember(host, port, pin, fingerprint, hotspotInfo) {
        if (ready) {
            JoinLink.build(
                host = host!!,
                port = port!!,
                pin = pin,
                wifiSsid = hotspotInfo?.ssid,
                wifiPassphrase = hotspotInfo?.passphrase,
                wifiSecurity = hotspotInfo?.security,
                fingerprint = fingerprint,
            )
        } else {
            null
        }
    }
    val manualCode = remember(host, port, pin) { if (ready) JoinLink.buildCode(host!!, port!!, pin) else null }

    var confirmEnd by remember { mutableStateOf(false) }
    var confirmHotspot by remember { mutableStateOf(false) }
    var permissionDenied by remember { mutableStateOf(false) }

    val context = LocalContext.current
    val copyHotspotPassword = { passphrase: String ->
        // Marked sensitive so Android 13+ hides it from the clipboard overlay and recent apps;
        // it is a network credential.
        val clip = ClipData.newPlainText("SyncStream hotspot password", passphrase).apply {
            description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(clip)
    }
    val hotspotPermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            listOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        if (result.values.all { it }) {
            permissionDenied = false
            onCreateHotspot()
        } else {
            permissionDenied = true
        }
    }
    val createHotspot = {
        val missing = hotspotPermissions.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) onCreateHotspot() else permissionLauncher.launch(missing.toTypedArray())
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = SyncSpacing.xl)
                .padding(bottom = SyncSpacing.xl),
            verticalArrangement = Arrangement.spacedBy(SyncSpacing.l),
        ) {
            Text("Invite guests", style = MaterialTheme.typography.titleLarge)

            Row(
                horizontalArrangement = Arrangement.spacedBy(SyncSpacing.l),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (joinLink != null) {
                    JoinQr(joinLink)
                } else {
                    CircularProgressIndicator(Modifier.size(48.dp))
                }
                Column(verticalArrangement = Arrangement.spacedBy(SyncSpacing.xs)) {
                    Text(
                        "Room code",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(pin.ifEmpty { "••••" }, style = SyncTextStyles.code)
                    Text(
                        "Rooms nearby show this room automatically",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(SyncSpacing.s)) {
                Text("Guests · ${guests.size} of 4", style = MaterialTheme.typography.labelLarge)
                if (guests.isEmpty()) {
                    Text(
                        "Nobody has joined yet",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    guests.forEach { name ->
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(SyncSpacing.m),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            GuestAvatar(name)
                            Text(name, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }

            if (manualCode != null) {
                SelectionContainer {
                    Text(
                        "Trouble connecting? Code: $manualCode",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(SyncSpacing.s)) {
                Text("Not on the same Wi-Fi?", style = MaterialTheme.typography.labelLarge)
                Text(
                    "Create a hotspot on this device. Guests join it, then the QR connects them to the room automatically.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "The app-created hotspot is local to this room and does not provide internet.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                when (hotspot) {
                    is HotspotState.Active -> {
                        val passphrase = hotspot.info.passphrase
                        val numeric8 = passphrase != null &&
                            passphrase.length == 8 && passphrase.all { it.isDigit() }
                        SelectionContainer {
                            Column(verticalArrangement = Arrangement.spacedBy(SyncSpacing.xs)) {
                                Text("Network: ${hotspot.info.ssid}", style = MaterialTheme.typography.bodyMedium)
                                if (passphrase != null) {
                                    Text(
                                        if (numeric8) "Password (8 digits): $passphrase" else "Password: $passphrase",
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                } else {
                                    Text("Open network (no password)", style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                        if (passphrase != null) {
                            SecondaryButton(
                                "Copy password",
                                onClick = { copyHotspotPassword(passphrase) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Text(
                            "Guests on Android 10+ can scan the QR to connect and join in one step. Others can join this Wi-Fi, then scan again.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            if (numeric8) {
                                "This hotspot uses an 8-digit password. Guests can also scan the QR to connect automatically."
                            } else {
                                "Android generates this password. Scanning the QR is the easiest way for guests to join."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        SecondaryButton("Stop hotspot", onStopHotspot, Modifier.fillMaxWidth())
                    }
                    is HotspotState.Starting -> Row(
                        horizontalArrangement = Arrangement.spacedBy(SyncSpacing.m),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(Modifier.size(20.dp))
                        Text("Starting hotspot…", style = MaterialTheme.typography.bodyMedium)
                    }
                    is HotspotState.Failed -> InfoBanner(
                        title = "Couldn't create hotspot",
                        body = hotspot.message,
                        tone = BannerTone.Warning,
                    ) {
                        SecondaryButton("Try again", {
                            permissionDenied = false
                            createHotspot()
                        })
                    }
                    HotspotState.Idle -> {
                        if (permissionDenied) {
                            InfoBanner(
                                title = "Permission needed",
                                body = "Allow nearby Wi-Fi devices (or Location on older Android) to create a hotspot.",
                                tone = BannerTone.Warning,
                            ) {
                                SecondaryButton("Try again", {
                                    permissionDenied = false
                                    createHotspot()
                                })
                            }
                        }
                        SecondaryButton(
                            "Create hotspot",
                            onClick = {
                                if (guests.isEmpty()) createHotspot() else confirmHotspot = true
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            if (!playing) {
                PrimaryButton("Play for everyone", onPlayForEveryone, Modifier.fillMaxWidth(), large = true)
            }
            SecondaryButton("End room", { confirmEnd = true }, Modifier.fillMaxWidth(), large = true)
        }
    }

    if (confirmEnd) {
        ConfirmDialog(
            title = "End room?",
            body = "Guests will be disconnected.",
            confirmText = "End room",
            onConfirm = { confirmEnd = false; onEndRoom() },
            onDismiss = { confirmEnd = false },
            destructive = true,
        )
    }

    if (confirmHotspot) {
        ConfirmDialog(
            title = "Create a hotspot?",
            body = "Guests on the current Wi-Fi will be disconnected and need to join the hotspot instead.",
            confirmText = "Create hotspot",
            onConfirm = { confirmHotspot = false; createHotspot() },
            onDismiss = { confirmHotspot = false },
        )
    }
}
