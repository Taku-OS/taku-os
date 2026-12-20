package org.agentos.live.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.ImageAnalysis
import androidx.camera.mlkit.vision.MlKitAnalyzer
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import org.agentos.agent.home.R
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.zxing.BarcodeFormat
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import org.agentos.agent.home.design.TakuIcons
import org.agentos.agent.home.design.TakuRadius
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.design.TakuTheme
import org.agentos.live.handoff.device
import org.agentos.live.handoff.micLabel
import org.agentos.live.handoff.Handoff
import org.agentos.live.handoff.HandoffPairing
import org.agentos.live.handoff.HandoffState
import org.agentos.live.handoff.canAddPeer
import org.agentos.live.handoff.displayName
import org.agentos.live.handoff.localName
import org.agentos.live.handoff.operatedId
import org.agentos.live.handoff.errorText

/** Enrollment never saves credentials in Compose/Activity saved state, screenshots or a URI. */
@Composable
internal fun HandoffDialog(
    state: HandoffState,
    live: Boolean,
    endSession: () -> Unit,
    continuity: Boolean,
    setContinuity: (Boolean) -> Unit,
    connect: (String) -> Unit,
    invite: () -> Unit,
    dismiss: () -> Unit,
) {
    val hasPeers = state.peers.isNotEmpty()
    var leaving by remember(continuity, state.enabled) { mutableStateOf(false) }
    var adding by remember(state.peers.map { it.id }) { mutableStateOf(!hasPeers) }
    val close = {
        if (state.inviting) Handoff.cancelInvite()
        dismiss()
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        val colors = TakuTheme.colors
        Column(
            Modifier.fillMaxWidth().imePadding().clip(RoundedCornerShape(TakuRadius.card)).background(PanelColors.page)
                .verticalScroll(rememberScrollState()).padding(TakuSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(TakuSpacing.md),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                PanelText(stringResource(R.string.live_handoff_handoff), TakuTheme.type.subHeadingLg, Modifier.weight(1f))
                GlyphButton(TakuIcons.Close, stringResource(R.string.live_handoff_close_devices), close)
            }
            if (leaving) {
                PanelText(stringResource(R.string.live_handoff_leave_group), TakuTheme.type.headingLg)
                PanelText(stringResource(R.string.live_handoff_leave_detail), TakuTheme.type.bodyMd)
                PanelButton(stringResource(R.string.live_handoff_leave), { setContinuity(false) }, Modifier.fillMaxWidth())
                PanelButton(stringResource(R.string.live_handoff_back), { leaving = false }, Modifier.fillMaxWidth(), PanelButtonStyle.QUIET)
                return@Column
            }
            Group {
                SwitchRow(
                    stringResource(R.string.live_handoff_handoff), continuity,
                    { on -> if (!on && (hasPeers || live)) leaving = true else setContinuity(on) },
                    stringResource(R.string.live_handoff_handoff_description),
                )
            }
            if (continuity) when {
                state.inviting -> Invitation(state.inviteCode)
                state.connecting -> PanelText(stringResource(R.string.live_handoff_connecting), TakuTheme.type.bodyMd)
                adding && state.canAddPeer -> {
                    if (live || state.connected && state.role != "paused") {
                        PanelText(stringResource(R.string.live_handoff_stop_first), TakuTheme.type.bodyMd)
                        PanelButton(stringResource(R.string.live_handoff_end_and_add), endSession, Modifier.fillMaxWidth())
                    } else {
                        Enrollment(state, connect, invite)
                    }
                    if (hasPeers) PanelButton(stringResource(R.string.live_handoff_return_list), { adding = false }, Modifier.fillMaxWidth(), PanelButtonStyle.QUIET)
                }
                else -> {
                    DeviceList(state)
                    if (state.canAddPeer) {
                        PanelButton(stringResource(R.string.live_handoff_add_device), { adding = true }, Modifier.fillMaxWidth(), PanelButtonStyle.QUIET)
                    }
                }
            }
            if (continuity) state.errorText(LocalContext.current)?.let {
                PanelText(it, TakuTheme.type.bodyMd, color = colors.accentDestructive)
            }
        }
    }
}

