package com.syncstream.ui.client

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.NoPhotography
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.ResultPoint
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeResult
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import com.syncstream.core.JoinInfo
import com.syncstream.core.JoinLink
import com.syncstream.ui.components.EmptyState
import com.syncstream.ui.components.PrimaryButton
import com.syncstream.ui.components.SecondaryButton
import com.syncstream.ui.theme.SyncSpacing
import com.syncstream.ui.theme.SyncTheme
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Guest — Scan. Opens straight onto the full-screen QR scanner. The camera permission is requested
 * on entry if not yet granted; a denial (or the close button) calls [onBack]. A valid join QR joins
 * that room directly with its PIN and calls [onJoined] (one-shot).
 *
 * If the QR came from a master sharing its own local-only hotspot, this screen first connects the
 * guest to that Wi-Fi network (Android 10+, with the system's approval dialog) and then joins the
 * room. Older devices get the SSID/passphrase to connect manually. A cameraless device (e.g.
 * Android TV) is told to use Enter code instead; Home normally hides Scan QR there anyway.
 */
@Composable
fun ScanScreen(viewModel: ClientViewModel, onJoined: () -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val hasCameraHardware = remember {
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
    }
    if (!hasCameraHardware) {
        Box(
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .safeDrawingPadding(),
            contentAlignment = Alignment.Center,
        ) {
            EmptyState(
                Icons.Filled.NoPhotography,
                "No camera on this device",
                "Use Enter code to join a room instead.",
                action = { SecondaryButton("Back", onClick = onBack) },
            )
        }
        return
    }

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasCameraPermission = granted
        if (!granted) onBack()
    }
    LaunchedEffect(Unit) {
        viewModel.clearHotspotJoin()
        if (!hasCameraPermission) permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    val hotspotJoin by viewModel.hotspotJoin.collectAsStateWithLifecycle()
    val directJoin by viewModel.directJoin.collectAsStateWithLifecycle()
    var lastInfo by remember { mutableStateOf<JoinInfo?>(null) }
    var manualError by remember { mutableStateOf<String?>(null) }
    var pendingInfo by remember { mutableStateOf<JoinInfo?>(null) }
    var showManual by remember { mutableStateOf(false) }
    var manualCode by remember { mutableStateOf("") }

    val wifiPermission = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
    }
    val wifiLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        val info = pendingInfo
        pendingInfo = null
        if (info == null) return@rememberLauncherForActivityResult
        when {
            !result.values.all { it } -> {
                manualError = "Allow nearby Wi-Fi devices (or Location on older Android) to connect " +
                    "to the host's hotspot."
            }
            Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2 && !locationEnabled(context) -> {
                manualError = "Turn on Location services, then scan the QR again to connect to the " +
                    "host's hotspot."
            }
            else -> viewModel.joinWithHotspot(info)
        }
    }

    fun attemptHotspot(info: JoinInfo) {
        manualError = null
        when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ->
                manualError = manualHotspotMessage(info)
            ContextCompat.checkSelfPermission(context, wifiPermission) != PackageManager.PERMISSION_GRANTED -> {
                pendingInfo = info
                wifiLauncher.launch(arrayOf(wifiPermission))
            }
            Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2 && !locationEnabled(context) ->
                manualError = "Turn on Location services, then scan the QR again to connect to the " +
                    "host's hotspot."
            else -> viewModel.joinWithHotspot(info)
        }
    }

    // One-shot: the scanner can fire repeatedly before it pauses; only the first valid QR joins.
    val handled = remember { AtomicBoolean(false) }
    val join: (JoinInfo) -> Unit = { info ->
        if (handled.compareAndSet(false, true)) {
            lastInfo = info
            manualError = null
            if (info.wifiSsid.isNullOrBlank()) {
                viewModel.joinDirect(RoomTarget(info.host, info.port, info.host, info.fingerprint), info.pin)
                onJoined()
            } else {
                attemptHotspot(info)
            }
        }
    }

    LaunchedEffect(hotspotJoin) {
        if (hotspotJoin is HotspotJoinState.Joined) {
            viewModel.clearHotspotJoin()
            onJoined()
        }
    }

    val close = {
        viewModel.cancelHotspotJoin()
        onBack()
    }
    BackHandler(onBack = close)

    val openManualDialog = {
        manualCode = lastInfo?.let { JoinLink.buildCode(it.host, it.port, it.pin) } ?: ""
        showManual = true
    }

    if (hasCameraPermission) {
        val overlay: @Composable BoxScope.() -> Unit = {
            when (val state = hotspotJoin) {
                is HotspotJoinState.Connecting -> {
                    val dialingRoom =
                        (directJoin as? DirectJoinState.Connecting)?.stage ==
                            DirectJoinState.Connecting.Stage.DialingRoom
                    val roomEndpoint = lastInfo?.let { "${it.host}:${it.port}" } ?: "the room"
                    ScanStatusCard(
                        title = if (dialingRoom) "Joining room" else "Connecting to hotspot",
                        body = if (dialingRoom) {
                            "Connected to \"${state.ssid}\". Checking $roomEndpoint…"
                        } else {
                            "Joining \"${state.ssid}\". Approve the Wi-Fi prompt if Android shows one."
                        },
                        busy = true,
                        backText = "Cancel",
                        onBack = close,
                    )
                }
                is HotspotJoinState.Failed -> {
                    val failedTitle = (directJoin as? DirectJoinState.Failed)?.title ?: "Couldn't auto-connect"
                    ScanStatusCard(
                        title = failedTitle,
                        body = state.message,
                        busy = false,
                        primaryText = "Try again",
                        onPrimary = { lastInfo?.let(::attemptHotspot) ?: close() },
                        secondaryText = if (lastInfo != null) "Connect manually" else null,
                        onSecondary = openManualDialog,
                        backText = "Back to home",
                        onBack = close,
                    )
                }
                else -> if (manualError != null) {
                    ScanStatusCard(
                        title = "Connect manually",
                        body = manualError.orEmpty(),
                        busy = false,
                        primaryText = "Try again",
                        onPrimary = { lastInfo?.let(::attemptHotspot) ?: close() },
                        secondaryText = if (lastInfo != null) "Connect manually" else null,
                        onSecondary = openManualDialog,
                        backText = "Back to home",
                        onBack = close,
                    )
                }
            }
        }
        FullScreenScanner(onResult = join, onClose = close, overlay = overlay)
        if (showManual) {
            ManualConnectDialog(
                code = manualCode,
                onCodeChange = { manualCode = it },
                onConnect = {
                    JoinLink.parseCode(manualCode)?.let { info ->
                        showManual = false
                        viewModel.clearHotspotJoin()
                        viewModel.joinDirect(RoomTarget(info.host, info.port, info.host, info.fingerprint), info.pin)
                        onJoined()
                    }
                },
                onDismiss = { showManual = false },
            )
        }
    } else {
        // Waiting on the permission dialog: keep the camera-black backdrop rather than flashing UI.
        Box(Modifier.fillMaxSize().background(Color.Black))
    }
}

