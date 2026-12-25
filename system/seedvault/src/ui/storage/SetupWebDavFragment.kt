// SPDX-License-Identifier: Apache-2.0
package com.stevesoltys.seedvault.ui.storage

import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle.State.STARTED
import androidx.lifecycle.flowWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.stevesoltys.seedvault.R
import com.stevesoltys.seedvault.backend.webdav.WebDavConfigState
import com.stevesoltys.seedvault.ui.RestorePage
import kotlinx.coroutines.launch
import org.agentos.design.TakuTextField
import org.koin.androidx.viewmodel.ext.android.activityViewModel

/**
 * Setup WebDAV sign-in (from 06.1). Seedvault's own [StorageViewModel] tests the server and
 * then checks the folder for a backup. Credentials stay in the fields and in Seedvault's
 * WebDAV store; they are never logged, saved in instance state or shown in a prompt.
 */
internal class SetupWebDavFragment : Fragment() {
    private val model: RestoreStorageViewModel by activityViewModel()
    private var page: RestorePage? = null
    private var url: TakuTextField? = null
    private var user: TakuTextField? = null
    private var pass: TakuTextField? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?) =
        RestorePage(requireActivity() as AppCompatActivity, title = R.string.taku_restore_webdav_title,
            intro = getString(R.string.taku_restore_webdav_intro), list = false) { leave() }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner) { leave() }
        val page = (view as RestorePage).also { page = it }
        val url = page.field(getString(R.string.taku_restore_webdav_url)).apply {
            editText.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            editText.hint = "https://"
            editText.imeOptions = EditorInfo.IME_ACTION_NEXT or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }.also { url = it }
        val user = page.field(getString(R.string.taku_restore_webdav_user)).apply {
            editText.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            editText.imeOptions = EditorInfo.IME_ACTION_NEXT or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }.also { user = it }
        val pass = page.field(getString(R.string.taku_restore_webdav_password)).apply {
            secure = true
            editText.isSaveEnabled = false
            editText.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            editText.imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            editText.setOnEditorActionListener { _, action, _ ->
                (action == EditorInfo.IME_ACTION_DONE).also { if (it) connect() }
            }
        }.also { pass = it }
        page.addFields(url, user, pass)
        page.addText(getString(R.string.taku_restore_webdav_hint)).apply {
            (layoutParams as ViewGroup.MarginLayoutParams).topMargin = page.dp(12)
        }
        page.action.setOnClickListener { connect() }
        model.checking.observe(viewLifecycleOwner) { render() }
        viewLifecycleOwner.lifecycleScope.launch {
            model.webdavConfigState.flowWithLifecycle(viewLifecycleOwner.lifecycle, STARTED).collect { state ->
                when (state) {
                    // Seedvault now checks the folder; StorageActivity reports the result.
                    is WebDavConfigState.Success -> model.onWebDavConfigSuccess(state.properties, state.backend)
                    is WebDavConfigState.Error -> pass.setError(getString(R.string.taku_restore_webdav_error))
                    else -> Unit
                }
                render()
            }
        }
    }

    override fun onDestroyView() {
        page = null
        url = null
        user = null
        pass = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        model.resetWebDavConfig()
        super.onDestroy()
    }

    private val busy get() = model.webdavConfigState.value is WebDavConfigState.Checking || model.checking.value == true

    private fun render() {
        val page = page ?: return
        val busy = busy
        page.busy(busy, R.string.taku_restore_checking, R.string.taku_restore_webdav_connect)
        listOf(url, user, pass).forEach { it?.isEnabled = !busy }
    }

    private fun connect() {
        val url = url ?: return
        val pass = pass ?: return
        if (busy || !isResumed) return
        url.setError(null)
        pass.setError(null)
        val address = webDavAddress(url.editText.text)
        if (address == null) {
            url.setError(getString(R.string.taku_restore_webdav_missing_url))
            url.editText.requestFocus()
            return
        }
        model.onWebDavConfigReceived(address, user?.editText?.text?.toString().orEmpty(), pass.editText.text.toString())
    }

    /** Back cancels a pending test or folder check, then returns to the sources (06.1). */
    private fun leave() {
        if (model.checking.value == true && !model.cancelScan()) return
        model.resetWebDavConfig()
        if (!parentFragmentManager.isStateSaved) parentFragmentManager.popBackStack()
    }
}
