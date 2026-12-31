package org.agentos.nshgenui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.TextView
import org.agentos.genui.RenderTarget
import org.json.JSONObject
import java.io.File

/**
 * Dedicated full-screen NSH GenUI presentation Activity.
 * Serves both Stage A/B standalone verification and the visible fallback entry for inline targets.
 */
class RenderActivity : Activity() {
    private lateinit var root: FrameLayout
    private var activeSession: RenderHostSession? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!CallerAuth.isTrusted(this, launchedFromUid)) {
            finish()
            return
        }
        root = FrameLayout(this)
        root.setOnApplyWindowInsetsListener { view, insets ->
            val safe = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime(),
            )
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            WindowInsets.CONSUMED
        }
        setContentView(root)
        mountFromIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!CallerAuth.isTrusted(this, launchedFromUid)) {
            return
        }
        setIntent(intent)
        mountFromIntent(intent)
    }

    override fun onDestroy() {
        activeSession?.let {
            RenderSessionRegistry.unregister(it)
            it.destroy()
        }
        activeSession = null
        super.onDestroy()
    }

    private fun mountFromIntent(intent: Intent?) {
        val artifactKey = intent?.getStringExtra(EXTRA_ARTIFACT_KEY)?.trim().orEmpty()
        val presentationRef = intent?.getStringExtra(EXTRA_PRESENTATION_REF)?.trim()
            .orEmpty().ifBlank { "dedicated:$artifactKey" }
        val projectId = intent?.getStringExtra(EXTRA_PROJECT_ID)?.trim().orEmpty().ifBlank { "taku.genui" }
        val projectRevision = intent?.getLongExtra(EXTRA_PROJECT_REVISION, 1L) ?: 1L
        val surface = intent?.getStringExtra(EXTRA_SURFACE)?.trim().orEmpty().ifBlank { "dedicated" }
        val paramsJson = intent?.getStringExtra(EXTRA_PARAMS_JSON)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val grantsJson = intent?.getStringExtra(EXTRA_GRANTS_JSON)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val fallbackText = intent?.getStringExtra(EXTRA_FALLBACK_TEXT)

        activeSession?.let {
            RenderSessionRegistry.unregister(it)
            it.destroy()
        }
        activeSession = null
        root.removeAllViews()

        val artifactDir = if (artifactKey.isNotEmpty()) CompiledArtifacts.directory(filesDir, artifactKey) else null
        if (artifactDir == null) {
            showFallback(fallbackText ?: "GenUI artifact is unavailable ($artifactKey)")
            return
        }

        val session = RenderHostSession(
            context = this,
            target = RenderTarget(
                presentationRef = presentationRef,
                projectId = projectId,
                projectRevision = projectRevision,
                artifactKey = artifactKey,
                buildId = intent?.getStringExtra(EXTRA_BUILD_ID).orEmpty(),
                publication = intent?.getStringExtra(EXTRA_PUBLICATION).orEmpty().ifEmpty { null },
            ),
            surface = surface,
        )
        root.addView(
            session.view,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        RenderSessionRegistry.register(session)
        activeSession = session
        session.onRuntimeError = { message ->
            runOnUiThread {
                if (activeSession === session && session.mountOutcome == "failed") showFallback(fallbackText ?: message)
            }
        }
        if (!session.mount(artifactDir, paramsJson, grantsJson)) {
            showFallback(fallbackText ?: (session.lastError ?: "Failed to mount GenUI view"))
        }
    }

    private fun showFallback(message: String) {
        root.removeAllViews()
        val tv = TextView(this).apply {
            text = message
            textSize = 15f
            setPadding(48, 64, 48, 48)
        }
        root.addView(tv)
    }

    companion object {
        const val EXTRA_ARTIFACT_KEY = "artifactKey"
        const val EXTRA_PRESENTATION_REF = "presentationRef"
        const val EXTRA_PROJECT_ID = "projectId"
        const val EXTRA_PROJECT_REVISION = "projectRevision"
        const val EXTRA_BUILD_ID = "buildId"
        const val EXTRA_PUBLICATION = "publication"
        const val EXTRA_SURFACE = "surface"
        const val EXTRA_PARAMS_JSON = "paramsJson"
        const val EXTRA_GRANTS_JSON = "grantsJson"
        const val EXTRA_FALLBACK_TEXT = "fallbackText"
    }
}
