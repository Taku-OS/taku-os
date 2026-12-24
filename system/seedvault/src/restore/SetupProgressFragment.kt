// SPDX-License-Identifier: Apache-2.0
package com.stevesoltys.seedvault.restore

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
        val page = RestorePage(activity, running = true) {
            activity.onBackPressedDispatcher.onBackPressed()
        }
        root.addView(page)
        // Figma 2:4003 shares the track's leading edge and uses a 32/46 medium label.
        val progressInset = 36
        val percent = TextView(page.context).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            TakuTheme.text(this, TakuText.BODY_32, 0xff1b1b1d.toInt())
            typeface = TakuTheme.typeface(context, TakuText.LABEL_16)
            setLineHeight(TypedValue.COMPLEX_UNIT_SP, 46f)
            minimumHeight = lineHeight
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        page.addBody(percent, progressInset)
        val fill = View(page.context).apply {
            background = TakuShapes.fill(context, 0xffff5a1f.toInt(), 4f)
        }
        val track = FrameLayout(page.context).apply {
            background = TakuShapes.fill(context, 0xffc5ceda.toInt(), 4f)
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
        // Android owns the active session. Do not leave the page as if it had completed.
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner) {
            percent.announceForAccessibility(getString(R.string.taku_restore_stay))
        }
        RestorePrompt.listen(childFragmentManager, viewLifecycleOwner) { kind, yes, _ ->
            if (kind == R.string.taku_restore_interrupted) {
                if (yes) model.retrySetupRestore() else {
                    choosingSource = true
                    model.chooseBackupLocation()
                }
            } else if (yes) {
                model.onFinishClickedAfterRestoringAppData()
            } else {
                // Retain the original per-package explanations for partial results.
                parentFragmentManager.beginTransaction()
                    .replace(R.id.fragment, RestoreProgressFragment()).commit()
            }
        }
        model.restoreBackupResult.observe(viewLifecycleOwner) { result ->
            val backdrop = RestorePage(activity) { model.chooseBackupLocation() }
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
                        R.string.taku_restore_retry, dismissible = false)
                } else {
                    val warnings = model.restoreProgress.value.orEmpty().any { it.state != AppBackupState.SUCCEEDED }
                    RestorePrompt.open(childFragmentManager, R.string.taku_restore_done,
                        getString(if (warnings) R.string.taku_restore_warning else R.string.taku_restore_done_message),
                        if (warnings) R.string.taku_restore_details else 0,
                        R.string.taku_restore_continue, dismissible = false)
                }
            }
            backdrop.action.setText(if (result.hasError()) R.string.taku_restore_retry else R.string.taku_restore_continue)
            backdrop.action.setOnClickListener { showResult() }
            if (result.hasError()) returnToError = { showResult() }
            showResult()
        }
    }
}
