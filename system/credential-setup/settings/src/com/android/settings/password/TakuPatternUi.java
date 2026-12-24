/*
 * Copyright (C) 2026 Taku
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.settings.password;

import android.app.Activity;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.android.internal.widget.LockPatternView;
import com.android.settings.R;
import com.android.settings.biometrics.fingerprint.TakuLayerColors;
import com.android.settings.password.ChooseLockPattern.ChooseLockPatternFragment.Stage;

/** Setup presentation only. The framework view owns input, the fragment owns every credential. */
final class TakuPatternUi {
    // LockPatternView overwrites paint alpha. Precompose Figma’s 92% black on the light card.
    private static final int INK = TakuLayerColors.PATTERN_INK;
    private static final int DENSE_GRID_INK = TakuLayerColors.PATTERN_DENSE_INK;
    private static final int SELECTED = TakuLayerColors.PATTERN_SELECTED;
    private static final int ERROR = TakuLayerColors.PATTERN_ERROR;

    private final TakuCredentialUi mUi;
    private final LockPatternView mGrid;
    private final int mSize;
    private final View.OnClickListener mNext;
    private final View.OnClickListener mRetry;
    private boolean mConfirming;
    private boolean mDrawing;
    private boolean mSaving;

    static TakuPatternUi attach(Activity host, View root, LockPatternView grid, int size,
            View.OnClickListener next, View.OnClickListener retry) {
        if (size < 3 || size > 6 || grid.isInStealthMode()
                || !(grid.getParent() instanceof ViewGroup)) return null;
        TakuCredentialUi ui = TakuCredentialUi.attach(host, root);
        if (ui == null) return null;
        return new TakuPatternUi(ui, grid, size, next, retry);
    }

    private TakuPatternUi(TakuCredentialUi ui, LockPatternView grid, int size,
            View.OnClickListener next, View.OnClickListener retry) {
        mUi = ui;
        mGrid = grid;
        mSize = size;
        mNext = next;
        mRetry = retry;
        ui.body.addView(board(ui, grid, size));
        colors(false);
    }

    /**
     * Moves the framework view into the setup card. Its own touch, hover and explore-by-touch
     * accessibility stay attached; only paint sizes and colors change.
     */
    static View board(TakuCredentialUi ui, LockPatternView grid, int size) {
        ((ViewGroup) grid.getParent()).removeView(grid);
        grid.setPadding(0, 0, 0, 0);
        grid.setBackground(ui.round(TakuLayerColors.PATTERN_GRID, 32));
        grid.setPathWidth(ui.dp(3));
        int diameter = ui.dp(size == 3 ? 12 : 11);
        grid.setDotSizes(diameter, diameter);
        grid.setColors(SELECTED, SELECTED, ERROR);
        colors(grid, size, false);
        // The grid never mirrors: cells and their order are the same in every language.
        grid.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);

