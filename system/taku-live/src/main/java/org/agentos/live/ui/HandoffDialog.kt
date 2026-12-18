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
import org.agentos.live.handoff.Handoff
import org.agentos.live.handoff.HANDOFF_TITLE
import org.agentos.live.handoff.HandoffPairing
import org.agentos.live.handoff.HandoffState
import org.agentos.live.handoff.canAddPeer
import org.agentos.live.handoff.localName
import org.agentos.live.handoff.canClaim
import org.agentos.live.handoff.numbered
import org.agentos.live.handoff.selfNumbered
import org.agentos.live.handoff.errorText
import org.agentos.live.handoff.LiveFacts
import org.agentos.live.handoff.quiet
import org.agentos.live.handoff.readyForTransfer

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
    takeControl: () -> Unit,
    dismiss: () -> Unit,
) {
    val hasPeers = state.peers.isNotEmpty()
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
                PanelText(HANDOFF_TITLE, TakuTheme.type.headingLg, Modifier.weight(1f))
                GlyphButton(TakuIcons.Close, "关闭设备面板", close)
            }
            // The one switch. Everything else on this page follows from it.
            Group {
                SwitchRow(
                    HANDOFF_TITLE, continuity, setContinuity,
                    "打开后，本机和已配对的设备保持连接，可以随时被交到控制权。拿到控制权的那台用自己的麦克风聆听并操作，" +
                        "其余的不收音。锁屏时不会接手。关闭即退出设备组。",
                )
            }
            if (continuity) when {
                state.inviting -> Invitation(state.inviteCode)
                state.connecting -> PanelText("正在连接新设备…", TakuTheme.type.bodyMd)
                adding && state.canAddPeer -> {
                    if (live) {
                        PanelText("新增设备前需要结束 Live。已连接的设备会保留。", TakuTheme.type.bodyMd)
                        PanelButton("结束会话并进入配对", endSession, Modifier.fillMaxWidth())
                    } else {
                        Enrollment(state, connect, invite)
                    }
                    if (hasPeers) PanelButton("返回设备列表", { adding = false }, Modifier.fillMaxWidth(), PanelButtonStyle.QUIET)
                }
                else -> {
                    DeviceControls(state, live, takeControl)
                    if (state.canAddPeer) {
                        PanelButton("添加设备", { adding = true }, Modifier.fillMaxWidth(), PanelButtonStyle.QUIET)
                    }
                }
            }
            if (continuity) state.errorText()?.let {
                PanelText(it, TakuTheme.type.bodyMd, color = colors.accentDestructive)
            }
        }
    }
}

@Composable
private fun DeviceControls(state: HandoffState, live: Boolean, takeControl: () -> Unit) {
    val listening = state.role == "host" && live && !state.takingOver
    Group {
        PanelRow(
            "${state.selfNumbered()} · 本机",
            detail = when {
                listening -> "正在聆听"
                state.role == "host" && state.takingOver -> "接手中"
                state.role == "host" -> "持有控制权"
                state.role == "paused" -> "Live 未开始"
                else -> "不收音"
            },
        )
        for (peer in state.peers) {
            Hairline()
            val detail = when {
                state.holderLost && peer.id == state.ownerId -> "失联，正在接替"
                peer.id == state.ownerId -> "正在聆听"
                state.role == "paused" -> "Live 未开始"
                else -> "已连接"
            }
            PanelRow(peer.numbered(), detail = detail)
        }
    }
    val quiet = state.quiet(LiveFacts(live = live, waiting = live && state.role == "standby"))
    if (quiet.code != "OK" && quiet.code != "OFF") PanelText(quiet.detail, TakuTheme.type.bodyMd)
    if (state.readyForTransfer && live) {
        for (peer in state.peers) {
            PanelButton("切到 ${peer.numbered()}", { Handoff.transfer(targetId = peer.id) }, Modifier.fillMaxWidth())
        }
    }
    if (state.role == "host" && live && state.bodyId.isNotEmpty() && state.bodyId != state.selfId) {
        // This phone listens while another one is operated. The user wants this screen back.
        PanelButton("切回本机操作", { Handoff.reclaim() }, Modifier.fillMaxWidth())
    }
    if (state.canClaim && state.bodyId != state.selfId) {
        PanelButton(if (state.role == "paused") "在本机开始" else "切到本机", takeControl, Modifier.fillMaxWidth())
    }
    if (state.connected && state.role != "paused") {
        PanelButton("全部停止", Handoff::stop, Modifier.fillMaxWidth(), PanelButtonStyle.QUIET)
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
        if (!granted) issue = "没有相机权限，可以粘贴配对码。"
    }
    PanelText("本机 · ${state.localName()}", TakuTheme.type.bodyLg)
    PanelText(
        "同一局域网内，新设备只需扫描一台成员的二维码，就会和所有成员自动互连。之后加入的设备也会自动连接。只添加自己的设备。",
        TakuTheme.type.bodyMd,
    )
    if (scan) {
        PairingScanner(
            found = { code = it; scan = false; issue = "" },
            unavailable = { scan = false; issue = "无法打开相机，请粘贴配对码。" },
        )
        PanelButton("取消扫码", { scan = false }, style = PanelButtonStyle.QUIET)
    } else {
        PanelText(
            "手机可在下方显示二维码。Mac 在 Taku 的「多设备接续」里选择「添加设备」。",
            TakuTheme.type.bodySm, color = colors.textTertiary,
        )
        PanelButton("显示本机二维码", invite, Modifier.fillMaxWidth())
        PanelButton(
            if (Handoff.validCode(code)) "已识别 · 重新扫码" else "扫描手机或 Mac 的二维码",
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
                .padding(TakuSpacing.lg).semantics { contentDescription = "配对码" },
            decorationBox = { input ->
                if (code.isEmpty()) PanelText(
                    if (canRestore) "已保存配对，或粘贴新配对码" else "或粘贴配对码",
                    TakuTheme.type.bodyMd, color = colors.textTertiary,
                )
                input()
            },
        )
        PanelButton(
            if (canRestore && code.isBlank()) "连接上次的 Mac" else "配对并连接",
            {
                if (code.isNotEmpty() && !Handoff.validCode(code)) issue = "配对码不完整，请重新扫码。"
                else {
                    connect(code)
                    code = ""
                }
            },
            Modifier.fillMaxWidth(), enabled = code.isNotEmpty() || canRestore,
        )
        if (saved && !state.enabled) PanelRow("忘记已配对的设备", ink = colors.accentDestructive, onClick = {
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
    var reveal by remember(code) { mutableStateOf(false) }
    PanelText("让另一台手机扫码。它会与已有成员自动互连，请勿分享给他人。", TakuTheme.type.bodyMd)
    if (code.isEmpty()) {
        PanelText("正在生成二维码…", TakuTheme.type.bodyMd)
    } else {
        // Render each QR module on pixel boundaries and retain the encoder's four-module quiet zone.
        val qr = remember(code) { invitationQr(code) }
        if (qr != null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
            Canvas(Modifier.size(216.dp).semantics { contentDescription = "本机配对二维码" }) {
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
        PanelButton(if (reveal) "隐藏配对码" else "显示手动配对码", { reveal = !reveal }, Modifier.fillMaxWidth(), PanelButtonStyle.QUIET)
        if (reveal) PanelText(
            code, TakuTheme.type.bodyMd,
            Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = "一次性配对码" },
        )
    }
    PanelButton("取消邀请", Handoff::cancelInvite, Modifier.fillMaxWidth())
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
