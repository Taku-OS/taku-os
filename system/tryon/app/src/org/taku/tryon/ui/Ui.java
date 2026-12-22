// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.ui;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.agentos.design.*;

/** Layout primitives for the native try-on page. Recreated with the Activity on appearance changes. */
public final class Ui {
    public final TakuColors colors;
    private final Context context;

    public Ui(Context context) {
        this.context = context;
        colors = TakuTheme.colors(context);
    }

    public int dp(float value) { return TakuTheme.dpInt(context, value); }

    public LinearLayout column() {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    public LinearLayout row() {
        LinearLayout layout = new LinearLayout(context);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    public LinearLayout card() {
        LinearLayout layout = column();
        layout.setBackground(TakuShapes.fill(context, colors.fillsTagBackground, TakuRadius.CARDS_AND_MENUS));
        layout.setPadding(dp(12), dp(12), dp(12), dp(16));
        return layout;
    }

    public TextView text(String value, TakuTextStyle style, int color) {
        TextView label = new TextView(context);
        label.setText(value);
        TakuTheme.text(label, style, color);
        return label;
    }

    public TakuButton button(String label, TakuButtonHierarchy level, Runnable action) {
        TakuButton button = new TakuButton(context);
        button.setText(label);
        button.setHierarchy(level);
        button.setOnClickListener(v -> action.run());
        return button;
    }

    public TakuListRow item(String label, TakuListRowType type, Runnable action) {
        TakuListRow item = new TakuListRow(context);
        item.setLabel(label);
        item.setType(type);
        item.setOnClickListener(v -> action.run());
        return item;
    }

    public TakuListGroup group(LinearLayout parent, String title, TakuListRow... rows) {
        TakuListGroup group = new TakuListGroup(context);
        group.setTitle(title);
        for (TakuListRow row : rows) group.addRow(row);
        add(parent, group, 24);
        return group;
    }

    public void add(LinearLayout parent, View child, int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(top);
        parent.addView(child, params);
    }

    public void flex(LinearLayout parent, View child, int gap) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1f);
        params.setMarginStart(dp(gap));
        parent.addView(child, params);
    }
}
