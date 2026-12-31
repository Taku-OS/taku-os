package org.agentos.nshgenui

import android.content.res.AssetManager
import com.longbridge.nsh.NshView

/**
 * The design system's Latin faces, which the theme names (`font-sans`, `font-display`, `font-mono`). They
 * are in the app's assets and read once for the process; each view has to be given them before it lays out
 * text, and keeps a copy. The theme's Chinese face is therefore not among them: Android has Noto Sans CJK.
 */
internal object CardFonts {
    private const val DIRECTORY = "taku-ui/fonts"
    @Volatile private var faces: List<ByteArray>? = null

    fun registerIn(view: NshView, assets: AssetManager) = (faces ?: load(assets)).forEach(view::registerFont)

    private fun load(assets: AssetManager): List<ByteArray> = synchronized(this) {
        faces ?: assets.list(DIRECTORY).orEmpty().filter { it.endsWith(".ttf") }.sorted()
            .map { name -> assets.open("$DIRECTORY/$name").use { it.readBytes() } }
            .also { faces = it }
    }
}
