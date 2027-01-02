package org.agentos.memory

import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.InsetDrawable
import android.os.Bundle
import android.os.Parcelable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import org.agentos.design.TakuButton
import org.agentos.design.TakuButtonHierarchy
import org.agentos.design.TakuButtonSize
import org.agentos.design.TakuDivider
import org.agentos.design.TakuFloatingControl
import org.agentos.design.TakuFloatingSize
import org.agentos.design.TakuHeader
import org.agentos.design.TakuIcon
import org.agentos.design.TakuIcons
import org.agentos.design.TakuRadius
import org.agentos.design.TakuShapes
import org.agentos.design.TakuSize
import org.agentos.design.TakuSpace
import org.agentos.design.TakuText
import org.agentos.design.TakuTextStyle
import org.agentos.design.TakuTheme
import org.agentos.design.TakuViews

/** The first page: today at a glance, then saves, notes, captures and conversations from both stores by day. */
internal class TimelineHome(private val a: MemoryActivity, saved: Bundle?) {
    private val colors = TakuTheme.colors(a)
    private val reader = TimelineReader(a)
    private val thumbnails = Thumbnails(a)
    private val digest = DigestCard(a)
    private val chips = LinkedHashMap<TimelineFilter, TakuButton>()
    private val rows = Rows()
    private val list = ListView(a)
    private val drawer: DrawerFrame

    private var filter = TimelineFilter.ALL
    private var size = PAGE_SIZE
    private var page: TimelinePage? = null
    private var reading = false
    private var stale = false
    private var restored: Parcelable? = null

    val view: View get() = drawer

