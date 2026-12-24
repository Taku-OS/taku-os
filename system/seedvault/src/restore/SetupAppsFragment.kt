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
import com.stevesoltys.seedvault.ui.RestorePage
import org.agentos.design.TakuListRow
import org.agentos.design.TakuListRowType
import org.koin.androidx.viewmodel.ext.android.activityViewModel

/** Setup app selection (upstream AppSelectionFragment). Seedvault keeps the selection state. */
internal class SetupAppsFragment : Fragment() {
    private val model: RestoreViewModel by activityViewModel()
    private val rows = LinkedHashMap<String, TakuListRow>()
    private var items = emptyMap<String, SelectableAppItem>()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?) =
        RestorePage(requireActivity() as AppCompatActivity, title = R.string.taku_restore_apps_title,
            intro = getString(R.string.taku_restore_apps_intro)) { back() }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner) { back() }
        val page = view as RestorePage
        rows.clear()
        val all = page.row(getString(R.string.taku_restore_apps_all), type = TakuListRowType.TOGGLE).apply {
            setOnClickListener { if (isLoaded()) model.onCheckAllAppsClicked() }
        }
        page.action.setOnClickListener { if (isLoaded()) model.onNextClickedAfterSelectingApps() }
        model.selectedApps.observe(viewLifecycleOwner) { state ->
            // Upstream waits for the icons: their update replaces the list and its selection.
            page.busy(!state.iconsLoaded, R.string.taku_restore_apps_loading, R.string.taku_restore_yes)
            items = state.apps.associateBy { it.packageName }
            if (rows.keys.toList() != state.apps.map { it.packageName }) {
                page.group.removeAllRows()
                rows.clear()
                page.group.addRow(all)
                state.apps.forEach { item ->
                    val row = page.row(item.name, type = TakuListRowType.TOGGLE).apply {
                        setOnClickListener {
                            val current = items[item.packageName]
                            if (current != null && isLoaded()) model.onAppSelected(current) else checked = current?.selected == true
                        }
                    }
                    rows[item.packageName] = row
                    page.group.addRow(row)
                }
            }
            all.checked = state.allSelected
            all.isEnabled = state.iconsLoaded
            state.apps.forEach { item ->
                rows[item.packageName]?.apply {
                    checked = item.selected
                    isEnabled = state.iconsLoaded
                }
            }
        }
    }

    private fun isLoaded() = model.selectedApps.value?.iconsLoaded == true

    /** Back returns to the backup choice (06.5), not out of setup restore. */
    private fun back() {
        if (!parentFragmentManager.isStateSaved) {
            parentFragmentManager.beginTransaction().replace(R.id.fragment, SetupBackupFragment()).commit()
        }
    }
}
