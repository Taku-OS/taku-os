// SPDX-License-Identifier: Apache-2.0
package com.stevesoltys.seedvault.restore

import android.app.Activity
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import com.stevesoltys.seedvault.R
import com.stevesoltys.seedvault.restore.install.ApkInstallResult
import com.stevesoltys.seedvault.restore.install.ApkInstallState
import com.stevesoltys.seedvault.restore.install.InstallResult
import com.stevesoltys.seedvault.ui.RestorePage
import com.stevesoltys.seedvault.ui.RestorePrompt
import org.agentos.design.TakuListRow
import org.koin.androidx.viewmodel.ext.android.activityViewModel

/**
 * Setup app installation (upstream InstallProgressFragment). Seedvault installs the backed-up
 * APKs with its own installer session. A failed app stays listed; setup does not open an app store.
 */
internal class SetupInstallFragment : Fragment() {
    private val model: RestoreViewModel by activityViewModel()
    private val rows = HashMap<String, TakuListRow>()
    private var warned = false
    private var sorted = false

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?) =
        RestorePage(requireActivity() as AppCompatActivity, title = R.string.taku_restore_installing,
            intro = getString(R.string.taku_restore_installing_intro), list = false) { leave() }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        warned = savedInstanceState?.getBoolean(WARNED) == true
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner) { leave() }
        val page = view as RestorePage
        rows.clear()
        sorted = false
        val showProgress = page.addProgress()
        // The app list follows the 06.6-style progress.
        page.addBody(page.group, 16)
        (page.group.layoutParams as ViewGroup.MarginLayoutParams).topMargin = page.dp(24)
        page.busy(true, R.string.taku_restore_state_installing, R.string.taku_restore_continue)
        page.action.setOnClickListener { next() }
        RestorePrompt.listen(childFragmentManager, viewLifecycleOwner) { kind, yes, _ ->
            if (kind == R.string.taku_restore_install_failed && yes) next()
        }
        model.installResult.observe(viewLifecycleOwner) { result ->
            if (result.hasNoAppsToInstall) {
                model.onNextClickedAfterInstallingApps()
                return@observe
            }
            showProgress(if (result.total == 0) 0 else result.progress * 100 / result.total)
            render(page, result)
            page.busy(!result.isFinished, R.string.taku_restore_state_installing, R.string.taku_restore_continue)
            if (result.isFinished && result.hasFailed && !warned) {
                warned = true
                RestorePrompt.open(childFragmentManager, R.string.taku_restore_install_failed,
                    getString(R.string.taku_restore_install_failed_message), R.string.taku_restore_go_back,
                    R.string.taku_restore_continue)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(WARNED, warned)
    }

    private fun render(page: RestorePage, result: InstallResult) {
        // Upstream lists failures first once installation has finished.
        if (result.isFinished && !sorted) {
            sorted = true
            rows.clear()
            page.group.removeAllRows()
        }
        for (item in result.list) {
            val row = rows.getOrPut(item.packageName) {
                page.row(item.name ?: item.packageName).also { page.group.addRow(it) }
            }
            row.setValue(getString(state(item)))
        }
    }

    private fun state(item: ApkInstallResult) = when (item.state) {
        ApkInstallState.QUEUED, ApkInstallState.IN_PROGRESS -> R.string.taku_restore_state_installing
        ApkInstallState.SUCCEEDED -> R.string.taku_restore_state_installed
        ApkInstallState.FAILED -> R.string.taku_restore_state_not_installed
        ApkInstallState.FAILED_SYSTEM_APP -> R.string.taku_restore_state_unavailable
    }

    private fun next() {
        if (model.installResult.value?.isFinished == true) model.onNextClickedAfterInstallingApps()
    }

    /** As upstream, Back leaves the restore. The wizard stays on 06 and offers Restore again. */
    private fun leave() {
        requireActivity().run {
            setResult(Activity.RESULT_CANCELED)
            finishAfterTransition()
        }
    }

    private companion object {
        const val WARNED = "warned"
    }
}
