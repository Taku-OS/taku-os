// SPDX-License-Identifier: Apache-2.0
package com.stevesoltys.seedvault.restore

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import com.stevesoltys.seedvault.R
import com.stevesoltys.seedvault.ui.AppBackupState
import com.stevesoltys.seedvault.ui.RestorePage
import org.koin.androidx.viewmodel.ext.android.activityViewModel

/** 06.7 View details: per-app results of a completed restore (upstream RestoreProgressFragment). */
internal class SetupDetailsFragment : Fragment() {
    private val model: RestoreViewModel by activityViewModel()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?) =
        RestorePage(requireActivity() as AppCompatActivity, title = R.string.taku_restore_details_title,
            intro = getString(R.string.taku_restore_details_intro)) { done() }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        // Back on a completed result continues, as on the 06.7 prompt.
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner) { done() }
        val page = view as RestorePage
        page.action.setText(R.string.taku_restore_continue)
        page.action.setOnClickListener { done() }
        model.restoreProgress.observe(viewLifecycleOwner) { results ->
            page.group.removeAllRows()
            results.sortedWith(compareBy<AppRestoreResult> { it.state == AppBackupState.SUCCEEDED }
                .thenBy { it.name.lowercase() }).forEach { item ->
                val restored = item.state == AppBackupState.SUCCEEDED
                val reason = when (item.state) {
                    AppBackupState.SUCCEEDED, AppBackupState.IN_PROGRESS, AppBackupState.FAILED -> null
                    else -> item.state.getRestoreText(requireContext())
                }
                page.group.addRow(page.row(item.name, reason, getString(
                    if (restored) R.string.taku_restore_state_restored else R.string.taku_restore_state_not_restored)))
            }
        }
    }

    private fun done() {
        // Only a completed restore opens this page. Never continue without a result.
        if (model.restoreBackupResult.value?.hasError() == false) model.onFinishClickedAfterRestoringAppData()
    }
}
