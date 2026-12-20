package org.agentos.live.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.agentos.agent.home.R
import org.agentos.agent.home.design.TakuIcon
import org.agentos.agent.home.design.TakuIcons
import org.agentos.agent.home.design.TakuRadius
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.design.TakuTheme
import org.agentos.live.handoff.HandoffRoute
import org.agentos.live.handoff.compactStatus
import org.agentos.live.handoff.destinations
import org.agentos.live.handoff.device
import org.agentos.live.handoff.micLabel
import org.agentos.live.handoff.returnRoute
import org.agentos.live.handoff.route
import org.agentos.live.handoff.shouldShowResume
import org.agentos.live.handoff.HandoffState
import org.agentos.live.handoff.errorText
import org.agentos.live.handoff.localOperation
import org.agentos.live.handoff.operatedId
import org.agentos.live.handoff.switching

/** The panel pauses local capture. Only an explicit resume can share the app under it again. */
@Composable
internal fun HandoffCard(state: PanelState, actions: PanelActions) {
    val group = state.group
    val deciding = group.confirmationTargetId.isNotEmpty()
    val context = LocalContext.current
    var folded by remember(deciding, group.switching, group.error) { mutableStateOf(false) }
    val canResume = shouldShowResume(state.session.active, state.waitingForHandoff, group)
    TakuTheme(dark = true) {
        val colors = TakuTheme.colors
        Column(
            Modifier.widthIn(max = 400.dp).fillMaxWidth().clip(RoundedCornerShape(TakuRadius.card))
                .background(colors.canvas).padding(horizontal = TakuSpacing.lg, vertical = TakuSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(TakuSpacing.sm),
        ) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                if (folded) {
                    if (group.localOperation) Pointer(20)
                    PanelText(group.compactStatus(context, panelOpen = true), TakuTheme.type.bodyMdMedium,
                        Modifier.weight(1f).padding(horizontal = TakuSpacing.sm))
                } else {
                    PanelText("Taku Live", TakuTheme.type.bodyLgMedium, Modifier.weight(1f))
                }
                if (!deciding) {
                    GlyphButton(TakuIcons.Sliders, stringResource(R.string.live_handoff_device_settings), actions::openSettings)
                    when {
                        folded -> GlyphButton(TakuIcons.Expand, stringResource(R.string.live_handoff_open_panel), { folded = false })
                        else -> GlyphButton(TakuIcons.Collapse, stringResource(R.string.live_handoff_collapse), { folded = true })
                    }
                }
            }
            when {
                folded -> if (canResume) {
                    PanelButton(stringResource(R.string.live_handoff_resume), actions::resume, Modifier.fillMaxWidth(), PanelButtonStyle.QUIET)
                } else Unit
                deciding -> MicDecision(group, actions)
                else -> {
                    DeviceStatus(state)
                    group.errorText(context)?.let { message ->
                        PanelText(message, TakuTheme.type.bodyMd, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            color = colors.accentDestructive)
                    }
                    when {
                        group.switching || state.waitingForHandoff -> {
                            if (group.canCancel) PanelButton(stringResource(R.string.live_handoff_cancel), { actions.cancelSwitch("") },
                                Modifier.fillMaxWidth(), PanelButtonStyle.QUIET)
                        }
                        group.localOperation && state.session.active -> Switches(state, actions)
                        else -> group.returnRoute()?.let { route ->
                            val label = if (group.role == "paused") R.string.live_handoff_start else R.string.live_handoff_take_over
                            PanelButton(stringResource(label), { actions.switchTo(route) }, Modifier.fillMaxWidth(), enabled = !state.starting)
                            val preview = state.preview(route)
                            val after = if (group.role == "paused") preview else stringResource(R.string.live_handoff_after_detail, preview)
                            PanelText(after, TakuTheme.type.bodyMd, Modifier.fillMaxWidth(),
                                colors.textSecondary, TextAlign.Center)
                        }
                    }
                    if (canResume) {
                        PanelButton(stringResource(R.string.live_handoff_resume), actions::resume, Modifier.fillMaxWidth(),
                            if (group.switching || state.waitingForHandoff) PanelButtonStyle.PRIMARY else PanelButtonStyle.QUIET)
                    }
                    if (group.role != "paused" || state.session.active) {
                        Hairline()
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            if (state.canToggleMic && !group.switching) {
                                val label = if (state.mutedByChoice) R.string.live_handoff_unmute else R.string.live_handoff_mute
                                CardAction(stringResource(label), TakuIcons.Mic, actions::toggleMute, Modifier.weight(1f))
                            }
                            CardAction(stringResource(R.string.live_handoff_end), TakuIcons.Stop, actions::stopGroup,
                                Modifier.weight(1f), destructive = true)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DeviceStatus(state: PanelState) {
    val group = state.group
    val context = LocalContext.current
    val colors = TakuTheme.colors
    val operated = group.operatedId
    val moving = group.switching || state.waitingForHandoff
    val localMic = group.ownerId == group.selfId && group.selfId.isNotEmpty()
    val muted = if (localMic && state.canToggleMic) state.mutedByChoice else group.ownerMuted
    val title = when {
        group.holderLost -> stringResource(R.string.live_handoff_reconnecting)
        moving && group.pendingTargetId.isNotEmpty() -> stringResource(R.string.live_handoff_switching_to, group.device(context, group.pendingTargetId))
        moving -> stringResource(R.string.live_handoff_switching)
        operated.isEmpty() -> stringResource(R.string.live_handoff_paused)
        else -> group.device(context, operated)
    }
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) { heading(); liveRegion = LiveRegionMode.Polite }
            .padding(bottom = TakuSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TakuSpacing.md),
    ) {
        // No colored pointer on a phone that only owns the microphone.
        if (group.localOperation && !moving) Pointer(42)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(TakuSpacing.xs)) {
            // Allow the status to move to the next line before squeezing the device name.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm)) {
                PanelText(title, TakuTheme.type.subHeadingLg, Modifier.align(Alignment.CenterVertically))
                if (!moving && operated.isNotEmpty()) {
                    PanelText(stringResource(if (group.localOperation) R.string.live_handoff_here else R.string.live_handoff_in_use),
                        TakuTheme.type.bodyMdMedium, Modifier.align(Alignment.CenterVertically),
                        color = if (group.localOperation) colors.accentBrand else colors.textSecondary)
                }
            }
            val mic = when {
                moving && group.pendingTargetId.isNotEmpty() ->
                    stringResource(R.string.live_handoff_after_detail, state.preview(group.route(group.pendingTargetId)))
                moving -> stringResource(R.string.live_handoff_mic_unknown)
                group.ownerId.isEmpty() -> stringResource(R.string.live_handoff_no_mic)
                localMic && muted == false -> stringResource(R.string.live_handoff_on_resume, group.micLabel(context, group.ownerId, false))
                muted == false -> stringResource(R.string.live_handoff_talk_to, group.device(context, group.ownerId))
                else -> group.micLabel(context, group.ownerId, muted)
            }
            // A green microphone is an invitation to speak now. A local mic pauses while this panel is open.
            val audible = !moving && !localMic && group.ownerId.isNotEmpty() && muted == false
            val tint = if (audible) colors.accentPositive else colors.textSecondary
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TakuSpacing.xs)) {
                TakuIcon(TakuIcons.Mic, 18.dp, tint = tint)
                PanelText(mic, TakuTheme.type.bodyLgMedium, Modifier.weight(1f), color = tint)
            }
        }
    }
}

