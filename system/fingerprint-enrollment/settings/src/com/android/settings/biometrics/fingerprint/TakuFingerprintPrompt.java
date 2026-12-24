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
        super(host);
        setClickable(true);
        setFilterTouchesWhenObscured(true);
        setAccessibilityPaneTitle(host.getText(title));
        mScrim = new View(host);
        mScrim.setBackgroundColor(TakuLayerColors.SCRIM);
        addView(mScrim, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);

        int pad = dp(16);
        mPanel = new LinearLayout(host);
        mPanel.setOrientation(LinearLayout.VERTICAL);
        mPanel.setPadding(pad, pad, pad, pad);
        mPanel.setBackground(TakuFingerprintUi.pill(host, TakuLayerColors.SURFACE, 40));
        int width = Math.min(dp(332), getResources().getDisplayMetrics().widthPixels - 2 * pad);
        addView(mPanel, new LayoutParams(width, LayoutParams.WRAP_CONTENT, Gravity.CENTER));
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
        LinearLayout buttons = new LinearLayout(host);
        mPanel.addView(buttons, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        TextView cancel = TakuFingerprintUi.button(host, false, 40);
        cancel.setText(R.string.taku_fp_later);
        cancel.setOnClickListener(v -> later.run());
        TextView again = TakuFingerprintUi.button(host, true, 40);
        again.setText(R.string.taku_fp_retry);
        again.setOnClickListener(v -> retry.run());
        buttons.addView(cancel, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        buttons.addView(new View(host), dp(8), 1);
        buttons.addView(again, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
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
        Dialog dialog = new Dialog(host, android.R.style.Theme_Material_Light_NoActionBar_Fullscreen);
        Window window = dialog.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND
                | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        window.setDecorFitsSystemWindows(false);
        window.setWindowAnimations(0);
        dialog.setCanceledOnTouchOutside(false);
        dialog.setContentView(new TakuFingerprintPrompt(host, R.string.taku_fp_error_title,
                host.getText(R.string.taku_fp_error_body), later, retry));
        return dialog;
    }
}