@Composable
private fun BoxScope.ScanStatusCard(
    title: String,
    body: String,
    busy: Boolean,
    primaryText: String? = null,
    onPrimary: () -> Unit = {},
    secondaryText: String? = null,
    onSecondary: () -> Unit = {},
    backText: String = "Back",
    onBack: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .align(Alignment.Center)
            .padding(SyncSpacing.xl)
            .fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 6.dp,
    ) {
        Column(
            modifier = Modifier.padding(SyncSpacing.xl),
            verticalArrangement = Arrangement.spacedBy(SyncSpacing.m),
        ) {
            if (busy) {
                CircularProgressIndicator(Modifier.size(28.dp))
            }
            Text(title, style = MaterialTheme.typography.titleLarge)
            Text(
                body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (primaryText != null) {
                PrimaryButton(primaryText, onPrimary, Modifier.fillMaxWidth())
            }
            if (secondaryText != null) {
                SecondaryButton(secondaryText, onSecondary, Modifier.fillMaxWidth())
            }
            SecondaryButton(backText, onBack, Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun FullScreenScanner(
    onResult: (JoinInfo) -> Unit,
    onClose: () -> Unit,
    overlay: @Composable BoxScope.() -> Unit = {},
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val holder = remember { object { var view: DecoratedBarcodeView? = null } }
    val colors = SyncTheme.colors

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                DecoratedBarcodeView(ctx).apply {
                    barcodeView.decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE))
                    setStatusText("")
                    decodeContinuous(object : BarcodeCallback {
                        override fun barcodeResult(result: BarcodeResult) {
                            JoinLink.parse(result.text ?: return)?.let {
                                pause()
                                onResult(it)
                            }
                        }

                        override fun possibleResultPoints(resultPoints: MutableList<ResultPoint>) = Unit
                    })
                    holder.view = this
                }
            },
        )

        IconButton(
            onClick = onClose,
            modifier = Modifier
                .align(Alignment.TopStart)
                .windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .padding(SyncSpacing.s),
        ) {
            Icon(Icons.Filled.Close, contentDescription = "Close scanner", tint = colors.onScrim)
        }

        Text(
            "Point at the QR code on the host's screen",
            color = colors.onScrim,
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(colors.scrim)
                .windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                .padding(SyncSpacing.xl),
        )

        overlay()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> holder.view?.resume()
                Lifecycle.Event.ON_PAUSE -> holder.view?.pause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            holder.view?.pause()
        }
    }
}

private fun locationEnabled(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return true
    val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return true
    return manager.isLocationEnabled
}

private fun manualHotspotMessage(info: JoinInfo): String {
    val ssid = info.wifiSsid ?: "the host's hotspot"
    val password = info.wifiPassphrase
    return if (password.isNullOrBlank()) {
        "Connect to \"$ssid\" in Wi-Fi settings, then scan the QR again."
    } else {
        "Connect to \"$ssid\" (password \"$password\") in Wi-Fi settings, then scan the QR again."
    }
}