@Composable
private fun DeviceList(state: HandoffState) {
    val context = LocalContext.current
    Group(stringResource(R.string.live_handoff_paired)) {
        PanelRow(
            stringResource(R.string.live_handoff_connected_self, state.device(context, state.selfId)),
            detail = state.localName(),
            value = if (state.operatedId == state.selfId) stringResource(R.string.live_handoff_in_use) else null,
        )
        for (peer in state.peers.sortedBy { it.slot }) {
            Hairline()
            PanelRow(
                state.device(context, peer.id),
                detail = peer.displayName(),
                value = when {
                    peer.id == state.operatedId -> stringResource(R.string.live_handoff_in_use)
                    peer.id == state.ownerId -> state.micLabel(context, peer.id, state.ownerMuted, compact = true)
                    else -> null
                },
            )
        }
    }
}

@Composable
private fun Enrollment(state: HandoffState, connect: (String) -> Unit, invite: () -> Unit) {
    val app = LocalContext.current
    val colors = TakuTheme.colors
    var saved by remember { mutableStateOf(HandoffPairing.saved(app)) }
    val canRestore = saved && state.peers.none { it.id == "mac" }
    var code by remember { mutableStateOf("") }
    var scan by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        scan = granted
        if (!granted) issue = app.getString(R.string.live_handoff_camera_permission)
    }
    PanelText(stringResource(R.string.live_handoff_connected_self, state.localName()), TakuTheme.type.bodyLg)
    PanelText(
        stringResource(R.string.live_handoff_join_details),
        TakuTheme.type.bodyMd,
    )
    if (state.reconnecting) PanelText(stringResource(R.string.live_handoff_reconnecting), TakuTheme.type.bodyMd)
    if (scan) {
        PairingScanner(
            found = { code = it; scan = false; issue = "" },
            unavailable = { scan = false; issue = app.getString(R.string.live_handoff_camera_error) },
        )
        PanelButton(stringResource(R.string.live_handoff_scan_cancel), { scan = false }, style = PanelButtonStyle.QUIET)
    } else {
        PanelButton(stringResource(R.string.live_handoff_show_qr), invite, Modifier.fillMaxWidth())
        PanelButton(
            if (Handoff.validCode(code)) stringResource(R.string.live_handoff_scan_again) else stringResource(R.string.live_handoff_scan),
            {
                issue = ""
                if (ContextCompat.checkSelfPermission(app, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                    scan = true
                } else camera.launch(Manifest.permission.CAMERA)
            },
            Modifier.fillMaxWidth(), PanelButtonStyle.QUIET,
        )
        BasicTextField(
            value = code,
            onValueChange = { code = it.trim().take(HandoffPairing.MAX_CODE + 1); issue = "" },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            textStyle = TakuTheme.type.bodyMd.copy(color = colors.textPrimary),
            cursorBrush = SolidColor(colors.textPrimary),
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(TakuRadius.card)).background(PanelColors.card)
                .padding(TakuSpacing.lg).semantics { contentDescription = app.getString(R.string.live_handoff_pairing_code) },
            decorationBox = { input ->
                if (code.isEmpty()) PanelText(
                    if (canRestore) stringResource(R.string.live_handoff_saved) else stringResource(R.string.live_handoff_paste),
                    TakuTheme.type.bodyMd, color = colors.textTertiary,
                )
                input()
            },
        )
        PanelButton(
            if (canRestore && code.isBlank()) stringResource(R.string.live_handoff_connect_previous) else stringResource(R.string.live_handoff_connect),
            {
                if (code.isNotEmpty() && !Handoff.validCode(code)) issue = app.getString(R.string.live_handoff_invalid)
                else {
                    connect(code)
                    code = ""
                }
            },
            Modifier.fillMaxWidth(), enabled = code.isNotEmpty() || canRestore,
        )
        if (saved && !state.enabled) PanelRow(stringResource(R.string.live_handoff_forget), ink = colors.accentDestructive, onClick = {
            HandoffPairing.disconnect(app, forget = true)
            saved = false
        })
    }
    if (issue.isNotBlank()) PanelText(issue, TakuTheme.type.bodyMd, color = colors.accentDestructive)
}

