// SPDX-License-Identifier: Apache-2.0
package com.android.settings.password;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import static android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM;

import android.app.Activity;
import android.graphics.Color;
import android.text.TextUtils;
import android.text.method.PasswordTransformationMethod;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.android.settings.R;
import com.android.settings.biometrics.fingerprint.TakuLayerColors;
import com.google.android.material.textfield.TextInputLayout;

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
    private final Runnable mRestoreBox;
    private final Runnable mNext;
    private final Runnable mRestart;
    private final TakuPinPad mPad;
    private final boolean mAddedImeFlag;
    private final TextView mRules;
    private Card mCard;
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
        mRestoreBox = suspendBox(entry);
        mOwner.removeView(entry);
        entry.setFilterTouchesWhenObscured(true);

        mRules = rules(ui, alpha ? Gravity.START : Gravity.CENTER_HORIZONTAL);
        if (alpha) {
            mPad = null;
            addPasswordRows();
        } else {
            mPad = new TakuPinPad(ui, entry, mRules, host.getText(R.string.taku_password_pin_field));
            ui.body.addView(mPad, MATCH_PARENT, MATCH_PARENT);
        }
    }

    // Material keeps its EditText reference even after reparenting. Its focus and text
    // callbacks can put the outlined box back on both the PIN dots and the password row.
    static Runnable suspendBox(EditText entry) {
        for (ViewParent parent = entry.getParent(); parent != null; parent = parent.getParent()) {
            if (parent instanceof TextInputLayout box && box.getEditText() == entry) {
                int mode = box.getBoxBackgroundMode();
                box.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_NONE);
                return () -> box.setBoxBackgroundMode(mode);
            }
        }
        return () -> {};
    }

    /** Policy and mismatch text, announced politely when Settings changes it. */
    static TextView rules(TakuCredentialUi ui, int gravity) {
        TextView rules = ui.text("", 14, TakuLayerColors.LABEL_SECONDARY, gravity);
        rules.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        rules.setLineHeight(ui.dp(20));
        rules.setPadding(ui.dp(32), 0, ui.dp(32), 0);
        return rules;
    }

    private void addPasswordRows() {
        LinearLayout column = new LinearLayout(mHost);
        column.setOrientation(LinearLayout.VERTICAL);
        mUi.body.addView(column, MATCH_PARENT, WRAP_CONTENT);
        mCard = new Card(mUi, mHost.getText(R.string.taku_password_first),
                mHost.getText(R.string.taku_password_second));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        lp.setMargins(mUi.dp(16), 0, mUi.dp(16), mUi.dp(16));
        column.addView(mCard, lp);
        column.addView(mRules, MATCH_PARENT, WRAP_CONTENT);
        for (int row = 0; row < 2; row++) {
            boolean first = row == 0;
            mCard.labels[row].setOnClickListener(v -> focusRow(first));
        }
        mInactive = mUi.text("", 16, TakuLayerColors.LABEL_SECONDARY,
                Gravity.END | Gravity.CENTER_VERTICAL);
        mInactive.setFilterTouchesWhenObscured(true);
        mInactive.setOnClickListener(v -> focusRow(mConfirm));
        TakuCredentialUi.button(mInactive);
        mCard.addValue(mInactive);
        styleEntry(mUi, mEntry);
        mCard.addValue(mEntry);
    }

    /** The native editor in a password row: same font, no reveal of the last character. */
    static void styleEntry(TakuCredentialUi ui, EditText entry) {
        entry.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        entry.setTextAlignment(View.TEXT_ALIGNMENT_GRAVITY);
        entry.setBackground(null);
        entry.setDefaultFocusHighlightEnabled(false);
        entry.setPadding(0, 0, 0, 0);
        entry.setTypeface(ui.getResources().getFont(R.font.taku_fp_regular));
        entry.setTextSize(16);
        entry.setTextColor(TakuLayerColors.LABEL_SECONDARY);
        entry.setHintTextColor(TakuLayerColors.LABEL_SECONDARY);
        entry.setTransformationMethod(new PasswordTransformationMethod() {
            // Never temporarily reveal the last typed character in the wizard.
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
        });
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

    void render(boolean confirm, boolean wrong, boolean canInput, boolean enabled, String[] messages,
            boolean pinLengthHint) {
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
            mCard.place(mEntry, confirm ? 1 : 0);
            mCard.place(mInactive, confirm ? 0 : 1);
            mEntry.setHint(confirm ? R.string.taku_password_again : R.string.taku_password_enter);
            mEntry.setContentDescription(mHost.getText(confirm
                    ? R.string.taku_password_second : R.string.taku_password_first));
            mInactive.setText(confirm ? "••••••••" : mHost.getText(R.string.taku_password_again));
            // The mask is not content. Name the inactive row instead of reading bullets aloud.
            mInactive.setContentDescription(mHost.getText(confirm
                    ? R.string.taku_password_first : R.string.taku_password_second));
        }
        mUi.heading(mHost.getText(title), mHost.getText(hint));
        mUi.back(confirm ? v -> {
            if (mActive && !mSaving) mRestart.run();
        } : null);
        // Keep the hint available to TalkBack and reserve its space so the keypad stays put.
        int color = wrong ? TakuLayerColors.PASSWORD_ERROR : TakuLayerColors.LABEL_SECONDARY;
        mRules.setTextColor(pinLengthHint ? Color.TRANSPARENT : color);
        mRules.setTypeface(mHost.getResources().getFont(wrong ? R.font.taku_fp_medium
                : R.font.taku_fp_regular));
        // Settings validates on entry, before the user has typed a password.
        boolean emptyPassword = !pin && !confirm && mEntry.length() == 0;
        mRules.setText(wrong && !pin ? mHost.getText(R.string.taku_password_password_mismatch)
                : emptyPassword || messages == null ? "" : TextUtils.join("\n", messages));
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
        if (mPad != null) {
            mPad.update(count, mActive);
        } else if (!mConfirm && count == 0) {
            mRules.setText("");
        }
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
        mRestoreBox.run();
        mUi.detach();
        if (mAddedImeFlag) mHost.getWindow().clearFlags(FLAG_ALT_FOCUSABLE_IM);
    }

    /**
     * Labelled password rows (09.13 to 09.15): the label at the start edge, the value at the end.
     * Rows are at least 56 dp and grow with wrapped text at large font sizes.
     */
    static final class Card extends ViewGroup {
        private final TakuCredentialUi mUi;
        final TextView[] labels;
        private final View mDivider;
        private final java.util.Map<View, Integer> mRows = new java.util.HashMap<>();
        private final int[] mHeights;

        Card(TakuCredentialUi ui, CharSequence... titles) {
            super(ui.getContext());
            mUi = ui;
            setBackground(ui.round(TakuLayerColors.SURFACE, 24));
            labels = new TextView[titles.length];
            mHeights = new int[titles.length];
            for (int i = 0; i < titles.length; i++) {
                labels[i] = ui.text(titles[i], 16, TakuLayerColors.LABEL_PRIMARY,
                        Gravity.START | Gravity.CENTER_VERTICAL);
                labels[i].setFilterTouchesWhenObscured(true);
                // The editor and the inactive value carry the row name for accessibility.
                labels[i].setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
                labels[i].setFocusable(false);
                addView(labels[i]);
            }
            mDivider = new View(ui.getContext());
            mDivider.setBackgroundColor(TakuLayerColors.SEPARATOR);
            mDivider.setVisibility(titles.length > 1 ? VISIBLE : GONE);
            addView(mDivider);
        }

        void addValue(View value) {
            mRows.put(value, 0);
            addView(value);
        }

        void place(View value, int row) {
            if (Integer.valueOf(row).equals(mRows.get(value))) return;
            mRows.put(value, row);
            requestLayout();
        }

        @Override protected void onMeasure(int ws, int hs) {
            int width = MeasureSpec.getSize(ws);
            int column = Math.max(0, (width - 2 * mUi.dp(12) - mUi.dp(8)) / 2);
            int exact = MeasureSpec.makeMeasureSpec(column, MeasureSpec.EXACTLY);
            int free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
            int total = 0;
            for (int row = 0; row < labels.length; row++) {
                labels[row].measure(exact, free);
                int tallest = labels[row].getMeasuredHeight();
                for (java.util.Map.Entry<View, Integer> value : mRows.entrySet()) {
                    if (value.getValue() != row) continue;
                    value.getKey().measure(exact, free);
                    tallest = Math.max(tallest, value.getKey().getMeasuredHeight());
                }
                mHeights[row] = Math.max(mUi.dp(56), tallest + mUi.dp(16));
                int rowSpec = MeasureSpec.makeMeasureSpec(mHeights[row], MeasureSpec.EXACTLY);
                labels[row].measure(exact, rowSpec);
                for (java.util.Map.Entry<View, Integer> value : mRows.entrySet()) {
                    if (value.getValue() == row) value.getKey().measure(exact, rowSpec);
                }
                total += mHeights[row];
            }
            mDivider.measure(MeasureSpec.makeMeasureSpec(Math.max(0, width - 2 * mUi.dp(12)),
                    MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(mUi.dp(1), MeasureSpec.EXACTLY));
            setMeasuredDimension(width, total + (labels.length > 1 ? mUi.dp(1) : 0));
        }

        private int top(int row) {
            int y = 0;
            for (int i = 0; i < row; i++) y += mHeights[i] + mUi.dp(1);
            return y;
        }

        private void put(View view, boolean start, int y) {
            boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            int w = view.getMeasuredWidth();
            int x = start != rtl ? mUi.dp(12) : getWidth() - mUi.dp(12) - w;
            view.layout(x, y, x + w, y + view.getMeasuredHeight());
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            for (int row = 0; row < labels.length; row++) put(labels[row], true, top(row));
            for (java.util.Map.Entry<View, Integer> value : mRows.entrySet()) {
                put(value.getKey(), false, top(value.getValue()));
            }
            if (labels.length > 1) {
                int y = mHeights[0];
                mDivider.layout(mUi.dp(12), y, getWidth() - mUi.dp(12), y + mUi.dp(1));
            }
        }
    }
}
