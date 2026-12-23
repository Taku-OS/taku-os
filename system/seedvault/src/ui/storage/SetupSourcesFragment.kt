// SPDX-License-Identifier: Apache-2.0
package com.stevesoltys.seedvault.ui.storage

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import com.stevesoltys.seedvault.R
import com.stevesoltys.seedvault.ui.RestorePage
import com.stevesoltys.seedvault.ui.RestorePrompt
import org.koin.androidx.viewmodel.ext.android.activityViewModel

/** Only the privileged setup restore path uses this page. SAF grants remain in Seedvault. */
internal class SetupSourcesFragment : Fragment() {
    private val model: RestoreStorageViewModel by activityViewModel()
    private val openTree = registerForActivityResult(OpenSeedvaultTree()) { uri ->
        if (uri != null) model.onUriPermissionResultReceived(uri)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?) =
        RestorePage(requireActivity() as AppCompatActivity) { leave() }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner) { leave() }
        val page = view as RestorePage
        page.action.setOnClickListener { skip() }
        model.storageOptions.observe(viewLifecycleOwner) { items ->
            page.sources(items, ::choose)
        }
        model.checking.observe(viewLifecycleOwner) { busy ->
            page.action.isEnabled = !busy
            page.action.setText(if (busy) R.string.taku_restore_checking else R.string.taku_restore_new)
        }
        RestorePrompt.listen(childFragmentManager, viewLifecycleOwner) { kind, yes, _ ->
            if (yes) when (kind) {
                R.string.taku_restore_empty -> skip()
                R.string.taku_restore_offline -> openWifi()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        model.loadStorageRoots()
    }

    private fun leave() {
        if (model.cancelScan()) requireActivity().finish()
    }

    private fun skip() {
        requireActivity().apply {
            setResult(Activity.RESULT_FIRST_USER)
            finishAfterTransition()
        }
    }

    private fun openWifi() {
        val intent = Intent(Settings.ACTION_WIFI_SETTINGS).setPackage("com.android.settings")
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(requireContext(), R.string.taku_restore_wifi_missing, Toast.LENGTH_SHORT).show()
        } catch (_: SecurityException) {
            Toast.makeText(requireContext(), R.string.taku_restore_wifi_missing, Toast.LENGTH_SHORT).show()
        }
    }

    private fun choose(item: StorageOption) {
        if (!isResumed || model.checking.value == true || parentFragmentManager.isStateSaved) return
        when (item) {
            is StorageOption.SafOption -> {
                model.onSafOptionChosen(item)
                openTree.launch(item.uri)
            }
            is WebDavOption -> {
                val net = requireContext().getSystemService(ConnectivityManager::class.java)
                val caps = net.getNetworkCapabilities(net.activeNetwork)
                // Local WebDAV servers do not require public Internet validation.
                if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)) {
                    RestorePrompt.open(childFragmentManager, R.string.taku_restore_offline,
                        getString(R.string.taku_restore_offline_message), R.string.taku_restore_go_back,
                        R.string.taku_restore_wifi)
                } else {
                    parentFragmentManager.beginTransaction()
                        .replace(R.id.fragment, WebDavConfigFragment.newInstance(true))
                        .addToBackStack("WebDAV").commit()
                }
            }
        }
    }

    fun empty() {
        RestorePrompt.open(childFragmentManager, R.string.taku_restore_empty,
            getString(R.string.taku_restore_empty_message), R.string.taku_restore_go_back,
            R.string.taku_restore_continue)
    }
}
