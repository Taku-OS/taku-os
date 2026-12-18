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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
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
import org.agentos.agent.home.design.TakuIcons
import org.agentos.agent.home.design.TakuRadius
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.design.TakuTheme
import org.agentos.live.handoff.Handoff
import org.agentos.live.handoff.HANDOFF_TITLE
import org.agentos.live.handoff.HandoffPairing
import org.agentos.live.handoff.HandoffState
import org.agentos.live.handoff.Wire
import org.agentos.live.handoff.handoffError
import org.agentos.live.handoff.statusText

/** Enrollment never saves credentials in Compose/Activity saved state, screenshots or a URI. */
@Composable
internal fun HandoffDialog(
    state: HandoffState,
    live: Boolean,
    endSession: () -> Unit,
    connect: (String, Boolean) -> Unit,
    dismiss: () -> Unit,
) {
    val app = LocalContext.current
    var saved by remember(state.connected) { mutableStateOf(HandoffPairing.saved(app)) }
    var mic by remember { mutableStateOf(state.mic) }
    var code by remember { mutableStateOf("") }
    var scan by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        scan = granted
        if (!granted) issue = "没有相机权限，可以粘贴配对码。"
    }

    Dialog(onDismissRequest = dismiss, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        val colors = TakuTheme.colors
        val radii = RoundedCornerShape(TakuRadius.card)
        Column(
            Modifier.fillMaxWidth().imePadding().clip(radii).background(PanelColors.page)
                .verticalScroll(rememberScrollState()).padding(TakuSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(TakuSpacing.md),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                PanelText(HANDOFF_TITLE, TakuTheme.type.headingLg, Modifier.weight(1f))
                GlyphButton(TakuIcons.Close, "关闭设备面板", dismiss)
            }
            if (!state.enabled) {
                if (live) {
                    PanelText("配对前需要结束当前 Live 会话。配对后可重新开始。", TakuTheme.type.bodyMd)
                    PanelButton("结束会话并进入配对", endSession, Modifier.fillMaxWidth())
                } else {
                    PanelText(
                        "让手机和 Mac 连接同一局域网。在 Mac 的 Taku Dive 准备共享时，点右上角的设备图标，选择「开始配对」。只扫描自己的 Mac。配对后可交接操作，按你的要求打开手机相机。",
                        TakuTheme.type.bodyMd, color = colors.textTertiary,
                    )
                    if (scan) {
                        PairingScanner(
                            found = { code = it; scan = false; issue = "" },
                            unavailable = { scan = false; issue = "无法打开相机，请粘贴配对码。" },
                        )
                        PanelButton("取消扫码", { scan = false }, style = PanelButtonStyle.QUIET)
                    } else {
                        PanelButton(
                            if (Wire.parse(code) != null) "已识别 · 重新扫码" else "扫描 Mac 上的二维码",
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
                            onValueChange = { code = it.trim().take(129); issue = "" },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            textStyle = TakuTheme.type.bodyMd.copy(color = colors.textPrimary),
                            cursorBrush = SolidColor(colors.textPrimary),
                            modifier = Modifier.fillMaxWidth().clip(radii).background(PanelColors.card)
                                .padding(TakuSpacing.lg).semantics { contentDescription = "配对码" },
                            decorationBox = { input ->
                                if (code.isEmpty()) PanelText(
                                    if (saved) "已保存配对，或粘贴新配对码" else "或粘贴配对码",
                                    TakuTheme.type.bodyMd, color = colors.textTertiary,
                                )
                                input()
                            },
                        )
                        Group {
                            SwitchRow("用手机收音", mic, { mic = it }, "Mac 操作时，将手机声音转发到 Mac 的 Skydive。")
                        }
                        PanelButton(
                            if (saved && code.isBlank()) "连接上次的 Mac" else "配对并连接",
                            {
                                if (code.isNotEmpty() && Wire.parse(code) == null) issue = "配对码不完整，请重新扫码。"
                                else {
                                    connect(code, mic)
                                    code = ""
                                }
                            },
                            Modifier.fillMaxWidth(), enabled = code.isNotEmpty() || saved,
                        )
                        if (saved) PanelRow("忘记已配对的设备", ink = colors.accentDestructive, onClick = {
                            HandoffPairing.disconnect(app, forget = true)
                            saved = false
                        })
                    }
                }
            } else {
                Group {
                    PanelRow(state.peer.ifBlank { "Mac" }, detail = state.statusText())
                    Hairline()
                    PanelRow("手机收音", value = if (state.mic) "已允许" else "已关闭")
                }
                if (state.role == "host") PanelButton(
                    "交给 Mac", { Handoff.transfer() }, Modifier.fillMaxWidth(),
                )
                if (state.role == "standby" || state.role == "paused") PanelButton(
                    "切回本机", Handoff::reclaim, Modifier.fillMaxWidth(),
                )
                if (state.connected && state.role != "paused") PanelButton(
                    "全部停止", Handoff::stop, Modifier.fillMaxWidth(), PanelButtonStyle.QUIET,
                )
                PanelRow("断开连接", ink = colors.accentDestructive, onClick = { HandoffPairing.disconnect(app) })
            }
            (issue.ifBlank { handoffError(state.error).orEmpty() }).takeIf { it.isNotEmpty() }?.let {
                PanelText(it, TakuTheme.type.bodyMd, color = colors.accentDestructive)
            }
        }
    }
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
                    if (accepting) result.getValue(reader)?.firstNotNullOfOrNull { it.rawValue?.takeIf { code -> Wire.parse(code) != null } }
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
