// SPDX-License-Identifier: Apache-2.0
package com.stevesoltys.seedvault.ui.recoverycode

import android.app.KeyguardManager
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat.getMainExecutor
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.ViewModel
import cash.z.ecc.android.bip39.Mnemonics
import cash.z.ecc.android.bip39.Mnemonics.ChecksumException
import cash.z.ecc.android.bip39.Mnemonics.InvalidWordException
import com.stevesoltys.seedvault.R
import com.stevesoltys.seedvault.ui.RestorePage
import org.agentos.design.TakuColors
import org.agentos.design.TakuTextField
import org.koin.androidx.viewmodel.ext.android.activityViewModel
import java.util.Locale

/** Typed words survive rotation in memory only, never in saved instance state. */
internal class RecoveryCodeDraft : ViewModel() {
    val words = Array(WORD_NUM) { "" }
}

/**
 * Setup restore 12-word entry. It stores the code exactly as [RecoveryCodeInputFragment] does
 * (lock-screen confirmation first when the phone already has a secure lock). The window keeps
 * FLAG_SECURE from [RecoveryCodeActivity].
 */
internal class SetupRecoveryCodeFragment : Fragment() {
    private val viewModel: RecoveryCodeViewModel by activityViewModel()
    private val draft: RecoveryCodeDraft by viewModels()
    private val fields = ArrayList<TakuTextField>(WORD_NUM)
    private var error: TextView? = null
    private val words by lazy { Mnemonics.getCachedWords(Locale.ENGLISH.language) }
    private val known by lazy { words.toHashSet() }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?) =
        RestorePage(requireActivity() as AppCompatActivity, title = R.string.taku_restore_code_title,
            intro = getString(R.string.taku_restore_code_intro), list = false) { leave() }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner) { leave() }
        val page = view as RestorePage
        fields.clear()
        val rows = (0 until WORD_NUM step 2).map { first ->
            LinearLayout(page.context).apply {
                orientation = LinearLayout.HORIZONTAL
                for (i in first..first + 1) {
                    addView(word(page, i), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (i > first) marginStart = page.dp(12)
                    })
                }
            }
        }
        page.addFields(*rows.toTypedArray())
        error = page.addText("", TakuColors.LIGHT.labelsDestructive).apply {
            (layoutParams as ViewGroup.MarginLayoutParams).topMargin = page.dp(12)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        page.action.setText(R.string.taku_restore_continue)
        page.action.setOnClickListener { done() }
    }

    override fun onDestroyView() {
        fields.clear()
        error = null
        super.onDestroyView()
    }

    private fun word(page: RestorePage, i: Int) = page.field(getString(R.string.taku_restore_code_word, i + 1)).apply {
        val edit = editText
        edit.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        val action = if (i == WORD_NUM - 1) EditorInfo.IME_ACTION_DONE
            else EditorInfo.IME_ACTION_NEXT or EditorInfo.IME_FLAG_NAVIGATE_NEXT
        edit.imeOptions = action or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        edit.isSaveEnabled = false
        edit.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        edit.setText(draft.words[i])
        edit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                draft.words[i] = s?.toString().orEmpty()
                setError(null)
                error?.visibility = View.GONE
            }
        })
        edit.setOnFocusChangeListener { _, focused -> if (!focused) complete(this) }
        if (i == WORD_NUM - 1) edit.setOnEditorActionListener { _, action, _ ->
            (action == EditorInfo.IME_ACTION_DONE).also { if (it) done() }
        }
        fields.add(this)
    }

    /** Expand an unambiguous prefix, as upstream's autocomplete list would. */
    private fun complete(field: TakuTextField) {
        val typed = SetupRecoveryWords.normalize(field.editText.text)
        val word = SetupRecoveryWords.complete(typed, words)
        if (word != typed) field.editText.setText(word)
    }

    private fun done() {
        if (!isResumed || fields.size != WORD_NUM) return
        fields.forEach { complete(it) }
        val input = fields.map { SetupRecoveryWords.normalize(it.editText.text) }
        SetupRecoveryWords.firstProblem(input, known)?.let { (i, problem) ->
            show(i, if (problem == SetupRecoveryWords.Problem.EMPTY) R.string.taku_restore_code_empty
                else R.string.taku_restore_code_invalid)
            return
        }
        try {
            viewModel.validateCode(input)
        } catch (e: ChecksumException) {
            error?.apply {
                setText(R.string.taku_restore_code_checksum)
                visibility = View.VISIBLE
            }
            return
        } catch (e: InvalidWordException) {
            show(input.indexOfFirst { it !in known }.coerceAtLeast(0), R.string.taku_restore_code_invalid)
            return
        }
        val keyguard = requireContext().getSystemService(KeyguardManager::class.java)
        if (keyguard?.isDeviceSecure == true) storeAfterAuth(input) else viewModel.storeNewCode(input)
    }

    private fun show(i: Int, message: Int) {
        fields[i].setError(getString(message))
        fields[i].editText.requestFocus()
    }

    /** Same confirmation as upstream: Android's own lock-screen prompt guards a new key. */
    private fun storeAfterAuth(input: List<CharSequence>) {
        val context = requireContext()
        val prompt = BiometricPrompt.Builder(context)
            .setConfirmationRequired(true)
            .setTitle(getString(R.string.recovery_code_auth_title))
            .setDescription(getString(R.string.recovery_code_auth_description))
            .setAllowedAuthenticators(DEVICE_CREDENTIAL or BIOMETRIC_STRONG)
            .build()
        prompt.authenticate(CancellationSignal(), getMainExecutor(context),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                    viewModel.storeNewCode(input)
                }
            })
    }

    /** Back returns to the wizard (06) without a code, as upstream's restore code entry does. */
    private fun leave() {
        requireActivity().finishAfterTransition()
    }
}
