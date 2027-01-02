package org.agentos.memory

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.text.format.DateFormat
import android.util.LruCache
import android.view.Gravity
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.io.IOException
import java.util.concurrent.Executors
import org.agentos.design.TakuButton
import org.agentos.design.TakuButtonHierarchy
import org.agentos.design.TakuButtonSize
import org.agentos.design.TakuIcon
import org.agentos.design.TakuRadius
import org.agentos.design.TakuShapes
import org.agentos.design.TakuSpace
import org.agentos.design.TakuText
import org.agentos.design.TakuTheme

private const val META_ICON = 14f
private const val DIGEST_ICON = 16f
private const val THUMBNAIL = 64f

private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

private fun LinearLayout.styleAsCard() {
    val side = TakuTheme.dpInt(context, TakuSpace.STANDARD)
    val edge = TakuTheme.dpInt(context, TakuSpace.REGULAR)
    orientation = LinearLayout.VERTICAL
    setPadding(side, edge, side, edge)
    background = TakuShapes.fill(context, TakuTheme.colors(context).backgroundsPrimary, TakuRadius.CARDS_AND_MENUS)
}

/** Today's count and its newest titles, taken from the records themselves. */
internal class DigestCard(private val a: MemoryActivity) : LinearLayout(a) {
    private val colors = TakuTheme.colors(a)
    private val total = TextView(a)
    private val lines = LinearLayout(a).apply { orientation = VERTICAL }

    init {
        styleAsCard()
        val head = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(a.icon(TakuIcon.AI, colors.accentsBrand, DIGEST_ICON))
        head.addView(a.label(R.string.today_digest, TakuText.LABEL_14, colors.labelsSolid),
            LayoutParams(WRAP, WRAP).apply { marginStart = dp(TakuSpace.COMPACT) })
        head.addView(total, LayoutParams(WRAP, WRAP).apply { marginStart = dp(TakuSpace.COMPACT) })
        addView(head)
        addView(lines, LayoutParams(MATCH, WRAP).apply { topMargin = dp(TakuSpace.SMALL) })
    }

    fun show(today: List<Moment>) {
        total.show(if (today.isEmpty()) "" else "· " + quantity(R.plurals.digest_total, today.size),
            TakuText.LABEL_14, colors.labelsTertiary, 1)
        val byKind = today.groupBy { it.kind }
        val summary = buildList {
            byKind[MomentKind.SAVED]?.let { add(a.s(R.string.digest_saved, titles(it))) }
            byKind[MomentKind.NOTE]?.let { add(a.s(R.string.digest_noted, titles(it))) }
            byKind[MomentKind.SEEN]?.let { add(a.s(R.string.digest_seen, titles(it))) }
            byKind[MomentKind.CHAT]?.let { add(quantity(R.plurals.digest_chats, it.size)) }
            if (isEmpty()) add(a.s(R.string.digest_empty))
        }
        lines.removeAllViews()
        for (line in summary) {
            lines.addView(TextView(a).apply { show(line, TakuText.BODY_16_24, colors.labelsSecondary, 2) })
        }
    }

    private fun titles(moments: List<Moment>): String {
        val named = moments.take(NAMED).joinToString(a.s(R.string.digest_separator)) { a.s(R.string.digest_title, MemoryContent.clip(it.title, TITLE_LENGTH)) }
        return if (moments.size <= NAMED) named else a.s(R.string.digest_more, named, moments.size, moments.size - NAMED)
    }

    private fun quantity(id: Int, count: Int) = resources.getQuantityString(id, count, count)

    private fun dp(value: Float) = TakuTheme.dpInt(a, value)

    private companion object {
        const val NAMED = 2
        const val TITLE_LENGTH = 24
    }
}

/** One record: what it is and where it came from, its title and summary, and the saved image. */
internal class MomentCard(private val a: MemoryActivity, private val thumbnails: Thumbnails) : LinearLayout(a) {
    private val colors = TakuTheme.colors(a)
    private val kindIcon = a.icon(TakuIcon.SAVED_LINE, colors.iconsSecondary, META_ICON)
    private val kind = TextView(a)
    private val origin = TextView(a)
    private val title = TextView(a)
    private val summary = TextView(a)
    private val thumbnail = ImageView(a)
    private val card = PressableRow(a)

    init {
        orientation = VERTICAL
        card.styleAsCard()
        addView(card, LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(TakuSpace.REGULAR) })

