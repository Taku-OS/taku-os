// SPDX-License-Identifier: Apache-2.0
package com.stevesoltys.seedvault.restore

import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.stevesoltys.seedvault.R
import com.stevesoltys.seedvault.transport.restore.RestorableBackup
import com.stevesoltys.seedvault.ui.RestorePage
import com.stevesoltys.seedvault.ui.RestorePrompt
import com.stevesoltys.seedvault.ui.storage.RestoreStorageViewModel
import org.agentos.design.TakuListRow
import org.koin.androidx.viewmodel.ext.android.activityViewModel
import org.koin.androidx.viewmodel.ext.android.viewModel
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import kotlin.system.exitProcess

/** The list is populated only after the normal recovery-code and backup checks. */
internal class SetupBackupFragment : Fragment() {
    private val model: RestoreViewModel by activityViewModel()
    private val storage: RestoreStorageViewModel by viewModel()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?) =
        RestorePage(requireActivity() as AppCompatActivity) { model.chooseBackupLocation() }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val page = view as RestorePage
        page.action.setText(R.string.taku_restore_checking)
        page.action.isEnabled = false
        RestorePrompt.listen(childFragmentManager, viewLifecycleOwner) { kind, yes, token ->
            if (!yes) {
                model.chooseBackupLocation()
            } else if (kind == R.string.taku_restore_confirm) {
                val backup = model.restoreSetResults.value?.restorableBackups
                    ?.firstOrNull { it.token == token && it.canBeRestored }
                if (backup != null) model.onRestorableBackupClicked(backup) else model.loadRestoreSets()
            } else if (kind == R.string.taku_restore_no_apps) {
                // Upstream's "Skip restoring apps": file backups (if any) come next.
                model.onFinishClickedAfterRestoringAppData()
            } else if (kind == R.string.taku_restore_wrong_code && model.requestedNewCode) {
                restart()
            } else {
                page.busy(true, R.string.taku_restore_checking, R.string.taku_restore_sources)
                model.loadRestoreSets()
            }
        }
        storage.storageOptions.observe(viewLifecycleOwner) { options ->
            if (model.restoreSetResults.value?.restorableBackups?.size ?: 0 <= 1) {
                page.sources(options) { model.chooseBackupLocation() }
            }
        }
        model.restoreSetResults.observe(viewLifecycleOwner) { result ->
            val backups = result.restorableBackups.sortedByDescending { it.time }
            page.action.isEnabled = true
            page.action.setText(R.string.taku_restore_sources)
            page.action.setOnClickListener { model.chooseBackupLocation() }
            when {
                result.hasError() || backups.none { it.canBeRestored } -> problem(result.errorMsg)
                backups.size == 1 -> {
                    page.action.setText(R.string.taku_restore_yes)
                    page.action.setOnClickListener { confirm(backups.single()) }
                    confirm(backups.single())
                }
                else -> {
                    page.group.removeAllRows()
                    backups.forEach { item ->
                        page.group.addRow(TakuListRow(page.context).apply {
                            setLabel(item.name)
                            detailedMinimumHeightDp = 76f
                            setNote(if (item.canBeRestored) date(item)
                                else getString(R.string.restore_restore_set_can_not_get_restored))
                            isEnabled = item.canBeRestored
                            setOnClickListener { confirm(item) }
                        })
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        storage.loadStorageRoots()
        if (model.validLocationIsSet() && model.recoveryCodeIsSet() && model.restoreSetResults.value == null) {
            model.loadRestoreSets()
        }
    }

    /** Upstream RestoreSetFragment's error states, as 06.8-style prompts. */
    private fun problem(errorMsg: String?) {
        when (errorMsg) {
            // No app backup at all, for example a files-only backup: offer upstream's skip.
            getString(R.string.restore_set_empty_result), null -> RestorePrompt.open(childFragmentManager,
                R.string.taku_restore_no_apps, getString(R.string.taku_restore_no_apps_message),
                R.string.taku_restore_sources, R.string.taku_restore_continue)
            // A restart removes the key. Only offer it for a code entered in this restore.
            getString(R.string.restore_set_bad_decrypt) -> RestorePrompt.open(childFragmentManager,
                R.string.taku_restore_wrong_code, getString(R.string.taku_restore_wrong_code_message),
                R.string.taku_restore_sources,
                if (model.requestedNewCode) R.string.taku_restore_code_again else R.string.taku_restore_retry)
            else -> RestorePrompt.open(childFragmentManager, R.string.taku_restore_read_error,
                getString(R.string.taku_restore_check_source), R.string.taku_restore_sources,
                R.string.taku_restore_retry)
        }
    }

    /** As upstream: forget the code and location, then exit so no reference to the old key remains. */
    private fun restart() {
        lifecycleScope.launch {
            model.restartRestore()
            Log.w("SetupBackupFragment", "Restarting restore with a new recovery code")
            exitProcess(0)
        }
    }

    private fun date(backup: RestorableBackup): String =
        DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(backup.time))

    private fun confirm(backup: RestorableBackup) {
        RestorePrompt.open(childFragmentManager, R.string.taku_restore_confirm,
            getString(R.string.taku_restore_summary, backup.name, date(backup)),
            R.string.taku_restore_go_back, R.string.taku_restore_yes, token = backup.token)
    }
}
