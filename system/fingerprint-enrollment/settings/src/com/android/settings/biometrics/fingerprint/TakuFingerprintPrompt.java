// SPDX-License-Identifier: Apache-2.0
package com.android.settings.biometrics.fingerprint;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.android.settings.R;

/** Recoverable help stays in the host window so showing it does not interrupt enrollment. */
final class TakuFingerprintPrompt extends FrameLayout {
    private final View mScrim;
    private final LinearLayout mPanel;

    TakuFingerprintPrompt(Activity host, int title, CharSequence message, Runnable later,
            Runnable retry) {
        this(host, host.getText(title), message, host.getText(R.string.taku_fp_later), later,
                host.getText(R.string.taku_fp_retry), retry);
    }

    /** A secondary action is optional: null shows only the primary one. */
    TakuFingerprintPrompt(Activity host, CharSequence title, CharSequence message,
            CharSequence laterLabel, Runnable later, CharSequence retryLabel, Runnable retry) {
        super(host);
        setClickable(true);
        setFilterTouchesWhenObscured(true);
        setAccessibilityPaneTitle(title);
        mScrim = new View(host);
        mScrim.setBackgroundColor(TakuLayerColors.SCRIM);
        mScrim.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(mScrim, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
        // Large text can make the panel taller than the window: it scrolls, centered otherwise.
        android.widget.ScrollView scroll = new android.widget.ScrollView(host);
        scroll.setFillViewport(true);
        FrameLayout center = new FrameLayout(host);
        scroll.addView(center, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        addView(scroll, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);

        int pad = dp(16);
        mPanel = new LinearLayout(host);
        mPanel.setOrientation(LinearLayout.VERTICAL);
        mPanel.setPadding(pad, pad, pad, pad);
        mPanel.setBackground(TakuFingerprintUi.pill(host, TakuLayerColors.SURFACE, 40));
        int width = Math.min(dp(332), getResources().getDisplayMetrics().widthPixels - 2 * pad);
        LayoutParams panel = new LayoutParams(width, LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        panel.topMargin = panel.bottomMargin = pad;
        center.addView(mPanel, panel);
        TextView heading = TakuFingerprintUi.text(host, 18, R.font.taku_fp_medium, TakuLayerColors.LABEL_PRIMARY);
        heading.setGravity(Gravity.CENTER);
        heading.setAccessibilityHeading(true);
        heading.setText(title);
        heading.setMinHeight(dp(22));
        mPanel.addView(heading, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);

        TextView body = TakuFingerprintUi.text(host, 16, R.font.taku_fp_regular, TakuLayerColors.LABEL_SECONDARY);
        body.setText(message);
        body.setLetterSpacing(-.01f);
        body.setLineHeight(dp(24));
        body.setPadding(0, pad, 0, pad);
        mPanel.addView(body, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        TextView again = TakuFingerprintUi.button(host, true, 40);
        again.setText(retryLabel);
        again.setOnClickListener(v -> retry.run());
        if (laterLabel == null) {
            mPanel.addView(again, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
            again.requestFocus();
            return;
        }
        TextView cancel = TakuFingerprintUi.button(host, false, 40);
        cancel.setText(laterLabel);
        cancel.setOnClickListener(v -> later.run());
        mPanel.addView(new TakuFingerprintUi.Actions(host, cancel, again),
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        cancel.requestFocus();
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!TakuFingerprintArt.motion(getContext())) return;
        mScrim.setAlpha(0);
        mScrim.animate().alpha(1).setDuration(230).setInterpolator(TakuFingerprintArt.OUT).start();
        mPanel.setAlpha(0);
        mPanel.setScaleX(.91f);
        mPanel.setScaleY(.91f);
        mPanel.animate().alpha(1).scaleX(1).scaleY(1).setDuration(380)
                .setInterpolator(TakuFingerprintArt.EASE).start();
    }

    @Override protected void onDetachedFromWindow() {
        mScrim.animate().cancel();
        mPanel.animate().cancel();
        super.onDetachedFromWindow();
    }

    static Dialog unavailable(Activity host, Runnable later, Runnable retry) {
        return dialog(host, host.getText(R.string.taku_fp_error_title),
                host.getText(R.string.taku_fp_error_body), host.getText(R.string.taku_fp_later),
                later, host.getText(R.string.taku_fp_retry), retry);
    }

    /** Settings' other enrollment errors with their own title, message, labels and results. */
    static Dialog dialog(Activity host, CharSequence title, CharSequence message,
            CharSequence laterLabel, Runnable later, CharSequence retryLabel, Runnable retry) {
        Dialog dialog = new Dialog(host, android.R.style.Theme_Material_Light_NoActionBar_Fullscreen);
        Window window = dialog.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND
                | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        window.setDecorFitsSystemWindows(false);
        window.setWindowAnimations(0);
        dialog.setCanceledOnTouchOutside(false);
        // Accessibility services announce the dialog by its heading.
        dialog.setTitle(title);
        dialog.setContentView(new TakuFingerprintPrompt(host, title, message, laterLabel, later,
                retryLabel, retry));
        return dialog;
    }
}
