package org.taku.vault

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.agentos.design.TakuButton
import org.agentos.design.TakuButtonHierarchy
import org.agentos.design.TakuButtonSize
import org.agentos.design.TakuColor
import org.agentos.design.TakuColors
import org.agentos.design.TakuIcon
import org.agentos.design.TakuListGroup
import org.agentos.design.TakuRadius
import org.agentos.design.TakuShapes
import org.agentos.design.TakuSize
import org.agentos.design.TakuSpace
import org.agentos.design.TakuText
import org.agentos.design.TakuTextStyle
import org.agentos.design.TakuTheme

/**
 * The Vault's view helpers on the shared design system (system/design-system): colors follow the
 * system light or dark appearance through [TakuTheme], text uses [TakuText] styles and every
 * size comes from the tokens. Only the pieces the library has no component for live here: the
 * status tag and the stat tile.
 */
internal class VaultStyle(private val context: Context) {
    val colors: TakuColors = TakuTheme.colors(context)

    /** Status tones for [tag]; the colors are design-system accents. */
    enum class Tone { NEUTRAL, BRAND, POSITIVE, WARNING, CRITICAL }

    fun dp(value: Float): Int = TakuTheme.dpInt(context, value)

    fun dp(value: Int): Int = dp(value.toFloat())

    fun toneColor(tone: Tone): Int = when (tone) {
        Tone.NEUTRAL -> colors.labelsTertiary
        Tone.BRAND -> colors.accentsBrand
        Tone.POSITIVE -> colors.accentsGreen
        Tone.WARNING -> colors.accentsYellow
        Tone.CRITICAL -> colors.accentsRed
    }

    fun text(value: CharSequence, style: TakuTextStyle, color: Int = colors.labelsPrimary): TextView =
        TextView(context).apply {
            text = value
            TakuTheme.text(this, style, color)
        }

    fun button(
        label: CharSequence,
        hierarchy: TakuButtonHierarchy,
        size: TakuButtonSize = TakuButtonSize.COMPACT,
        icon: TakuIcon? = null,
    ): TakuButton = TakuButton(context).apply {
        text = label
        this.hierarchy = hierarchy
        this.size = size
        this.icon = icon
    }

    /** A filter or choice chip: the selected one is a Primary button, the others Secondary. */
    fun chip(label: CharSequence, selected: Boolean): TakuButton =
        button(label, if (selected) TakuButtonHierarchy.PRIMARY else TakuButtonHierarchy.SECONDARY).apply {
            isSelected = selected
        }

    fun group(title: CharSequence? = null): TakuListGroup = TakuListGroup(context).apply { setTitle(title) }

    /** A group's section title with a trailing action, for groups whose header holds a button. */
    fun groupHeader(title: CharSequence, action: View?): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, 0, 0, dp(TakuSpace.STANDARD))
        addView(text(title, TakuText.LABEL_16).apply {
            isAccessibilityHeading = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (action != null) addView(action)
    }

    /** A custom row inside a [TakuListGroup]: the list row's vertical padding, any content. */
    fun row(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val vertical = dp(TakuSpace.REGULAR)
        setPadding(0, vertical, 0, vertical)
        minimumHeight = dp(TakuSize.BUTTON_COMFORTABLE)
    }

    /**
     * A status tag: a tone dot and a label on the tag fill. App-local: the design system has no
     * tag or badge component (spec/chat-settings.md, "Generic tag / badge component: Not
     * present"); this is the status indicator's dot and caption placed on Fills/Tag Background.
     */
    fun tag(label: CharSequence, tone: Tone): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = TakuShapes.fill(context, colors.fillsTagBackground, TakuRadius.FULL)
        val side = dp(TakuSpace.SMALL)
        val vertical = dp(TakuSpace.TIGHT)
        setPadding(side, vertical, side, vertical)
        val size = dp(TakuSize.STATUS_DOT)
        addView(View(context).apply {
            background = TakuShapes.fill(context, toneColor(tone), TakuRadius.FULL)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(size, size).apply { marginEnd = dp(TakuSpace.COMPACT) })
        addView(text(label, TakuText.LABEL_12, colors.labelsSecondary).apply { isSingleLine = true })
    }

    /**
     * A count with a caption on the control fill (the dashboard and audit summaries). App-local:
     * the design system has no stat or metric tile.
     */
    fun statTile(count: String, label: String, countColor: Int = colors.labelsPrimary): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = TakuShapes.fill(context, colors.fillsControlBackground, TakuRadius.COMPACT_CARDS)
            val pad = dp(TakuSpace.REGULAR)
            setPadding(pad, pad, pad, pad)
            addView(text(count, TakuText.EMPHASIS_24, countColor))
            addView(text(label, TakuText.LABEL_12, colors.labelsSecondary).apply {
                setPadding(0, dp(TakuSpace.TIGHT), 0, 0)
            })
        }

    /** A rounded surface on the tag fill, for content that is not a list of rows. */
    fun card(padDp: Float = TakuSpace.STANDARD): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = TakuShapes.fill(context, colors.fillsTagBackground, TakuRadius.CARDS_AND_MENUS)
        val pad = dp(padDp)
        setPadding(pad, pad, pad, pad)
    }

    /**
     * The opaque surface of the Vault's sheets and confirmation: the design system's dialog fill
     * (popup surface over the control fill) over the primary background, since these windows have
     * no frosted backdrop behind them.
     */
    fun overlaySurface(): Int =
        TakuColor.over(colors.overlaysPopupSurface, TakuColor.over(colors.fillsControlBackground, colors.backgroundsPrimary))

    fun policyLabel(mode: String): String = when (mode) {
        VaultPolicyMode.NEVER_AGENT -> context.getString(R.string.vault_policy_never)
        VaultPolicyMode.CONFIRM_ALWAYS -> context.getString(R.string.vault_policy_confirm_always)
        VaultPolicyMode.CONFIRM_PER_ORIGIN -> context.getString(R.string.vault_policy_confirm_origin)
        VaultPolicyMode.AUTO_FOR_BOUND_ORIGIN -> context.getString(R.string.vault_policy_auto)
        else -> mode
    }

    fun policyDescription(mode: String): String = when (mode) {
        VaultPolicyMode.NEVER_AGENT -> context.getString(R.string.vault_policy_never_desc)
        VaultPolicyMode.CONFIRM_ALWAYS -> context.getString(R.string.vault_policy_confirm_always_desc)
        VaultPolicyMode.CONFIRM_PER_ORIGIN -> context.getString(R.string.vault_policy_confirm_origin_desc)
        VaultPolicyMode.AUTO_FOR_BOUND_ORIGIN -> context.getString(R.string.vault_policy_auto_desc)
        else -> ""
    }

    fun policyTone(mode: String): Tone = when (mode) {
        VaultPolicyMode.CONFIRM_ALWAYS -> Tone.BRAND
        VaultPolicyMode.CONFIRM_PER_ORIGIN -> Tone.WARNING
        VaultPolicyMode.AUTO_FOR_BOUND_ORIGIN -> Tone.POSITIVE
        else -> Tone.NEUTRAL
    }

    fun policyTag(mode: String): LinearLayout = tag(policyLabel(mode), policyTone(mode))

    fun kindBadge(kind: String): String = when (kind) {
        VaultKind.LOGIN -> "KEY"
        VaultKind.CARD -> "CARD"
        VaultKind.TOTP -> "2FA"
        VaultKind.API_KEY -> "API"
        VaultKind.IDENTITY -> "ID"
        VaultKind.EPHEMERAL_OTP -> "OTP"
        else -> "SEC"
    }
}