internal fun invitationQr(code: String): BitMatrix? {
    if (code.length !in 1..HandoffPairing.MAX_CODE) return null
    return runCatching { QRCodeWriter().encode(code, BarcodeFormat.QR_CODE, 0, 0) }.getOrNull()
}

@Composable
private fun Invitation(code: String) {
    val context = LocalContext.current
    var reveal by remember(code) { mutableStateOf(false) }
    PanelText(stringResource(R.string.live_handoff_invite_details), TakuTheme.type.bodyMd)
    if (code.isEmpty()) {
        PanelText(stringResource(R.string.live_handoff_generating), TakuTheme.type.bodyMd)
    } else {
        // Render each QR module on pixel boundaries and retain the encoder's four-module quiet zone.
        val qr = remember(code) { invitationQr(code) }
        if (qr != null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
            Canvas(Modifier.size(216.dp).semantics { contentDescription = context.getString(R.string.live_handoff_qr) }) {
                drawRect(Color.White)
                val cell = (size.minDimension / qr.width).toInt().coerceAtLeast(1)
                val start = ((size.minDimension - cell * qr.width) / 2).toInt()
                for (y in 0 until qr.height) for (x in 0 until qr.width) {
                    if (qr[x, y]) drawRect(
                        Color.Black, Offset((start + x * cell).toFloat(), (start + y * cell).toFloat()),
                        Size(cell.toFloat(), cell.toFloat()),
                    )
                }
            }
        }
        PanelButton(if (reveal) stringResource(R.string.live_handoff_hide) else stringResource(R.string.live_handoff_reveal), { reveal = !reveal }, Modifier.fillMaxWidth(), PanelButtonStyle.QUIET)
        if (reveal) PanelText(
            code, TakuTheme.type.bodyMd,
            Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = context.getString(R.string.live_handoff_single_code) },
        )
    }
    PanelButton(stringResource(R.string.live_handoff_cancel_invite), Handoff::cancelInvite, Modifier.fillMaxWidth())
}

@Composable
private fun PairingScanner(found: (String) -> Unit, unavailable: () -> Unit) {
    val app = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val preview = remember(app) { PreviewView(app).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE } }
    AndroidView(factory = { preview }, modifier = Modifier.fillMaxWidth().height(216.dp).clip(RoundedCornerShape(TakuRadius.card)))
    DisposableEffect(owner, app) {
        var accepting = true
        val main = ContextCompat.getMainExecutor(app)
        val reader = BarcodeScanning.getClient(BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build())
        val camera = LifecycleCameraController(app)
        runCatching {
            camera.setEnabledUseCases(CameraController.IMAGE_ANALYSIS)
            camera.setImageAnalysisAnalyzer(
                main, MlKitAnalyzer(listOf(reader), ImageAnalysis.COORDINATE_SYSTEM_ORIGINAL, main) { result ->
                    if (accepting) result.getValue(reader)?.firstNotNullOfOrNull { it.rawValue?.takeIf { code -> Handoff.validCode(code) } }
                        ?.let { accepting = false; found(it) }
                },
            )
            preview.controller = camera
            camera.bindToLifecycle(owner)
            val initialized = camera.initializationFuture
            initialized.addListener({ if (accepting && runCatching { initialized.get() }.isFailure) unavailable() }, main)
        }.onFailure { unavailable() }
        onDispose {
            accepting = false
            preview.controller = null
            camera.clearImageAnalysisAnalyzer()
            camera.unbind()
            reader.close()
        }
    }
}