        val meta = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL }
        meta.addView(kindIcon)
        meta.addView(kind, LayoutParams(0, WRAP, 1f).apply { marginStart = dp(TakuSpace.COMPACT) })
        meta.addView(origin, LayoutParams(WRAP, WRAP).apply { marginStart = dp(TakuSpace.SMALL) })
        card.addView(meta)

        val texts = LinearLayout(a).apply { orientation = VERTICAL }
        texts.addView(title)
        texts.addView(summary, LayoutParams(MATCH, WRAP).apply { topMargin = dp(TakuSpace.TIGHT) })
        val body = LinearLayout(a)
        body.addView(texts, LayoutParams(0, WRAP, 1f))
        thumbnail.scaleType = ImageView.ScaleType.CENTER_CROP
        thumbnail.clipToOutline = true
        thumbnail.outlineProvider = ViewOutlineProvider.BACKGROUND
        thumbnail.background = TakuShapes.fill(a, colors.fillsTagBackground, TakuRadius.COMPACT_CARDS)
        thumbnail.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        body.addView(thumbnail, LayoutParams(dp(THUMBNAIL), dp(THUMBNAIL)).apply { marginStart = dp(TakuSpace.REGULAR) })
        card.addView(body, LayoutParams(MATCH, WRAP).apply { topMargin = dp(TakuSpace.SMALL) })
    }

    fun show(moment: Moment) {
        val (icon, label) = when (moment.kind) {
            MomentKind.SAVED -> TakuIcon.SAVED_LINE to R.string.tab_saved
            MomentKind.NOTE -> TakuIcon.EDIT to R.string.timeline_notes
            MomentKind.SEEN -> TakuIcon.EYE_ON to R.string.timeline_seen
            MomentKind.CHAT -> TakuIcon.NEW_CHAT to R.string.timeline_chats
        }
        kindIcon.show(icon, colors.iconsSecondary)
        kind.show(a.s(label), TakuText.LABEL_12, colors.labelsSecondary, 1)
        val time = DateFormat.getTimeFormat(a).format(moment.at)
        origin.show(if (moment.origin.isBlank()) time else moment.origin + " · " + time,
            TakuText.BODY_12, colors.labelsTertiary, 1)
        title.show(moment.title, TakuText.LABEL_16, colors.labelsSolid, 2)
        summary.show(MemoryContent.clean(moment.summary.replace('\n', ' ')), TakuText.BODY_14, colors.labelsTertiary, 2)
        summary.visibility = if (moment.summary.isBlank()) GONE else VISIBLE
        thumbnail.visibility = if (moment.image == null) GONE else VISIBLE
        thumbnails.show(thumbnail, moment.image, dp(THUMBNAIL))
        card.setOnClickListener { a.openMoment(moment) }
    }

    private fun dp(value: Float) = TakuTheme.dpInt(a, value)
}

/** A line in place of cards: nothing here yet, or why the saved library is missing. */
internal class NoticeRow(context: Context) : LinearLayout(context) {
    private val text = TextView(context)
    private val retry = TakuButton(context).apply {
        size = TakuButtonSize.COMPACT
        hierarchy = TakuButtonHierarchy.SECONDARY
        setText(R.string.transfer_retry)
    }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        val edge = TakuTheme.dpInt(context, TakuSpace.LARGE)
        setPadding(edge, edge, edge, edge)
        text.gravity = Gravity.CENTER
        addView(text)
        addView(retry, LayoutParams(WRAP, WRAP).apply { topMargin = TakuTheme.dpInt(context, TakuSpace.REGULAR) })
    }

    fun show(message: Int, onRetry: (() -> Unit)?) {
        text.show(context.getString(message), TakuText.BODY_14, TakuTheme.colors(context).labelsTertiary, Int.MAX_VALUE)
        retry.visibility = if (onRetry == null) GONE else VISIBLE
        retry.setOnClickListener { onRetry?.invoke() }
    }
}

/** Saved images scaled to the card, decoded off the page's reader thread. */
internal class Thumbnails(private val a: MemoryActivity) {
    private val decoder = Executors.newSingleThreadExecutor()
    private val cache = LruCache<Uri, Bitmap>(CACHED)

    fun show(view: ImageView, image: Uri?, extent: Int) {
        view.tag = image
        val cached = image?.let(cache::get)
        view.setImageBitmap(cached)
        if (image == null || cached != null) return
        decoder.execute {
            val bitmap = try {
                decode(image, extent)
            } catch (missing: IOException) {
                return@execute // The card keeps its placeholder.
            }
            a.main.post {
                cache.put(image, bitmap)
                if (view.tag == image) view.setImageBitmap(bitmap)
            }
        }
    }

    fun close() {
        decoder.shutdownNow()
    }

    private fun decode(image: Uri, extent: Int) =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(a.contentResolver, image)) { decoder, info, _ ->
            val scale = extent.toFloat() / minOf(info.size.width, info.size.height)
            if (scale < 1f) {
                decoder.setTargetSize(maxOf(1, Math.round(info.size.width * scale)), maxOf(1, Math.round(info.size.height * scale)))
            }
        }

    private companion object {
        const val CACHED = 64
    }
}