        // Constrain the original input view itself, so hit testing follows its measured square.
        // At most 312 dp; never below 240 dp (or the width): a short window scrolls instead.
        FrameLayout board = new FrameLayout(ui.getContext()) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int width = MeasureSpec.getSize(widthSpec);
                boolean free = MeasureSpec.getMode(heightSpec) == MeasureSpec.UNSPECIFIED;
                int height = free ? 0 : MeasureSpec.getSize(heightSpec);
                int max = Math.min(ui.dp(312), Math.max(0, width - ui.dp(32)));
                int side = free ? Math.min(max, ui.dp(240))
                        : Math.max(Math.min(max, ui.dp(240)), Math.min(max, height));
                LayoutParams lp = (LayoutParams) grid.getLayoutParams();
                lp.width = lp.height = side;
                lp.topMargin = free ? 0 : Math.max(0, Math.min(ui.dp(39), height - side));
                super.onMeasure(widthSpec, free ? MeasureSpec.makeMeasureSpec(side,
                        MeasureSpec.EXACTLY) : heightSpec);
            }

            @Override public boolean onInterceptTouchEvent(android.view.MotionEvent event) {
                // A stroke that starts on the grid belongs to the grid, never to the page scroll.
                if (event.getActionMasked() == android.view.MotionEvent.ACTION_DOWN
                        && event.getX() >= grid.getLeft() && event.getX() < grid.getRight()
                        && event.getY() >= grid.getTop() && event.getY() < grid.getBottom()) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                return false;
            }
        };
        board.addView(grid, new FrameLayout.LayoutParams(0, 0,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        return board;
    }

    static void colors(LockPatternView grid, int size, boolean error) {
        grid.setDotColors(size == 3 ? INK : DENSE_GRID_INK, error ? ERROR : SELECTED);
    }

    private void colors(boolean error) {
        colors(mGrid, mSize, error);
    }

    private String label(int id, Object... args) {
        return mUi.getResources().getString(id, args);
    }

    private void show(int title, String hint, int action, boolean enabled, View.OnClickListener click) {
        mUi.heading(label(title), hint);
        mUi.action(label(action), enabled && !mSaving, click);
    }

    private void prompt() {
        if (mConfirming) {
            show(R.string.taku_pattern_confirm_title, label(R.string.taku_pattern_confirm_hint),
                    R.string.taku_pattern_confirm, false, null);
        } else {
            show(R.string.taku_pattern_choose, mSize == 3 ? label(R.string.taku_pattern_draw_hint)
                    : label(R.string.taku_pattern_grid_hint, mSize),
                    R.string.taku_pattern_continue, false, null);
        }
    }

    void drawing(boolean clickMode) {
        mDrawing = true;
        mUi.back(null);
        colors(false);
        // Only the framework's tap-input path needs an explicit action while entering a pattern.
        show(R.string.taku_pattern_drawing, label(R.string.taku_pattern_draw_hint),
                mConfirming ? R.string.taku_pattern_confirm : R.string.taku_pattern_continue,
                clickMode, mNext);
    }

    void cleared() {
        if (!mDrawing) return;
        mDrawing = false;
        prompt();
    }

    void stage(Stage stage, boolean clickMode) {
        mDrawing = false;
        mConfirming = stage == Stage.NeedToConfirm || stage == Stage.ConfirmWrong
                || stage == Stage.ChoiceConfirmed;
        boolean error = stage == Stage.ChoiceTooShort || stage == Stage.ConfirmWrong;
        colors(error);
        mUi.back(stage == Stage.FirstChoiceValid || error ? mRetry : null);
        switch (stage) {
            case Introduction:
            case NeedToConfirm:
                prompt();
                break;
            case ChoiceTooShort:
                show(R.string.taku_pattern_short, label(R.string.taku_pattern_short_hint),
                        R.string.taku_pattern_retry, true, mRetry);
                break;
            case FirstChoiceValid:
                show(R.string.taku_pattern_recorded, label(R.string.taku_pattern_recorded_hint),
                        R.string.taku_pattern_continue, true, mNext);
                break;
            case ConfirmWrong:
                show(R.string.taku_pattern_mismatch, label(R.string.taku_pattern_mismatch_hint),
                        R.string.taku_pattern_retry, true, mRetry);
                break;
            case ChoiceConfirmed:
                // Keep the explicit, native final confirmation and save worker.
                show(R.string.taku_pattern_confirm_title, label(R.string.taku_pattern_confirm_hint),
                        R.string.taku_pattern_confirm, true, mNext);
                break;
            case HelpScreen:
                show(R.string.taku_pattern_choose, label(R.string.taku_pattern_draw_hint),
                        android.R.string.ok, true, mNext);
                break;
            default:
                // FirstInputInProgress is only present on builds supporting tap input.
                drawing(clickMode);
                break;
        }
    }

    void saving() {
        mSaving = true;
        mUi.action(label(R.string.taku_pattern_confirm), false, null);
    }

    void detach() {
        mUi.detach();
    }
}
