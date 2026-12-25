/*
 * Copyright (C) 2026 Taku
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.settings.password;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.preference.Preference;

import com.android.settings.R;
import com.android.settings.biometrics.fingerprint.TakuLayerColors;

import java.util.function.IntFunction;

/** Lineage grid-size chooser. Each tile activates the existing native preference. */
final class TakuPatternSizes {
    static TakuCredentialUi attach(Activity host, View root, IntFunction<Preference> preference) {
        Preference[] sizes = new Preference[4];
        for (int i = 0; i < sizes.length; i++) {
            Preference option = preference.apply(i + 3);
            if (option == null || !option.isVisible() || !option.isSelectable()
                    || !option.isEnabled()) return null;
            sizes[i] = option;
        }

        TakuCredentialUi ui = TakuCredentialUi.attach(host, root);
        if (ui == null) return null;
        ui.heading(host.getString(R.string.taku_pattern_size), host.getString(R.string.taku_pattern_size_hint));
        ui.action(null, false, null);

        // The setup page scrolls as a whole; rows grow with the caption at large font sizes.
        LinearLayout choices = new LinearLayout(host);
        choices.setOrientation(LinearLayout.VERTICAL);
        choices.setPadding(ui.dp(24), 0, ui.dp(24), 0);
        for (int y = 0; y < 2; y++) {
            LinearLayout row = new LinearLayout(host);
            LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(-1, -2);
            rowParams.topMargin = y * ui.dp(16);
            choices.addView(row, rowParams);
            for (int x = 0; x < 2; x++) {
                int index = y * 2 + x;
                LinearLayout.LayoutParams col = new LinearLayout.LayoutParams(0, -1, 1f);
                col.setMarginStart(x * ui.dp(16));
                row.addView(tile(host, ui, index + 3, sizes[index]), col);
            }
        }
        ui.body.addView(choices, new FrameLayout.LayoutParams(-1, -2));
        return ui;
    }

    private static View tile(Activity host, TakuCredentialUi ui, int n, Preference preference) {
        FrameLayout tile = new FrameLayout(host);
        tile.setBackground(new RippleDrawable(ColorStateList.valueOf(TakuLayerColors.TILE_RIPPLE),
                ui.round(TakuLayerColors.TILE, 28), null));
        tile.setFocusable(true);
        tile.setMinimumHeight(ui.dp(190));
        TakuCredentialUi.button(tile);
        tile.setOnClickListener(v -> {
            if (!v.isAttachedToWindow() || host.isFinishing() || host.isDestroyed()) return;
            if (preference.isVisible() && preference.isSelectable() && preference.isEnabled()) {
                preference.performClick();
            }
        });

        // Decorative, empty dots only. Never initialize a global LockPatternView grid for a preview.
        View dots = new View(ui.getContext()) {
            final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas canvas) {
                paint.setColor(TakuLayerColors.PATTERN_DENSE_INK);
                for (int y = 0; y < n; y++) {
                    for (int x = 0; x < n; x++) {
                        canvas.drawCircle((x + .5f) * getWidth() / n, (y + .5f) * getHeight() / n,
                                ui.dp(5) / 2f, paint);
                    }
                }
            }
        };
        FrameLayout.LayoutParams grid = new FrameLayout.LayoutParams(ui.dp(98), ui.dp(98),
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        grid.topMargin = ui.dp(23);
        tile.addView(dots, grid);
        dots.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        TextView label = ui.text(n + " × " + n, 18, TakuLayerColors.LABEL_PRIMARY, Gravity.CENTER);
        label.setLetterSpacing(0f);
        label.setMinHeight(ui.dp(25));
        label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        // Read the size as words ("3 by 3"), not as a multiplication sign.
        tile.setContentDescription(host.getString(R.string.taku_pattern_size_option, n));
        FrameLayout.LayoutParams caption = new FrameLayout.LayoutParams(-1, -2);
        caption.topMargin = ui.dp(136);
        caption.bottomMargin = ui.dp(16);
        tile.addView(label, caption);
        return tile;
    }
}
