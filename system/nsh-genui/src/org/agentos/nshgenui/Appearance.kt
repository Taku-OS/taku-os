package org.agentos.nshgenui

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import com.longbridge.nsh.NshView

/**
 * A context that is light or dark whatever the system is, and can change. Updating the configuration of resources
 * reaches everyone who shares them, so another appearance gets other resources.
 */
internal class AppearanceContext(base: Context, dark: Boolean) : ContextWrapper(base) {
    private var shown = resourcesIn(dark)

    override fun getResources(): Resources = shown

    /** False when it is so already. */
    fun appear(dark: Boolean): Boolean {
        if (shown.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == night(dark)) return false
        shown = resourcesIn(dark)
        return true
    }

    private fun resourcesIn(dark: Boolean) = baseContext.createConfigurationContext(Configuration().apply { uiMode = night(dark) }).resources

    private fun night(dark: Boolean) = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
}

/**
 * A project's view. The runtime reads the appearance from its view's resources whenever their configuration
 * changes, and draws the project anew in place; a view would keep the resources its context had at first.
 */
internal class ProjectView(context: Context) : NshView(context) {
    override fun getResources(): Resources = context.resources
}
