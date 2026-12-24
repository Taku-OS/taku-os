// SPDX-License-Identifier: Apache-2.0
package com.stevesoltys.seedvault.restore

import android.app.Activity
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import com.stevesoltys.seedvault.R
import com.stevesoltys.seedvault.ui.AppBackupState
import com.stevesoltys.seedvault.ui.RestorePage
import com.stevesoltys.seedvault.ui.RestorePrompt
import com.stevesoltys.seedvault.ui.storage.RestoreStorageViewModel
import org.agentos.design.TakuColors
import org.agentos.design.TakuShapes
import org.agentos.design.TakuText
import org.agentos.design.TakuTheme
import org.koin.androidx.viewmodel.ext.android.activityViewModel
import org.koin.androidx.viewmodel.ext.android.viewModel
import java.text.NumberFormat

/** One view per real restore attempt. Rotation reattaches without issuing a new restore. */
internal class SetupProgressFragment : Fragment() {
    private val model: RestoreViewModel by activityViewModel()
    private val storage: RestoreStorageViewModel by viewModel()

    private var choosingSource = false
    private var returnToError: (() -> Unit)? = null

    override fun onResume() {
        super.onResume()
        if (choosingSource) {
            choosingSource = false
            returnToError?.invoke()
        }
    }

    override fun onDestroyView() {
        returnToError = null
        super.onDestroyView()
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?) =
        FrameLayout(requireContext())

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val root = view as FrameLayout
        val activity = requireActivity() as AppCompatActivity
        val colors = TakuColors.LIGHT
        val page = RestorePage(activity, running = true) {
            activity.onBackPressedDispatcher.onBackPressed()
        }
        root.addView(page)
        page.action.setOnClickListener { askToStop() }
        // Figma 2:4003 shares the track's leading edge and uses a 32/46 medium label.
        val progressInset = 36
        val percent = TextView(page.context).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            TakuTheme.text(this, TakuText.BODY_32, colors.labelsSolid)
            typeface = TakuTheme.typeface(context, TakuText.LABEL_16)
            setLineHeight(TypedValue.COMPLEX_UNIT_SP, 46f)
            minimumHeight = lineHeight
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        page.addBody(percent, progressInset)
        val fill = View(page.context).apply {
            background = TakuShapes.fill(context, colors.accentsBrand, 4f)
        }
        val track = FrameLayout(page.context).apply {
            background = TakuShapes.fill(context, colors.backgroundsTaskProgressInset, 4f)
            clipToOutline = true
            addView(fill, 0, page.dp(8))
        }
        page.addBody(track, progressInset)
        (track.layoutParams as ViewGroup.MarginLayoutParams).topMargin = page.dp(14)
        fun showProgress(value: Int) {
            percent.text = NumberFormat.getPercentInstance().format(value / 100.0)
            fill.layoutParams = fill.layoutParams.apply { width = track.width * value / 100 }
        }
        val progress = model.progressPercent
        track.addOnLayoutChangeListener { _, l, _, r, _, oldL, _, oldR, _ ->
            if (r - l != oldR - oldL) showProgress(progress.value ?: 0)
        }
        progress.observe(viewLifecycleOwner, ::showProgress)
        // Back never disappears into a running session: it asks to stop, or follows the result.
        activity.onBackPressedDispatcher.addCallback(viewLifecycleOwner) { back() }
        // Back on the stop confirmation only closes it. Back on a result prompt follows the result.
        val resultBack = { kind: Int -> if (kind != R.string.taku_restore_stop) back() }
        RestorePrompt.listen(childFragmentManager, viewLifecycleOwner, resultBack) { kind, yes, _ ->
            when (kind) {
                R.string.taku_restore_stop -> if (yes) stop()
                R.string.taku_restore_interrupted -> if (yes) model.retrySetupRestore() else {
                    choosingSource = true
                    model.chooseBackupLocation()
                }
                R.string.taku_restore_done -> if (yes) {
                    model.onFinishClickedAfterRestoringAppData()
                } else {
                    // Retain the original per-package explanations for partial results.
                    parentFragmentManager.beginTransaction()
                        .replace(R.id.fragment, RestoreProgressFragment()).commit()
                }
            }
        }
        model.restoreBackupResult.observe(viewLifecycleOwner) { result ->
            // The result wins over a pending stop confirmation.
            RestorePrompt.close(childFragmentManager, R.string.taku_restore_stop)
            val backdrop = RestorePage(activity) { activity.onBackPressedDispatcher.onBackPressed() }
            root.removeAllViews()
            root.addView(backdrop)
            storage.storageOptions.observe(viewLifecycleOwner) { options ->
                backdrop.sources(options) { model.chooseBackupLocation() }
            }
            storage.loadStorageRoots()
            fun showResult() {
                if (result.hasError()) {
                    RestorePrompt.open(childFragmentManager, R.string.taku_restore_interrupted,
                        getString(R.string.taku_restore_interrupted_message), R.string.taku_restore_sources,
                        R.string.taku_restore_retry, dismissible = false, backable = true)
                } else {
                    val warnings = model.restoreProgress.value.orEmpty().any { it.state != AppBackupState.SUCCEEDED }
                    RestorePrompt.open(childFragmentManager, R.string.taku_restore_done,
                        getString(if (warnings) R.string.taku_restore_warning else R.string.taku_restore_done_message),
                        if (warnings) R.string.taku_restore_details else 0,
                        R.string.taku_restore_continue, dismissible = false, backable = true)
                }
            }
            backdrop.action.setText(if (result.hasError()) R.string.taku_restore_retry else R.string.taku_restore_continue)
            backdrop.action.setOnClickListener { showResult() }
            if (result.hasError()) returnToError = { showResult() }
            showResult()
        }
    }

    private fun back() {
        when (SetupRestoreBack.of(model.restoreBackupResult.value?.hasError())) {
            SetupRestoreBack.ASK_TO_STOP -> askToStop()
            SetupRestoreBack.LEAVE -> leave()
            SetupRestoreBack.CONTINUE -> model.onFinishClickedAfterRestoringAppData()
        }
    }

    private fun askToStop() {
        if (model.restoreBackupResult.value != null) return
        RestorePrompt.open(childFragmentManager, R.string.taku_restore_stop,
            getString(R.string.taku_restore_stop_message), R.string.taku_restore_keep,
            R.string.taku_restore_stop_action)
    }

    private fun stop() {
        // A result that arrived meanwhile has replaced this page with its own prompt.
        if (model.restoreBackupResult.value != null) return
        model.cancelSetupRestore()
        leave()
    }

    /** The wizard treats any result but OK as "not restored" and offers retry or set up as new. */
    private fun leave() {
        requireActivity().run {
            setResult(Activity.RESULT_CANCELED)
            finishAfterTransition()
        }
    }
}
