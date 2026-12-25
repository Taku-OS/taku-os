// SPDX-License-Identifier: Apache-2.0
package com.android.settings.password;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.android.settings.R;
import com.android.settings.biometrics.fingerprint.TakuFingerprintUi;
import com.android.settings.biometrics.fingerprint.TakuLayerColors;

/** Secure, setup-only presentation of Settings' existing ConfirmWrong result. */
final class TakuPinDialog extends Dialog {
    private final TakuCredentialUi mUi;
    private final View mScrim;
    private final LinearLayout mCard;

    TakuPinDialog(Activity host, TakuCredentialUi ui, Runnable restart, Runnable retry) {
        super(host, android.R.style.Theme_Material_Light_NoActionBar_Fullscreen);
        mUi = ui;
        Window window = getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND
                | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        window.setHideOverlayWindows(true);
        window.setDecorFitsSystemWindows(false);
        window.setWindowAnimations(0);
        setCanceledOnTouchOutside(false);
        setOnCancelListener(dialog -> retry.run());

        FrameLayout root = new FrameLayout(host);
        root.setFilterTouchesWhenObscured(true);
        mScrim = new View(host);
        mScrim.setBackgroundColor(TakuLayerColors.SCRIM);
        mScrim.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        root.addView(mScrim, -1, -1);
        // Large text can make the card taller than the window. It scrolls, centered otherwise.
        ScrollView scroll = new ScrollView(host);
        scroll.setFillViewport(true);
        FrameLayout center = new FrameLayout(host);
        scroll.addView(center, new FrameLayout.LayoutParams(-1, -2));
        root.addView(scroll, -1, -1);
        mCard = new LinearLayout(host);
        mCard.setOrientation(LinearLayout.VERTICAL);
        int pad = ui.dp(16);
        mCard.setPadding(pad, pad, pad, pad);
        mCard.setBackground(ui.round(TakuLayerColors.SURFACE, 40));
        int width = Math.min(ui.dp(332), host.getResources().getDisplayMetrics().widthPixels - 2 * pad);
        FrameLayout.LayoutParams card = new FrameLayout.LayoutParams(width, -2, Gravity.CENTER);
        card.topMargin = card.bottomMargin = pad;
        center.addView(mCard, card);

        CharSequence heading = host.getText(R.string.taku_password_pin_mismatch);
        TextView title = ui.text(heading, 18, TakuLayerColors.LABEL_PRIMARY, Gravity.CENTER);
        title.setTypeface(android.graphics.Typeface.create(title.getTypeface(), 600, false));
        title.setLetterSpacing(0);
        title.setAccessibilityHeading(true);
        title.setMinHeight(ui.dp(22));
        mCard.addView(title, -1, -2);
        TextView body = ui.text(host.getText(R.string.taku_password_pin_retry_hint),
                16, TakuLayerColors.LABEL_SECONDARY, Gravity.START);
        body.setLineHeight(ui.dp(24));
        body.setPadding(0, pad, 0, pad);
        mCard.addView(body, -1, -2);
        mCard.addView(new TakuFingerprintUi.Actions(host,
                button(R.string.taku_password_new_pin, false, restart),
                button(R.string.taku_password_retry, true, retry)), -1, -2);
        // Accessibility services announce the dialog by its heading, like an AlertDialog.
        setTitle(heading);
        root.setAccessibilityPaneTitle(heading);
        setContentView(root);
    }

    private View button(int label, boolean primary, Runnable callback) {
        TextView button = mUi.text(getContext().getText(label), 16,
                primary ? TakuLayerColors.ON_ACTION_PRIMARY : TakuLayerColors.LABEL_PRIMARY, Gravity.CENTER);
        button.setBackground(mUi.round(primary ? TakuLayerColors.ACTION_PRIMARY : TakuLayerColors.CONTROL, 24));
        button.setTypeface(getContext().getResources().getFont(R.font.taku_fp_medium));
        button.setMinHeight(mUi.dp(40));
        button.setPadding(mUi.dp(16), mUi.dp(8), mUi.dp(16), mUi.dp(8));
        TakuCredentialUi.button(button);
        button.setFilterTouchesWhenObscured(true);
        button.setFocusable(true);
        button.setOnClickListener(v -> {
            if (!isShowing()) return;
            dismiss();
            callback.run();
        });
        return button;
    }

    @Override protected void onStart() {
        super.onStart();
        float blur = mUi.dp(8);
        mUi.setRenderEffect(RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP));
        if (!TakuPinPad.motion(mUi)) return;
        mScrim.setAlpha(0);
        mScrim.animate().alpha(1).setDuration(230)
                .setInterpolator(new PathInterpolator(0, 0, .58f, 1)).start();
        mCard.setAlpha(0);
        mCard.setScaleX(.91f);
        mCard.setScaleY(.91f);
        mCard.animate().alpha(1).scaleX(1).scaleY(1).setDuration(380)
                .setInterpolator(TakuPinPad.EASE).start();
    }

    @Override protected void onStop() {
        mCard.animate().cancel();
        mScrim.animate().cancel();
        mUi.setRenderEffect(null);
        super.onStop();
    }
}
