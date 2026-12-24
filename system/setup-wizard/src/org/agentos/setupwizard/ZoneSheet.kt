// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.icu.text.TimeZoneNames
import android.icu.util.TimeZone as IcuTimeZone
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import org.agentos.design.TakuBottomSheet
import org.agentos.design.TakuIcon
import org.agentos.design.TakuIcons
import org.agentos.design.TakuRadius
import org.agentos.design.TakuText
import org.agentos.design.TakuTheme
import java.util.TimeZone

private fun canonicalZone(id: String): String = IcuTimeZone.getCanonicalID(id) ?: id

// The design uses San Francisco to represent the Pacific zone. Its IANA ID stays unchanged.
internal fun WizardUi.zoneCity(id: String): String {
    val key = canonicalZone(id)
    if (key == "America/Los_Angeles") return text(R.string.setup_san_francisco)
    return TimeZoneNames.getInstance(context.resources.configuration.locales[0]).getExemplarLocationName(key)
        ?: id.replace('_', ' ')
}

/** The first viewport holds the seven cities from 05.2. The full system list scrolls below. */
internal fun WizardUi.showZoneSheet(select: (String) -> Unit) {
    val current = TimeZone.getDefault().id
    val zones = setupTimeZones(current, TimeZone.getAvailableIDs(), ::canonicalZone)
    val currentKey = canonicalZone(current)
    val checkedIndex = zones.indexOfFirst { canonicalZone(it) == currentKey }
    val sheet = TakuBottomSheet(dialogContext, flatSelection = true)
    val list = ListView(dialogContext).apply {
        background = GradientDrawable().apply {
            setColor(this@showZoneSheet.colors.fillsTagBackground)
            cornerRadius = TakuTheme.dp(context, TakuRadius.CARDS_AND_MENUS)
        }
        clipToOutline = true
        isVerticalScrollBarEnabled = false
        divider = InsetDrawable(ColorDrawable(colors.separatorsDefault), dp(12), 0, dp(12), 0)
        dividerHeight = dp(1)
        choiceMode = ListView.CHOICE_MODE_SINGLE
        adapter = object : BaseAdapter() {
            override fun getCount() = zones.size
            override fun getItem(position: Int) = zones[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = convertView as? ZoneRow ?: ZoneRow(parent.context, this@showZoneSheet)
                val id = getItem(position)
                row.bind(zoneCity(id), zoneOffsetLabel(TimeZone.getTimeZone(id), System.currentTimeMillis()),
                    position == checkedIndex)
                return row
            }
        }
        setItemChecked(checkedIndex, true)
        if (checkedIndex >= commonTimeZones.size) setSelection(checkedIndex)
        setOnItemClickListener { _, _, position, _ ->
            if (!active || !sheet.isShowing) return@setOnItemClickListener
            sheet.dismiss()
            if (position != checkedIndex) select(zones[position])
        }
    }
    sheet.setContent(text(R.string.setup_zone), list, text(R.string.setup_cancel))
    // Let only the list shrink on short screens so the title and Cancel remain visible.
    (list.layoutParams as LinearLayout.LayoutParams).apply {
        height = dp(56) * commonTimeZones.size + list.dividerHeight * (commonTimeZones.size - 1)
        weight = 1f
    }
    dialog(sheet)
}

private class ZoneRow(context: Context, ui: WizardUi) : LinearLayout(context) {
    private val city = TextView(context)
    private val offset = TextView(context)
    private val check = ImageView(context)

    init {
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        minimumHeight = ui.dp(56)
        setPaddingRelative(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8))
        val labels = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            // Long localized labels and accessibility sizes may need two lines.
            val config = resources.configuration
            if (config.fontScale > 1.3f || config.screenWidthDp < 360) {
                orientation = VERTICAL
                addView(city, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            } else {
                addView(city, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = ui.dp(8) })
            }
            addView(offset, LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        }
        addView(labels, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        TakuIcons.apply(check, TakuIcon.CHECK, ui.colors.iconsPrimary, 24f)
        check.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(check, LayoutParams(ui.dp(24), ui.dp(24)).apply { marginStart = ui.dp(12) })
    }

    fun bind(name: String, gmt: String, checked: Boolean) {
        city.text = name
        TakuTheme.text(city, TakuText.BODY_16_24, TakuTheme.colors(context).labelsPrimary)
        offset.text = gmt
        TakuTheme.text(offset, TakuText.BODY_16_24, context.getColor(R.color.setup_picker_secondary))
        check.visibility = if (checked) VISIBLE else INVISIBLE
        contentDescription = "$name, $gmt"
    }
}