    init {
        if (saved != null) {
            filter = TimelineFilter.valueOf(saved.getString(FILTER, filter.name))
            size = saved.getInt(SIZE, size)
            restored = saved.getParcelable(POSITION, Parcelable::class.java)
        }
        val column = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(colors.backgroundsCanvas)
        }
        val header = TakuHeader(a).apply {
            setTitle(a.s(R.string.app_name))
            setAction(false, TakuIcon.BURGER, a.s(R.string.open_menu)) { drawer.open() }
            setAction(true, TakuIcon.SEARCH, a.s(R.string.search)) { a.openSearch() }
        }
        column.addView(header)
        setUpList()
        column.addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val panel = drawerPanel()
        drawer = DrawerFrame(a, column, panel)
        val panelTop = panel.paddingTop
        val panelBottom = panel.paddingBottom
        val listBottom = list.paddingBottom
        drawer.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            column.setPadding(bars.left, bars.top, bars.right, 0)
            list.setPadding(list.paddingLeft, list.paddingTop, list.paddingRight, listBottom + bars.bottom)
            panel.setPadding(panel.paddingLeft, panelTop + bars.top, panel.paddingRight, panelBottom + bars.bottom)
            WindowInsets.CONSUMED
        }
        if (saved?.getBoolean(DRAWER) == true) drawer.open(animate = false)
    }

    fun save(state: Bundle) {
        state.putString(FILTER, filter.name)
        state.putInt(SIZE, size)
        state.putParcelable(POSITION, restored ?: list.onSaveInstanceState())
        state.putBoolean(DRAWER, drawer.isOpen)
    }

    /** Back closes an open drawer first. */
    fun closeDrawer(): Boolean = drawer.isOpen.also { if (it) drawer.close() }

    fun close() = thumbnails.close()

    /** Reads again in place; changes that arrive during a read are picked up by one more read. */
    fun reload() {
        if (reading) {
            stale = true
            return
        }
        reading = true
        val wanted = filter
        val wantedSize = size
        a.io.execute {
            val result = runCatching { reader.read(wanted, wantedSize) }
            a.main.post {
                reading = false
                if (a.isDestroyed) return@post
                if (wanted == filter) result.fold(::show) { a.message(a.s(R.string.read_error)) }
                if (stale) {
                    stale = false
                    reload()
                }
            }
        }
    }

    private fun show(next: TimelinePage) {
        page = next
        digest.show(next.today)
        rows.show(next)
        restored?.let(list::onRestoreInstanceState)
        restored = null
    }

    private fun choose(next: TimelineFilter) {
        if (next == filter) return
        filter = next
        size = PAGE_SIZE
        styleChips()
        reload()
    }

    private fun styleChips() = chips.forEach { (kind, chip) ->
        chip.hierarchy = if (kind == filter) TakuButtonHierarchy.PRIMARY else TakuButtonHierarchy.SECONDARY
        chip.isSelected = kind == filter
    }

    private fun setUpList() {
        val side = dp(TakuSpace.STANDARD)
        list.setPadding(side, dp(TakuSpace.TIGHT), side, dp(TakuSpace.SECTION))
        list.clipToPadding = false
        list.divider = null
        list.selector = ColorDrawable(0)
        list.isVerticalScrollBarEnabled = false
        list.addHeaderView(LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(digest)
            addView(filterBar())
        }, null, false)
        list.adapter = rows
        list.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: AbsListView, state: Int) {}
            override fun onScroll(view: AbsListView, first: Int, visible: Int, total: Int) {
                if (reading || page?.more != true || first + visible < total - PREFETCH_ROWS) return
                size += PAGE_SIZE
                reload()
            }
        })
    }

    private fun filterBar(): View {
        val row = LinearLayout(a)
        for (kind in TimelineFilter.entries) {
            val chip = TakuButton(a).apply {
                size = TakuButtonSize.COMPACT
                text = a.s(kind.label)
                setOnClickListener { choose(kind) }
            }
            chips[kind] = chip
            row.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (row.childCount > 0) marginStart = dp(TakuSpace.SMALL)
            })
        }
        styleChips()
        return HorizontalScrollView(a).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
            setPadding(0, dp(TakuSpace.REGULAR), 0, 0)
        }
    }

    private fun drawerPanel(): LinearLayout {
        val panel = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            // Only the free edge is rounded; the other corners stay outside the screen.
            background = InsetDrawable(TakuShapes.fill(a, colors.backgroundsPrimary, TakuRadius.CARDS_AND_MENUS),
                -dp(TakuRadius.CARDS_AND_MENUS), 0, 0, 0)
            // After the background, whose insets would replace the padding.
            val side = dp(TakuSpace.STANDARD)
            setPadding(side, dp(TakuSpace.REGULAR), side, dp(TakuSpace.STANDARD))
        }
        val head = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(ImageView(a).apply { setImageResource(R.drawable.taku_brand_mark) },
            LinearLayout.LayoutParams(dp(TakuSpace.LARGE), dp(TakuSpace.LARGE)))
        head.addView(a.label(R.string.app_name, TakuText.TITLE_20, colors.labelsSolid),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(TakuSpace.INTERMEDIATE) })
        head.addView(TakuFloatingControl(a).apply {
            size = TakuFloatingSize.SMALL
            icon = TakuIcon.CLOSE
            contentDescription = a.s(R.string.close_menu)
            setOnClickListener { drawer.close() }
        })
        panel.addView(head, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(TakuSize.BUTTON_DEFAULT)))
        panel.addDivider()
        panel.addView(drawerItem(TakuIcon.CLOCK, R.string.timeline, selected = true) { drawer.close() })
        panel.addView(drawerItem(TakuIcon.EYE_ON, R.string.tab_memory) { a.openTab("memory") })
        panel.addView(drawerItem(TakuIcon.SAVED_LINE, R.string.tab_saved) { a.openTab("saved") })
        panel.addView(drawerItem(TakuIcon.AI, R.string.explicit_title) { a.openPage("explicit") })
        panel.addView(drawerItem(TakuIcon.PIN_LINE, R.string.tab_suggestions) { a.openTab("suggestions") })
        panel.addDivider()
        panel.addView(drawerItem(TakuIcon.SETTINGS, R.string.tab_settings) { a.openTab("settings") })
        return panel
    }

    private fun LinearLayout.addDivider() = addView(TakuDivider(a),
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(TakuSpace.SMALL)
            bottomMargin = dp(TakuSpace.SMALL)
        })

    private fun drawerItem(icon: TakuIcon, title: Int, selected: Boolean = false, click: () -> Unit): View =
        PressableRow(a).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(TakuSize.TOUCH_TARGET)
            setPadding(dp(TakuSpace.SMALL), 0, dp(TakuSpace.SMALL), 0)
            if (selected) background = TakuShapes.fill(a, colors.fillsControlBackground, TakuRadius.COMPACT_CARDS)
            isSelected = selected
            addView(a.icon(icon, colors.iconsPrimary, TakuSize.MENU_ITEM_ICON))
            addView(a.label(title, TakuText.BODY_16_24, colors.labelsPrimary),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(TakuSpace.SMALL) })
            setOnClickListener { click() }
        }

    private fun dp(value: Float) = TakuTheme.dpInt(a, value)

    private sealed interface Row
    private class Day(val label: String) : Row
    private class Card(val moment: Moment) : Row
    private class Notice(val text: Int, val retry: Boolean) : Row

    private inner class Rows : BaseAdapter() {
        private var rows = emptyList<Row>()

        fun show(page: TimelinePage) {
            rows = buildList {
                when (page.library) {
                    SavedLibrary.READY -> {}
                    SavedLibrary.MOVING -> add(Notice(R.string.transfer_pending, false))
                    SavedLibrary.KEY_REQUIRED -> add(Notice(R.string.transfer_key_required, true))
                    SavedLibrary.MOVE_FAILED -> add(Notice(R.string.transfer_failed, true))
                    SavedLibrary.UNAVAILABLE -> add(Notice(R.string.saved_unavailable, false))
                }
                var day = ""
                for (moment in page.moments) {
                    val label = a.date(moment.at)
                    if (label != day) add(Day(label))
                    day = label
                    add(Card(moment))
                }
                if (isEmpty()) add(Notice(R.string.timeline_empty, false))
            }
            notifyDataSetChanged()
        }

        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun areAllItemsEnabled() = false
        override fun isEnabled(position: Int) = false
        override fun getViewTypeCount() = 3
        override fun getItemViewType(position: Int) = when (rows[position]) {
            is Day -> 0
            is Card -> 1
            is Notice -> 2
        }

        override fun getView(position: Int, recycled: View?, parent: ViewGroup): View = when (val row = rows[position]) {
            is Day -> (recycled as TextView? ?: dayLabel()).apply { text = row.label; TakuTheme.text(this, TakuText.LABEL_14) }
            is Card -> (recycled as MomentCard? ?: MomentCard(a, thumbnails)).apply { show(row.moment) }
            is Notice -> (recycled as NoticeRow? ?: NoticeRow(a)).apply {
                show(row.text, if (row.retry) ::retryTransfer else null)
            }
        }

        private fun dayLabel() = TextView(a).apply {
            setTextColor(colors.labelsTertiary)
            isAccessibilityHeading = true
            setPadding(dp(TakuSpace.TIGHT), dp(TakuSpace.STANDARD), dp(TakuSpace.TIGHT), dp(TakuSpace.INTERMEDIATE))
        }
    }

    private fun retryTransfer() = a.io.execute {
        reader.retryTransfer()
        a.main.post { if (!a.isDestroyed) reload() }
    }

    private companion object {
        const val PAGE_SIZE = 40
        const val PREFETCH_ROWS = 8
        const val FILTER = "timelineFilter"
        const val SIZE = "timelineSize"
        const val POSITION = "timelinePosition"
        const val DRAWER = "timelineDrawer"
    }
}