@Composable
private fun Pointer(size: Int) {
    val orange = TakuTheme.colors.accentBrand
    Box(Modifier.size(size.dp).clip(RoundedCornerShape(TakuRadius.lg)).background(orange.copy(alpha = 0.15f)),
        contentAlignment = Alignment.Center) {
        Image(
            painterResource(R.drawable.live_handoff_pointer), contentDescription = null,
            modifier = Modifier.size((size * 0.6f).dp), colorFilter = ColorFilter.tint(orange),
        )
    }
}

@Composable
private fun PanelState.preview(route: HandoffRoute): String {
    val context = LocalContext.current
    return when {
        route.mic == group.selfId && route.muted == false && !settings.liveMic -> stringResource(R.string.live_handoff_mic_blocked)
        route.mic == group.selfId && route.muted == false && !micPermission -> stringResource(R.string.live_handoff_mic_permission)
        else -> group.micLabel(context, route.mic, route.muted, compact = true)
    }
}

@Composable
private fun Switches(state: PanelState, actions: PanelActions) {
    val group = state.group
    val choices = group.destinations()
    if (choices.isEmpty()) return
    val context = LocalContext.current
    val colors = TakuTheme.colors
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Keep the preview next to its target. At large text sizes put it below the
        // name and give it an explicit label instead of keeping a second column.
        val stack = maxWidth < 252.dp * LocalDensity.current.fontScale
        Column(verticalArrangement = Arrangement.spacedBy(TakuSpacing.sm)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                PanelText(stringResource(R.string.live_handoff_switch), TakuTheme.type.bodySmMedium, color = colors.textSecondary)
                if (!stack) PanelText(stringResource(R.string.live_handoff_after), TakuTheme.type.bodySmMedium, color = colors.textSecondary)
            }
            Group {
                choices.forEachIndexed { index, route ->
                    if (index > 0) Hairline()
                    Row(
                        Modifier.fillMaxWidth().clickable(role = Role.Button) { actions.switchTo(route) }
                            .heightIn(min = 52.dp).padding(horizontal = TakuSpacing.md, vertical = TakuSpacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm),
                    ) {
                        val device = group.device(context, route.target)
                        val preview = state.preview(route)
                        val tint = if (route.muted == true) colors.accentBrand else colors.textSecondary
                        if (stack) {
                            Column(Modifier.weight(1f)) {
                                PanelText(device, TakuTheme.type.bodyLgMedium)
                                PanelText(stringResource(R.string.live_handoff_after_detail, preview),
                                    TakuTheme.type.bodyMd, color = tint)
                            }
                        } else {
                            PanelText(device, TakuTheme.type.bodyLgMedium, Modifier.weight(1f))
                            PanelText(preview, TakuTheme.type.bodyMd, Modifier.weight(1f), tint, TextAlign.End)
                        }
                        TakuIcon(TakuIcons.Chevron, 16.dp, tint = colors.textTertiary)
                    }
                }
            }
        }
    }
}

