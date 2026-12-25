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
import com.stevesoltys.seedvault.ui.RestorePage
import com.stevesoltys.seedvault.ui.RestorePrompt
import org.agentos.design.TakuListRowType
import org.calyxos.backup.storage.api.SnapshotItem
import org.calyxos.backup.storage.api.SnapshotResult
import org.koin.androidx.viewmodel.ext.android.activityViewModel
import java.text.DateFormat
import java.util.Date

/** Leave Seedvault after the data step. The wizard advances on RESULT_OK. */
private fun Fragment.finishRestore() {
    requireActivity().run {
        setResult(Activity.RESULT_OK)
        finishAfterTransition()
    }
}

private fun date(time: Long): String = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(time))

/**
 * Upstream RecycleBackupFragment as a prompt over the 06.7 result. Back or Go back keeps the
 * old backup unchanged (upstream's "Create new backup"); only Reuse transfers it.
 */
internal class SetupRecycleFragment : Fragment() {
    private val model: RestoreViewModel by activityViewModel()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?) =
        RestorePage(requireActivity() as AppCompatActivity, title = R.string.taku_restore_done,
            intro = getString(R.string.taku_restore_done_message), list = false) { model.onRecycleBackupFinished(false) }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner) { model.onRecycleBackupFinished(false) }
        val page = view as RestorePage
        page.action.setText(R.string.taku_restore_continue)
        page.action.setOnClickListener { ask() }
        RestorePrompt.listen(childFragmentManager, viewLifecycleOwner) { _, yes, _ ->
            model.onRecycleBackupFinished(yes)
        }
        if (savedInstanceState == null) ask()
    }

    private fun ask() {
        val name = model.chosenRestorableBackup.value?.name.orEmpty()
        RestorePrompt.open(childFragmentManager, R.string.taku_restore_reuse,
            getString(R.string.taku_restore_reuse_message, name), R.string.taku_restore_reuse_no,
            R.string.taku_restore_reuse_yes, dismissible = false, backable = true)
    }
}

/**
 * Setup file restore (upstream RestoreFilesFragment). A chosen file backup is restored in full;
 * per-folder choices remain in Seedvault outside setup.
 */
internal class SetupFilesFragment : Fragment() {
    private val model: RestoreViewModel by activityViewModel()
    private var items = emptyList<SnapshotItem>()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?) =
        RestorePage(requireActivity() as AppCompatActivity, title = R.string.taku_restore_files_title,
            intro = getString(R.string.taku_restore_files_intro)) { finishRestore() }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        // Apps are done or skipped by now: Back, like Skip, continues setup.
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner) { finishRestore() }
        val page = view as RestorePage
        page.action.setText(R.string.taku_restore_files_skip)
        page.action.setOnClickListener { finishRestore() }
        RestorePrompt.listen(childFragmentManager, viewLifecycleOwner) { _, yes, token ->
            val item = items.firstOrNull { it.time == token && it.snapshot != null }
            if (yes && item != null) model.restoreAllFiles(item)
        }
        model.snapshots.observe(viewLifecycleOwner) { result ->
            page.group.removeAllRows()
            when (result) {
                is SnapshotResult.Success -> {
                    items = result.snapshots
                    // After a successful app restore an empty list needs no stop (as before).
                    if (items.isEmpty() && model.restoreBackupResult.value?.hasError() == false) {
                        finishRestore()
                    } else if (items.isEmpty()) {
                        page.group.addRow(page.row(getString(R.string.taku_restore_files_none)))
                        page.action.setText(R.string.taku_restore_continue)
                    }
                    items.forEach { item ->
                        val name = item.snapshot?.name ?: getString(R.string.taku_restore_files_title)
                        page.group.addRow(page.row(name, date(item.time),
                            type = if (item.snapshot != null) TakuListRowType.NAV else TakuListRowType.INFO).apply {
                            isEnabled = item.snapshot != null
                            if (item.snapshot != null) setOnClickListener { confirm(item, name) }
                        })
                    }
                }
                is SnapshotResult.Error -> page.group.addRow(page.row(getString(R.string.taku_restore_files_error)))
            }
        }
    }

    private fun confirm(item: SnapshotItem, name: String) {
        RestorePrompt.open(childFragmentManager, R.string.taku_restore_files_confirm,
            getString(R.string.taku_restore_files_confirm_message, name, date(item.time)),
            R.string.taku_restore_go_back, R.string.taku_restore_yes, token = item.time)
    }
}

/** Upstream RestoreFilesStartedFragment: files continue in Seedvault's foreground service. */
internal class SetupFilesStartedFragment : Fragment() {
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?) =
        RestorePage(requireActivity() as AppCompatActivity, title = R.string.taku_restore_files_started,
            intro = getString(R.string.taku_restore_files_started_message), list = false) { finishRestore() }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner) { finishRestore() }
        val page = view as RestorePage
        page.action.setText(R.string.taku_restore_continue)
        page.action.setOnClickListener { finishRestore() }
    }
}
