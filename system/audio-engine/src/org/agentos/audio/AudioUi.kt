// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.LayerDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import org.agentos.design.TakuBottomSheet
import org.agentos.design.TakuButton
import org.agentos.design.TakuButtonHierarchy
import org.agentos.design.TakuColors
import org.agentos.design.TakuDialog
import org.agentos.design.TakuHeader
import org.agentos.design.TakuIcon
import org.agentos.design.TakuIcons
import org.agentos.design.TakuListGroup
import org.agentos.design.TakuListRow
import org.agentos.design.TakuListRowType
import org.agentos.design.TakuPopupMenu
import org.agentos.design.TakuRadius
import org.agentos.design.TakuShapes
import org.agentos.design.TakuSize
import org.agentos.design.TakuSpace
import org.agentos.design.TakuText
import org.agentos.design.TakuTextStyle
import org.agentos.design.TakuTheme
import org.agentos.design.TakuToggle
import org.agentos.design.TakuViews

/**
 * Taku Audio's pages on the shared design system (system/design-system): a [TakuHeader] page, settings
 * sections as [TakuListGroup]s of [TakuListRow]s, [TakuButton]s, and [TakuDialog]/[TakuBottomSheet] for
 * prompts and pickers. What the library has no component for (free status text inside a group, the
 * Spinner pickers, the masked key field, check boxes) is styled here with its tokens.
 */
internal class AudioUi(private val activity: Activity) {
    val colors: TakuColors get() = TakuTheme.colors(activity)

    fun dp(value: Float) = TakuTheme.dpInt(activity, value)
    fun id(name: String) = activity.resources.getIdentifier(name, "id", activity.packageName)
    fun s(name: String): String = activity.getString(activity.resources.getIdentifier(name, "string", activity.packageName))
    fun s(name: String, vararg args: Any): String = activity.getString(
        activity.resources.getIdentifier(name, "string", activity.packageName), *args
    )
    fun col() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

    /** Text in a library style; it keeps the style when the text changes (see [StyledText]). */
    fun text(value: String, style: TakuTextStyle = TakuText.BODY_14, color: Int = colors.labelsSecondary): TextView =
        StyledText(activity, style).apply {
            text = value
            setTextColor(color)
        }

    /** Supporting copy under a group's rows: the list rows' note style. */
    fun caption(value: String) = text(value, TakuText.CAPTION_12_COMPACT, colors.labelsSecondary)