/** A tappable row or card with the design system's pressed feedback. */
internal open class PressableRow(context: Context) : LinearLayout(context) {
    override fun drawableStateChanged() {
        super.drawableStateChanged()
        TakuViews.stateAlpha(this)
    }
}

internal fun Context.label(text: Int, style: TakuTextStyle, color: Int) = TextView(this).apply {
    setText(text)
    TakuTheme.text(this, style, color)
}

internal fun Context.icon(icon: TakuIcon, color: Int, size: Float) = ImageView(this).apply {
    val extent = TakuTheme.dpInt(context, size)
    layoutParams = LinearLayout.LayoutParams(extent, extent)
    show(icon, color)
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

/** Fits the glyph to the view; the design system's centered glyph would be cropped below its own 24 dp. */
internal fun ImageView.show(icon: TakuIcon, color: Int) {
    setImageDrawable(TakuIcons.drawable(context, icon, color, TakuSize.ICON))
    scaleType = ImageView.ScaleType.FIT_CENTER
}

/** Sets text and style together: the design system picks the face from the text. */
internal fun TextView.show(value: CharSequence, style: TakuTextStyle, color: Int, lines: Int) {
    text = value
    TakuTheme.text(this, style, color)
    maxLines = lines
    ellipsize = TextUtils.TruncateAt.END
}
