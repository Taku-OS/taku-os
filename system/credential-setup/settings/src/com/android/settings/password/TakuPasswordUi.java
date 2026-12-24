// SPDX-License-Identifier: Apache-2.0
package com.android.settings.password;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import static android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM;

import android.app.Activity;
import android.text.TextUtils;
import android.text.method.PasswordTransformationMethod;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.android.settings.R;
import com.android.settings.biometrics.fingerprint.TakuLayerColors;

/**
 * Presentation only. The editor, both credentials, policy, validation and persistence stay in
 * ChooseLockPasswordFragment. The inactive password row never receives a copy of either input.
 */
final class TakuPasswordUi {
    private final Activity mHost;
    private final TakuCredentialUi mUi;
    private final EditText mEntry;
    private final ViewGroup mOwner;
    private final ViewGroup.LayoutParams mOriginalLayout;
    private final int mIndex;
    private final Runnable mNext;
    private final Runnable mRestart;
    private final TakuPinPad mPad;
    private final boolean mAddedImeFlag;
    private final TextView mRules;
    private TextView mInactive;
    private TakuPinDialog mDialog;
    private boolean mActive;
    private boolean mSaving;
    private boolean mConfirm;
    private boolean mWrong;
    private boolean mEnabled;

    static TakuPasswordUi attach(Activity host, View root, EditText entry, boolean alpha,
            Runnable next, Runnable restart) {
        if (!(entry.getParent() instanceof ViewGroup)) return null;
        TakuCredentialUi ui = TakuCredentialUi.attach(host, root);
        if (ui == null) return null;
        return new TakuPasswordUi(host, ui, entry, alpha, next, restart);
    }

    private TakuPasswordUi(Activity host, TakuCredentialUi ui, EditText entry, boolean alpha,
            Runnable next, Runnable restart) {
        mHost = host;
        mUi = ui;
        mEntry = entry;
        mNext = next;
        mRestart = restart;
        mOwner = (ViewGroup) entry.getParent();
        mOriginalLayout = entry.getLayoutParams();
        mIndex = mOwner.indexOfChild(entry);
        // Settings requests focus before attach. Suppress even pending IME requests for the
        // lifetime of the PIN pad, while keeping the native editor eligible for key events.
        mAddedImeFlag = !alpha
                && (host.getWindow().getAttributes().flags & FLAG_ALT_FOCUSABLE_IM) == 0;
        if (mAddedImeFlag) host.getWindow().addFlags(FLAG_ALT_FOCUSABLE_IM);
        mOwner.removeView(entry);
        entry.setFilterTouchesWhenObscured(true);

        ScrollView policy = new ScrollView(host);
        mRules = ui.text("", 14, TakuLayerColors.LABEL_SECONDARY, alpha ? Gravity.START : Gravity.CENTER_HORIZONTAL);
        mRules.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        policy.addView(mRules, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        policy.setPadding(ui.dp(32), 0, ui.dp(32), 0);
        if (alpha) {
            mPad = null;
            addPasswordRows();
            FrameLayout.LayoutParams content = new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT);
            content.topMargin = ui.dp(129);
            ui.body.addView(policy, content);
        } else {
            mPad = new TakuPinPad(ui, entry, policy);
            ui.body.addView(mPad, MATCH_PARENT, MATCH_PARENT);
        }
    }

    private void addPasswordRows() {
        LinearLayout card = new LinearLayout(mHost);
        card.setBackground(mUi.round(TakuLayerColors.SURFACE, 24));
        card.setPadding(mUi.dp(12), 0, mUi.dp(12), 0);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(MATCH_PARENT, mUi.dp(113));
        lp.setMargins(mUi.dp(16), 0, mUi.dp(16), 0);
        mUi.body.addView(card, lp);
        LinearLayout labels = new LinearLayout(mHost);
        labels.setOrientation(LinearLayout.VERTICAL);
        card.addView(labels, new LinearLayout.LayoutParams(0, MATCH_PARENT, 1f));
        for (int title : new int[] { R.string.taku_password_first, R.string.taku_password_second }) {
            TextView label = mUi.text(mHost.getText(title), 16, TakuLayerColors.LABEL_PRIMARY,
                    Gravity.START | Gravity.CENTER_VERTICAL);
            boolean first = title == R.string.taku_password_first;
            label.setFilterTouchesWhenObscured(true);
            label.setOnClickListener(v -> focusRow(first));
            labels.addView(label, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));
        }

        FrameLayout values = new FrameLayout(mHost);
        card.addView(values, new LinearLayout.LayoutParams(0, MATCH_PARENT, 1f));
        int gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        mInactive = mUi.text("", 16, TakuLayerColors.LABEL_SECONDARY, gravity);
        mInactive.setFilterTouchesWhenObscured(true);
        mInactive.setOnClickListener(v -> focusRow(mConfirm));
        values.addView(mInactive, MATCH_PARENT, mUi.dp(56));
        mEntry.setGravity(gravity);
        mEntry.setBackground(null);
        mEntry.setPadding(0, 0, 0, 0);
        mEntry.setTypeface(mInactive.getTypeface());
        mEntry.setTextSize(16);
        mEntry.setTextColor(TakuLayerColors.LABEL_SECONDARY);
        mEntry.setHintTextColor(TakuLayerColors.LABEL_SECONDARY);
        mEntry.setTransformationMethod(new PasswordTransformationMethod() {
            // Never temporarily reveal the last typed character in the wizard.
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
        });
        values.addView(mEntry, MATCH_PARENT, mUi.dp(56));