    fun add(parent: LinearLayout, child: View, top: Float = 0f, bottom: Float = 0f) {
        parent.addView(child, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(top)
            bottomMargin = dp(bottom)
        })
    }

    /** A titled settings section (Figma Settings Group): rows go in with [TakuListGroup.addRow]. */
    fun section(parent: LinearLayout, title: String): TakuListGroup = TakuListGroup(activity).apply {
        setTitle(title)
        add(parent, this, 0f, TakuSpace.SECTION)
    }

    /**
     * A row of free text inside a group: status lines and notes that change color (failures) or hide.
     * TakuListRow fixes its label color, so this column uses the rows' padding with the library's text styles.
     */
    fun block(group: TakuListGroup): LinearLayout = col().apply {
        val vertical = dp(TakuSpace.STANDARD)
        setPadding(0, vertical, 0, vertical)
        minimumHeight = dp(TakuSize.LIST_ROW_MIN_HEIGHT)
        gravity = Gravity.CENTER_VERTICAL
        group.addRow(this)
    }

    /** A label above the choice rows that follow it in the same group. */
    fun label(group: TakuListGroup, value: String) {
        group.addRow(caption(value).apply { setPadding(0, dp(TakuSpace.STANDARD), 0, dp(TakuSpace.SMALL)) })
    }

    private fun row(group: TakuListGroup, rowType: TakuListRowType, label: String, id: String?, onClick: () -> Unit) =
        TakuListRow(activity).apply {
            if (id != null) this.id = id(id)
            type = rowType
            text = label
            setOnClickListener { onClick() }
            group.addRow(this)
        }

    /** An action row; [destructive] gives it the destructive label (removing a key). */
    fun action(group: TakuListGroup, label: String, id: String? = null, destructive: Boolean = false, onClick: () -> Unit): TakuListRow =
        row(group, if (destructive) TakuListRowType.DESTRUCTIVE else TakuListRowType.ACTION, label, id, onClick)

    /** A row that opens a page or picker; [external] for system settings outside the app. */
    fun navigation(group: TakuListGroup, title: String, summary: String, id: String? = null, external: Boolean = false, onClick: () -> Unit): TakuListRow =
        row(group, if (external) TakuListRowType.EXTERNAL else TakuListRowType.NAV, title, id, onClick).apply {
            setNote(summary)
        }

    /** One option of a one-of-N choice: a select row with a check when selected. */
    fun choice(group: TakuListGroup, label: String, id: String, onClick: () -> Unit): TakuListRow =
        row(group, TakuListRowType.SELECT, label, id, onClick)

    fun select(row: TakuListRow, selected: Boolean) {
        row.isSelected = selected
        row.checked = selected
    }

    /** A toggle row; the whole row takes the tap and [onChanged] hears every change of its switch. */
    fun toggle(group: TakuListGroup, title: String, summary: String, name: String, onChanged: (Boolean) -> Unit): TakuListRow =
        TakuListRow(activity).apply {
            id = id(name)
            type = TakuListRowType.TOGGLE
            text = title
            setNote(summary)
            toggle.onCheckedChangeListener = TakuToggle.OnCheckedChangeListener { _, checked -> onChanged(checked) }
            group.addRow(this)
        }

    /** A full-width button outside a group's rows (session controls, reset). */
    fun button(parent: LinearLayout, label: String, hierarchy: TakuButtonHierarchy, id: String? = null, onClick: () -> Unit): TakuButton =
        TakuButton(activity).apply {
            if (id != null) this.id = id(id)
            this.hierarchy = hierarchy
            text = label
            setOnClickListener { onClick() }
            add(parent, this, 0f, TakuSpace.SMALL)
        }

    /** Check boxes keep their platform control (the library has none), in the token colors and type. */
    fun tint(control: CompoundButton) {
        val c = colors
        TakuTheme.text(control, TakuText.BODY_16_24)
        control.setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_enabled), intArrayOf()), intArrayOf(c.labelsPrimary, c.labelsPlaceholder)))
        control.buttonTintList = ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(c.iconsPlaceholder, c.accentsBrand, c.iconsTertiary)
        )
        control.minHeight = dp(TakuSize.TOUCH_TARGET)
    }

    /**
     * The key prompt: a [TakuDialog] holding a masked field. TakuTextField's secure mode adds a button that
     * reveals the key; this prompt never shows a typed key, so the field is a masked EditText drawn like it.
     */
    fun keyDialog(
        title: String,
        privacy: String,
        hint: String,
        required: String,
        cancel: String,
        save: String,
        inputId: String,
        onDismiss: () -> Unit,
        onSave: (String) -> Unit
    ): Dialog {
        val c = colors
        val input = EditText(activity).apply {
            id = id(inputId)
            this.hint = hint
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            isSaveEnabled = false
            setSaveFromParentEnabled(false)
            TakuTheme.text(this, TakuText.BODY_16_24, c.labelsPrimary)
            setHintTextColor(c.labelsPlaceholder)
            background = TakuShapes.fill(activity, c.fillsControlBackground, TakuRadius.FULL)
            val side = dp(TakuSpace.STANDARD)
            setPadding(side, 0, side, 0)
            minHeight = dp(TakuSize.FIELD_HEIGHT)
        }
        val error = caption("").apply {
            setTextColor(c.labelsDestructive)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        val body = col().apply {
            addView(input, LinearLayout.LayoutParams(-1, dp(TakuSize.FIELD_HEIGHT)))
            add(this, error, TakuSpace.SMALL)
        }
        val dialog = TakuDialog(activity)
        dialog.setContent(title, privacy, cancel, save, Runnable {
            if (input.text.isBlank()) {
                error.text = required
                error.visibility = View.VISIBLE
                return@Runnable
            }
            val value = input.text.toString()
            input.text.clear()
            dialog.dismiss()
            onSave(value)
        }, body = body)
        dialog.confirmButton.id = android.R.id.button1
        dialog.cancelButton.id = android.R.id.button2
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener { input.text.clear(); onDismiss() }
        dialog.show()
        return dialog
    }

    /** A confirmation over the scrim; the confirm button keeps the platform positive-button ID. */
    fun confirm(title: String, message: String, cancel: String, confirm: String, onConfirm: () -> Unit) {
        val dialog = TakuDialog(activity)
        dialog.setContent(title, message, cancel, confirm, Runnable { dialog.dismiss(); onConfirm() }, destructive = true)
        dialog.confirmButton.id = android.R.id.button1
        dialog.cancelButton.id = android.R.id.button2
        dialog.show()
    }

    /** A selection sheet: one select row per label, [selected] checked; choosing one closes it. */
    fun choose(title: String, labels: List<String>, selected: Int, cancel: String, onSelect: (Int) -> Unit) {
        val sheet = TakuBottomSheet(activity)
        val group = TakuListGroup(activity)
        labels.forEachIndexed { index, label ->
            group.addRow(TakuListRow(activity).apply {
                type = TakuListRowType.SELECT
                setLabel(label)
                checked = index == selected
                setOnClickListener { sheet.dismiss(); onSelect(index) }
            })
        }
        sheet.setContent(title, ScrollView(activity).apply { isVerticalScrollBarEnabled = false; addView(group) }, cancel)
        sheet.show()
    }

    /** Spinners stay platform pickers (no library dropdown) in a field-shaped pill with the chevron glyph. */
    fun spinner(): Spinner = TokenSpinner(activity).apply {
        val c = colors
        val chevron = TakuIcons.drawable(activity, TakuIcon.CHEVRON_DOWN, c.iconsSecondary, TakuSize.LIST_ROW_NAV_ICON)
        val fill = TakuShapes.fill(activity, c.fillsControlBackground, TakuRadius.FULL)
        background = if (chevron == null) fill else LayerDrawable(arrayOf(fill, chevron)).apply {
            setLayerWidth(1, dp(TakuSize.LIST_ROW_NAV_ICON))
            setLayerHeight(1, dp(TakuSize.LIST_ROW_NAV_ICON))
            setLayerGravity(1, Gravity.END or Gravity.CENTER_VERTICAL)
            setLayerInsetRelative(1, 0, 0, dp(TakuSpace.STANDARD), 0)
        }
        setPadding(0, 0, dp(TakuSpace.STANDARD + TakuSize.LIST_ROW_NAV_ICON + TakuSpace.SMALL), 0)
        minimumHeight = dp(TakuSize.FIELD_HEIGHT)
        // The dropdown is its own window, where glass cannot frost: the opaque popup surface.
        setPopupBackgroundDrawable(TakuShapes.fill(activity, TakuPopupMenu.opaqueSurface(c), TakuRadius.CARDS_AND_MENUS))
    }

    fun adapter(values: List<String>) = object : ArrayAdapter<String>(activity, android.R.layout.simple_spinner_dropdown_item, values) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View = (super.getView(position, convertView, parent) as TextView).apply {
            TakuTheme.text(this, TakuText.BODY_16_24, colors.labelsPrimary)
            setPadding(dp(TakuSpace.STANDARD), dp(TakuSpace.REGULAR), dp(TakuSpace.STANDARD), dp(TakuSpace.REGULAR))
        }
        override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View = (super.getDropDownView(position, convertView, parent) as TextView).apply {
            TakuTheme.text(this, TakuText.BODY_16_24, colors.labelsPrimary)
            setPadding(dp(TakuSpace.STANDARD), dp(TakuSpace.REGULAR), dp(TakuSpace.STANDARD), dp(TakuSpace.REGULAR))
            minHeight = dp(TakuSize.MENU_ITEM_MIN_HEIGHT)
        }
    }

    fun page(title: String, subtitle: String, name: String, back: Boolean = false): LinearLayout {
        val c = colors
        val root = col().apply {
            setBackgroundColor(c.backgroundsPrimary)
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        val header = TakuHeader(activity).apply {
            setTitle(title)
            if (back) setAction(false, TakuIcon.ARROW_LEFT, s("audio_ui_back")) { activity.finish() }
        }
        // The Taku mark is app artwork with no library glyph; it sits in the header's empty trailing slot.
        val bar = FrameLayout(activity).apply {
            addView(header, FrameLayout.LayoutParams(-1, -2))
            addView(ImageView(activity).apply {
                contentDescription = "Taku Logo"
                setImageResource(activity.resources.getIdentifier("taku_brand_mark", "drawable", activity.packageName))
            }, FrameLayout.LayoutParams(dp(TakuSize.ICON), dp(TakuSize.ICON), Gravity.END or Gravity.CENTER_VERTICAL).apply {
                marginEnd = dp(TakuSpace.STANDARD + (TakuSize.HEADER_CONTROL - TakuSize.ICON) / 2)
            })
        }
        root.addView(bar, LinearLayout.LayoutParams(-1, -2))
        val side = dp(TakuSpace.STANDARD)
        if (subtitle.isNotEmpty()) add(root, text(subtitle).apply { setPadding(side, 0, side, 0) }, 0f, TakuSpace.SMALL)
        val body = col().apply { id = id(name); setPadding(side, dp(TakuSpace.REGULAR), side, dp(TakuSpace.SECTION)) }
        root.addView(ScrollView(activity).apply {
            isFillViewport = true
            clipToPadding = false
            isVerticalScrollBarEnabled = false
            addView(body)
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        activity.setContentView(root)
        activity.window.setBackgroundDrawable(ColorDrawable(c.backgroundsPrimary))
        activity.window.statusBarColor = c.backgroundsPrimary
        activity.window.navigationBarColor = c.backgroundsPrimary
        val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        activity.window.decorView.windowInsetsController?.setSystemBarsAppearance(if (TakuTheme.isDark(activity)) 0 else light, light)
        return body
    }
}

/** A row's label; kept on the row so callers can read it back, as they did from the TextView actions. */
internal var TakuListRow.text: CharSequence
    get() = tag as? CharSequence ?: ""
    set(value) {
        tag = value
        setLabel(value)
    }

/**
 * A TextView that re-applies its library text style whenever its text changes, so status text that turns
 * Chinese after a refresh picks the bundled Noto Sans SC as the library components do.
 */
internal class StyledText(context: Context, style: TakuTextStyle) : TextView(context) {
    // Null while TextView's constructor sets its initial text.
    private val style: TakuTextStyle? = style

    init { TakuTheme.text(this, style) }

    override fun setText(text: CharSequence?, type: BufferType?) {
        super.setText(text, type)
        style?.let { TakuTheme.text(this, it) }
    }
}

/** A spinner with the library's pressed and disabled feedback (whole-control opacity). */
private class TokenSpinner(context: Context) : Spinner(context) {
    override fun setEnabled(enabled: Boolean) { super.setEnabled(enabled); TakuViews.stateAlpha(this) }
    override fun drawableStateChanged() { super.drawableStateChanged(); TakuViews.stateAlpha(this) }
}
