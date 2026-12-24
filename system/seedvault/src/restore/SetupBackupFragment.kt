// SPDX-License-Identifier: Apache-2.0
package com.stevesoltys.seedvault.restore

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import com.stevesoltys.seedvault.R
import com.stevesoltys.seedvault.transport.restore.RestorableBackup
import com.stevesoltys.seedvault.ui.RestorePage
import com.stevesoltys.seedvault.ui.RestorePrompt
import com.stevesoltys.seedvault.ui.storage.RestoreStorageViewModel
import org.agentos.design.TakuListRow
import org.koin.androidx.viewmodel.ext.android.activityViewModel
import org.koin.androidx.viewmodel.ext.android.viewModel
import java.text.DateFormat
import java.util.Date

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
            } else model.loadRestoreSets()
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
                result.hasError() || backups.none { it.canBeRestored } -> {
                    // File-only backups and recovery-code errors need the native file
                    // picker / restart choices. Do not treat these as an empty location.
                    if (!parentFragmentManager.isStateSaved) {
                        parentFragmentManager.beginTransaction()
                            .replace(R.id.fragment, RestoreSetFragment()).commit()
                    }
                }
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

    private fun date(backup: RestorableBackup): String =
        DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(backup.time))

    private fun confirm(backup: RestorableBackup) {
        RestorePrompt.open(childFragmentManager, R.string.taku_restore_confirm,
            getString(R.string.taku_restore_summary, backup.name, date(backup)),
            R.string.taku_restore_go_back, R.string.taku_restore_yes, token = backup.token)
    }
}