        View divider = new View(mHost);
        divider.setBackgroundColor(TakuLayerColors.SEPARATOR);
        FrameLayout.LayoutParams border = new FrameLayout.LayoutParams(MATCH_PARENT, mUi.dp(1));
        border.setMargins(mUi.dp(28), mUi.dp(56), mUi.dp(28), 0);
        mUi.body.addView(divider, border);
    }

    private void focusRow(boolean first) {
        if (!mActive || mSaving) return;
        if (first && mConfirm) {
            mRestart.run();
        } else if (!first && !mConfirm && mEnabled) {
            mNext.run();
        }
        mEntry.requestFocus();
        mHost.getSystemService(InputMethodManager.class).showSoftInput(mEntry, 0);
    }

    private void position(View view, boolean second) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) view.getLayoutParams();
        int offset = second ? mUi.dp(57) : 0;
        if (lp.topMargin == offset) return;
        lp.topMargin = offset;
        view.setLayoutParams(lp);
    }

    void render(boolean confirm, boolean wrong, boolean canInput, boolean enabled, String[] messages) {
        boolean pin = mPad != null;
        mConfirm = confirm;
        mWrong = wrong;
        mEnabled = mActive && !mSaving && canInput && (enabled || wrong);
        int title;
        int hint;
        if (pin) {
            title = confirm ? R.string.taku_password_confirm_pin : R.string.taku_password_choose_pin;
            hint = confirm ? R.string.taku_password_pin_again : R.string.taku_password_pin_hint;
            mPad.setInputEnabled(mActive && !mSaving && canInput && !wrong);
            if (wrong && mActive && !mSaving && mDialog == null && !mHost.isFinishing()) {
                mDialog = new TakuPinDialog(mHost, mUi, mRestart, this::retry);
                mDialog.show();
            } else if (!wrong) {
                dismissDialog();
            }
        } else {
            title = R.string.taku_password_choose_password;
            hint = wrong ? R.string.taku_password_password_retry_hint
                    : confirm ? R.string.taku_password_password_again
                    : R.string.taku_password_password_hint;
            position(mEntry, confirm);
            position(mInactive, !confirm);
            mEntry.setHint(confirm ? R.string.taku_password_again : R.string.taku_password_enter);
            mEntry.setContentDescription(mHost.getText(confirm
                    ? R.string.taku_password_second : R.string.taku_password_first));
            mInactive.setText(confirm ? "••••••••" : mHost.getText(R.string.taku_password_again));
        }
        mUi.heading(mHost.getText(title), mHost.getText(hint));
        mUi.back(confirm ? v -> {
            if (mActive && !mSaving) mRestart.run();
        } : null);
        mRules.setTextColor(wrong ? TakuLayerColors.PASSWORD_ERROR : TakuLayerColors.LABEL_SECONDARY);
        mRules.setTypeface(mHost.getResources().getFont(wrong ? R.font.taku_fp_medium
                : R.font.taku_fp_regular));
        mRules.setText(wrong && !pin ? mHost.getText(R.string.taku_password_password_mismatch)
                : messages == null ? "" : TextUtils.join("\n", messages));
        updateAction();
    }

    private void updateAction() {
        int label = mWrong && mPad == null ? R.string.taku_password_retry
                : mConfirm ? R.string.taku_password_confirm : R.string.taku_password_next;
        mUi.action(mHost.getText(label), mEnabled, v -> {
            if (!mActive || mSaving || !mEnabled) return;
            if (mWrong) retry();
            else mNext.run();
        });
    }

    private void retry() {
        if (!mActive || mSaving) return;
        mEntry.setText("");
        mEntry.requestFocus();
    }

    void inputChanged(int count) {
        if (mPad != null) mPad.update(count, mActive);
        // The native TextWatcher schedules a fresh policy check before enabling Continue.
        if (mEnabled) {
            mEnabled = false;
            updateAction();
        }
    }

    void saving() {
        mSaving = true;
        mEnabled = false;
        if (mPad != null) mPad.setInputEnabled(false);
        updateAction();
    }

    void resume() {
        mActive = true;
        if (mPad != null) mEntry.requestFocus();
    }

    void pause() {
        mActive = false;
        dismissDialog();
        if (mPad != null) mPad.stopMotion();
    }

    private void dismissDialog() {
        if (mDialog == null) return;
        mDialog.dismiss();
        mDialog = null;
    }

    void detach() {
        pause();
        ((ViewGroup) mEntry.getParent()).removeView(mEntry);
        mOwner.addView(mEntry, mIndex, mOriginalLayout);
        mUi.detach();
        if (mAddedImeFlag) mHost.getWindow().clearFlags(FLAG_ALT_FOCUSABLE_IM);
    }
}
