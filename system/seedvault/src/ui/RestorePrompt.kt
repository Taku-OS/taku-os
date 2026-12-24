// SPDX-License-Identifier: Apache-2.0
package com.stevesoltys.seedvault.ui

import android.animation.ValueAnimator
import android.app.Dialog
import android.content.DialogInterface
import android.os.Bundle
import android.text.SpannableString
import android.text.style.UnderlineSpan
import android.view.View
import android.widget.TextView
import com.stevesoltys.seedvault.R
import org.agentos.design.TakuTheme
import org.agentos.design.TakuText
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.LifecycleOwner
import org.agentos.design.TakuDialog
import org.agentos.design.TakuPalette

/** Dialog arguments survive rotation. Never place credentials, URIs or exceptions in the prompt. */
internal class RestorePrompt : DialogFragment() {
    private var motion: ValueAnimator? = null
    private var answered = false

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val args = requireArguments()
        val negative = args.getInt("negative")
        val dismissible = args.getBoolean("dismissible")
        // A result prompt ignores outside taps but still answers Back.
        isCancelable = dismissible || args.getBoolean("backable")
        return TakuDialog(requireContext().setupContext(), TakuPalette.WHITE_A92).apply {
            setCanceledOnTouchOutside(dismissible)
            window?.setWindowAnimations(0)
            // Keep a single primary action on completion, without hiding package warnings.
            val details = negative == R.string.taku_restore_details
            val body = args.getString("body").orEmpty()
            val warning = if (details) TextView(context).apply {
                val link = getString(negative)
                text = SpannableString("$body $link").apply {
                    setSpan(UnderlineSpan(), length - link.length, length, 0)
                }
                TakuTheme.text(this, TakuText.BODY_16_24, TakuTheme.colors(context).labelsSecondary)
                filterTouchesWhenObscured = true
                setOnClickListener { answer(false) }
            } else null
            setContent(
                getString(args.getInt("title")), body.takeUnless { details },
                if (negative == 0) "" else getString(negative),
                getString(args.getInt("positive")), Runnable { answer(true) }, body = warning,
            )
            if (negative == 0 || details) cancelButton.visibility = View.GONE
            cancelButton.setOnClickListener { answer(false) }
            confirmButton.filterTouchesWhenObscured = true
            cancelButton.filterTouchesWhenObscured = true
        }
    }

    private fun answer(yes: Boolean, back: Boolean = false) {
        if (answered || !isAdded || parentFragmentManager.isStateSaved) return
        answered = true
        val manager = parentFragmentManager
        dismiss()
        manager.setFragmentResult(KEY, bundleOf(
            "kind" to requireArguments().getInt("title"), "yes" to yes,
            "token" to requireArguments().getLong("token"), "back" to back,
        ))
    }

    override fun onCancel(dialog: DialogInterface) {
        answer(false, back = true)
    }

    override fun onStart() {
        super.onStart()
        val window = dialog?.window ?: return
        val panel = window.findViewById<View>(android.R.id.content) ?: return
        val ease = PathInterpolator(.2f, .78f, .15f, 1f)
        val dim = PathInterpolator(0f, 0f, .58f, 1f)
        fun apply(t: Float) {
            val p = ease.getInterpolation(t)
            window.setDimAmount(.48f * dim.getInterpolation((t * 380 / 230).coerceAtMost(1f)))
            panel.alpha = p
            panel.scaleX = .91f + .09f * p
            panel.scaleY = panel.scaleX
        }
        if (!ValueAnimator.areAnimatorsEnabled() || motion != null) {
            apply(1f)
            return
        }
        apply(0f)
        motion = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 380
            interpolator = LinearInterpolator()
            addUpdateListener { apply(it.animatedFraction) }
            start()
        }
    }

    override fun onStop() {
        motion?.cancel()
        super.onStop()
    }

    override fun onDestroyView() {
        motion?.cancel()
        motion = null
        super.onDestroyView()
    }

    companion object {
        private const val KEY = "taku.restore.prompt"

        /** Back or an outside tap answers no, unless [back] handles Back for that prompt. */
        fun listen(manager: FragmentManager, owner: LifecycleOwner,
            back: ((Int) -> Unit)? = null, reply: (Int, Boolean, Long) -> Unit) {
            manager.setFragmentResultListener(KEY, owner) { _, result ->
                val kind = result.getInt("kind")
                if (back != null && result.getBoolean("back")) back(kind)
                else reply(kind, result.getBoolean("yes"), result.getLong("token"))
            }
        }

        /** [backable] lets Back answer a prompt that ignores outside taps. */
        fun open(manager: FragmentManager, title: Int, body: String, negative: Int, positive: Int,
            dismissible: Boolean = true, token: Long = 0, backable: Boolean = false) {
            if (manager.isStateSaved || manager.findFragmentByTag(KEY) != null) return
            RestorePrompt().apply {
                arguments = bundleOf("title" to title, "body" to body, "negative" to negative,
                    "positive" to positive, "dismissible" to dismissible, "token" to token,
                    "backable" to backable)
            }.show(manager, KEY)
        }

        /** Close an open [title] prompt without an answer, for example when a result replaces it. */
        fun close(manager: FragmentManager, title: Int) {
            val prompt = manager.findFragmentByTag(KEY) as? RestorePrompt ?: return
            if (!manager.isStateSaved && prompt.arguments?.getInt("title") == title) {
                prompt.answered = true
                prompt.dismissNow()
            }
        }
    }
}