@Composable
private fun MicDecision(group: HandoffState, actions: PanelActions) {
    val context = LocalContext.current
    val target = group.device(context, group.confirmationTargetId)
    val id = group.confirmationId
    BackHandler { actions.cancelSwitch(id) }
    Column(
        Modifier.fillMaxWidth().padding(bottom = TakuSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(TakuSpacing.md),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        TakuIcon(TakuIcons.Mic, 28.dp, tint = TakuTheme.colors.accentBrand)
        PanelText(stringResource(R.string.live_handoff_confirm_title, target), TakuTheme.type.subHeadingLg,
            Modifier.semantics { heading(); liveRegion = LiveRegionMode.Assertive }, align = TextAlign.Center)
        val detail = if (group.ownerMuted == null) R.string.live_handoff_confirm_unknown else R.string.live_handoff_confirm_detail
        PanelText(stringResource(detail, target), TakuTheme.type.bodyMd,
            color = TakuTheme.colors.textSecondary, align = TextAlign.Center)
        PanelButton(stringResource(R.string.live_handoff_confirm_open), { actions.confirmSwitch(id, false) }, Modifier.fillMaxWidth())
        PanelButton(stringResource(R.string.live_handoff_confirm_muted), { actions.confirmSwitch(id, true) },
            Modifier.fillMaxWidth(), PanelButtonStyle.QUIET)
        CardAction(stringResource(R.string.live_handoff_cancel), TakuIcons.Close, { actions.cancelSwitch(id) }, Modifier.fillMaxWidth())
    }
}

@Composable
private fun CardAction(title: String, icon: TakuIcons, onClick: () -> Unit, modifier: Modifier, destructive: Boolean = false) {
    val color = if (destructive) TakuTheme.colors.accentDestructive else TakuTheme.colors.textPrimary
    Row(modifier.clip(RoundedCornerShape(TakuRadius.lg)).clickable(role = Role.Button, onClick = onClick)
        .heightIn(min = 48.dp).padding(horizontal = TakuSpacing.xs),
        horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically) {
        TakuIcon(icon, 16.dp, tint = color)
        PanelText(title, TakuTheme.type.bodyLgMedium, Modifier.weight(1f, fill = false), color, TextAlign.Center)
    }
}
