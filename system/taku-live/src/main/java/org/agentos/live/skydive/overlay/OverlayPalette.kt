package org.agentos.live.skydive.overlay

/**
 * Screen marks in the Taku OS palette (taku-home `design/Tokens.kt`). The overlay runs in an
 * accessibility window outside Compose, so the values are repeated here as ARGB ints.
 * Pure Kotlin so the color choices are testable on the JVM.
 */
internal object OverlayPalette {
    // Main/Brand and Brand/200: the default accent for marks, pins and touch feedback.
    const val BRAND = 0xFFFF5A1F.toInt()
    const val BRAND_200 = 0xFFFF713E.toInt()

    // Main/Foreground, Main/Surface/Default, Main/Surface/Secondary, dark canvas.
    const val FOREGROUND = 0xFF1B1B1B.toInt()
    const val SURFACE = 0xFFFFFFFF.toInt()
    const val SURFACE_SECONDARY = 0xFFF1F1F3.toInt()
    const val DARK_CANVAS = 0xFF1A1A1C.toInt()

    // Semantic accents.
    const val GREEN = 0xFF64CE74.toInt()
    const val DESTRUCTIVE = 0xFFCF343E.toInt()
    private const val DESTRUCTIVE_DARK = 0xFFFF7A82.toInt()
    private const val INDIGO = 0xFF4766FF.toInt()
    private const val SKY = 0xFF82D5FF.toInt()
    private const val AMBER = 0xFFFFC23D.toInt()
    private const val VIOLET = 0xFF8B6CFF.toInt()

    // Content/600 (black at 48%) composited over Main/Surface/Default.
    private const val CONTENT_600 = 0xFF858585.toInt()

    /** Touch feedback: one brand accent for every gesture, with a white rim. */
    const val FEEDBACK_RING = BRAND
    const val FEEDBACK_DOT = BRAND
    const val FEEDBACK_RIM = SURFACE

    /** The dark ink capsule: Main/Foreground at 94%, a faint white highlight, a soft shadow. */
    const val INK_CAPSULE = 0xF01B1B1B.toInt()
    const val INK_CAPSULE_HIGHLIGHT = 0x24FFFFFF
    const val INK_CAPSULE_TEXT = SURFACE

    /** The light ink card: Main/Surface/Default with a Content/100 hairline. */
    const val INK_CARD = SURFACE
    const val INK_CARD_HAIRLINE = 0x0F000000
    const val INK_CARD_TEXT = FOREGROUND

    /** Names the model may send. Older names map to the nearest Taku color. */
    val INK_PALETTE: Map<String, Int> =
        mapOf(
            "primary" to BRAND,
            "brand" to BRAND,
            "orange" to BRAND_200,
            "green" to GREEN,
            "red" to DESTRUCTIVE,
            "pink" to DESTRUCTIVE_DARK,
            "magenta" to DESTRUCTIVE_DARK,
            "blue" to INDIGO,
            "cyan" to SKY,
            "yellow" to AMBER,
            "purple" to VIOLET,
            "white" to SURFACE,
            "black" to FOREGROUND,
            "gray" to CONTENT_600,
            "grey" to CONTENT_600,
        )

    private val HEX = Regex("#[0-9a-f]{6}([0-9a-f]{2})?")

    /** A named color, `#rrggbb`, or `#rrggbbaa` (alpha ignored); anything else is the brand accent. */
    fun ink(name: String?): Int {
        val value = name?.trim()?.lowercase() ?: return BRAND
        INK_PALETTE[value]?.let { return it }
        if (!value.matches(HEX)) return BRAND
        return (0xFF000000 or value.substring(1, 7).toLong(16)).toInt()
    }

    /** Which card a label sits on: a dark accent would vanish on the dark capsule. */
    enum class Card { CAPSULE, LIGHT }

    fun card(accent: Int): Card = if (luminance(accent) < 0.18) Card.LIGHT else Card.CAPSULE

    /** WCAG relative luminance, so the choice matches what a reader sees. */
    fun luminance(color: Int): Double {
        fun channel(shift: Int): Double {
            val c = ((color shr shift) and 0xFF) / 255.0
            return if (c <= 0.03928) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
    }

    fun withAlpha(color: Int, alpha: Int): Int = (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)
}
