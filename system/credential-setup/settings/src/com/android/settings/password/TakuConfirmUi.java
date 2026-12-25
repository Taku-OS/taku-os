// SPDX-License-Identifier: Apache-2.0
package com.android.settings.password;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import static android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM;

import android.app.Activity;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.android.internal.widget.LockPatternView;
import com.android.settings.R;
import com.android.settings.biometrics.fingerprint.TakuLayerColors;

/**
 * Setup presentation of ConfirmLockPassword (PIN or password) and ConfirmLockPattern, in the
 * 10.x language: "Confirm your PIN / pattern / password". Presentation only: the fragment keeps
 * the editor or pattern view, verification, the gatekeeper handle, attempt counting, lockout
 * countdown and the result. Its own error text is mirrored, never rewritten.
 */
final class TakuConfirmUi {
    private final Activity mHost;
    private final TakuCredentialUi mUi;
    private final TextView mError;
    private final TextView mNativeError;
    private final TextWatcher mErrorWatcher = new Watcher(this::mirrorError);
    // PIN or password only.
    private EditText mEntry;
    private ViewGroup mOwner;
    private ViewGroup.LayoutParams mOriginalLayout;
    private int mIndex;
    private Runnable mRestoreBox;
    private TakuPinPad mPad;
    private Runnable mNext;
    private boolean mAddedImeFlag;
    private final TextWatcher mInputWatcher = new Watcher(this::inputChanged);
    private boolean mInput = true;
    private boolean mChecking;
    // Pattern only.
    private LockPatternView mGrid;
    private int mSize;

    /** ConfirmLockPasswordFragment: a PIN pad or one password row over the native editor. */
    static TakuConfirmUi password(Activity host, View root, EditText entry, TextView error,
            boolean alpha, Runnable next) {
        if (!(entry.getParent() instanceof ViewGroup) || error == null) return null;
        TakuCredentialUi ui = TakuCredentialUi.attach(host, root);
        if (ui == null) return null;
        TakuConfirmUi confirm = new TakuConfirmUi(host, ui, error);
        confirm.attachEntry(entry, alpha, next);
        return confirm;
    }

    /** ConfirmLockPatternFragment: the native pattern view on the setup card. */
    static TakuConfirmUi pattern(Activity host, View root, LockPatternView grid, int size,
            TextView error) {
        if (size < 3 || size > 6 || !(grid.getParent() instanceof ViewGroup) || error == null) {
            return null;
        }
        TakuCredentialUi ui = TakuCredentialUi.attach(host, root);
        if (ui == null) return null;
        TakuConfirmUi confirm = new TakuConfirmUi(host, ui, error);
        confirm.mGrid = grid;
        confirm.mSize = size;
        LinearLayout column = confirm.column();
        column.addView(TakuPatternUi.board(ui, grid, size), MATCH_PARENT, WRAP_CONTENT);
        column.addView(confirm.mError, MATCH_PARENT, WRAP_CONTENT);
        ui.heading(host.getText(R.string.taku_pattern_confirm_title),
                host.getText(R.string.taku_confirm_pattern_hint));
        ui.action(null, false, null);
        return confirm;
    }

    private TakuConfirmUi(Activity host, TakuCredentialUi ui, TextView error) {
        mHost = host;
        mUi = ui;
        mNativeError = error;
        mError = ui.text("", 14, TakuLayerColors.PASSWORD_ERROR, Gravity.CENTER_HORIZONTAL);
        mError.setTypeface(ui.getResources().getFont(R.font.taku_fp_medium));
        mError.setLineHeight(ui.dp(20));
        mError.setPadding(ui.dp(32), ui.dp(8), ui.dp(32), ui.dp(8));
        mError.setMinHeight(ui.dp(36));
        // Wrong credential, remaining attempts and the lockout countdown are announced.
        mError.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        error.addTextChangedListener(mErrorWatcher);
        mirrorError();
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(mHost);
        column.setOrientation(LinearLayout.VERTICAL);
        mUi.body.addView(column, MATCH_PARENT, WRAP_CONTENT);
        return column;
    }

    private void attachEntry(EditText entry, boolean alpha, Runnable next) {
        mEntry = entry;
        mNext = next;
        mOwner = (ViewGroup) entry.getParent();
        mOriginalLayout = entry.getLayoutParams();
        mIndex = mOwner.indexOfChild(entry);
        mAddedImeFlag = !alpha
                && (mHost.getWindow().getAttributes().flags & FLAG_ALT_FOCUSABLE_IM) == 0;
        if (mAddedImeFlag) mHost.getWindow().addFlags(FLAG_ALT_FOCUSABLE_IM);
        mRestoreBox = TakuPasswordUi.suspendBox(entry);
        mOwner.removeView(entry);
        entry.setFilterTouchesWhenObscured(true);
        if (alpha) {
            LinearLayout column = column();
            TakuPasswordUi.Card card = new TakuPasswordUi.Card(mUi,
                    mHost.getText(R.string.taku_password_first));
            TakuPasswordUi.styleEntry(mUi, entry);
            entry.setHint(R.string.taku_password_enter);
            card.addValue(entry);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
            lp.setMargins(mUi.dp(16), 0, mUi.dp(16), 0);
            column.addView(card, lp);
            column.addView(mError, MATCH_PARENT, WRAP_CONTENT);
            mUi.heading(mHost.getText(R.string.taku_confirm_password),
                    mHost.getText(R.string.taku_confirm_password_hint));
        } else {
            mPad = new TakuPinPad(mUi, entry, mError, mHost.getText(R.string.taku_password_pin_field));
            mUi.body.addView(mPad, MATCH_PARENT, MATCH_PARENT);
            mUi.heading(mHost.getText(R.string.taku_password_confirm_pin),
                    mHost.getText(R.string.taku_confirm_pin_hint));
        }
        entry.addTextChangedListener(mInputWatcher);
        inputChanged();
    }

    private void mirrorError() {
        CharSequence message = mNativeError.getText();
        if (TextUtils.isEmpty(message)) message = "";
        if (!TextUtils.equals(message, mError.getText())) mError.setText(message);
    }

    private void inputChanged() {
        if (mEntry == null) return;
        int length = mEntry.length();
        boolean ready = mInput && !mChecking && length > 0;
        if (mPad != null) {
            mPad.setInputEnabled(mInput && !mChecking);
            mPad.update(length, true);
        }
        mUi.action(mHost.getText(R.string.taku_password_next), ready, v -> {
            if (mInput && !mChecking && mEntry.length() > 0 && !mHost.isFinishing()) mNext.run();
        });
    }

    /** ConfirmLockPassword.updatePasswordEntry: lockout or remote validation disables input. */
    void inputEnabled(boolean enabled) {
        mInput = enabled;
        inputChanged();
    }

    /** A verification is pending. Settings disables its input filter meanwhile. */
    void checking(boolean pending) {
        mChecking = pending;
        inputChanged();
    }

    /** ConfirmLockPattern.updateStage: wrong pattern and lockout use the error colors. */
    void patternStage(boolean wrong, boolean lockedOut) {
        if (mGrid == null) return;
        TakuPatternUi.colors(mGrid, mSize, wrong);
        mGrid.setAlpha(lockedOut ? .36f : 1f);
    }

    void detach() {
        mNativeError.removeTextChangedListener(mErrorWatcher);
        if (mEntry != null) {
            mEntry.removeTextChangedListener(mInputWatcher);
            if (mPad != null) mPad.stopMotion();
            ((ViewGroup) mEntry.getParent()).removeView(mEntry);
            mOwner.addView(mEntry, mIndex, mOriginalLayout);
            mRestoreBox.run();
            if (mAddedImeFlag) mHost.getWindow().clearFlags(FLAG_ALT_FOCUSABLE_IM);
        }
        mUi.detach();
    }

    /** Reacts to a change. Never reads or keeps the edited text itself. */
    private static final class Watcher implements TextWatcher {
        private final Runnable mChanged;

        Watcher(Runnable changed) {
            mChanged = changed;
        }

        @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

        @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}

        @Override public void afterTextChanged(Editable s) {
            mChanged.run();
        }
    }
}
