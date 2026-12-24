// SPDX-License-Identifier: Apache-2.0
package org.agentos.shopping;

import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.LinearLayout;
import android.widget.LinearLayout.LayoutParams;
import android.widget.ScrollView;
import android.widget.TextView;
import org.agentos.design.*;

/** Live Try-On settings. Rendering never writes preferences or performs setup actions. */
final class ShoppingUi {
    private final Activity activity;
    private final TakuColors colors;
    private final TakuStatusIndicator status;
    private final TextView description;
    private final LinearLayout body;
    final TakuButton start;
    final TakuListRow observation, classification, vision;
    final TakuListRow accessibility, reminders, notifications, ai, tryOnApp;

    ShoppingUi(Activity activity) {
        this.activity = activity;
        colors = TakuTheme.colors(activity);
        status = new TakuStatusIndicator(activity);
        description = new TextView(activity);
        start = new TakuButton(activity);
        start.setHierarchy(TakuButtonHierarchy.ATTENTION);
        int side = dp(TakuSpace.STANDARD), inset = dp(TakuSpace.REGULAR);
        body = column();
        body.setPadding(side, 0, side, dp(TakuSpace.SMALL));

        LinearLayout card = column();
        card.setPadding(side, inset, side, inset);
        card.setBackground(TakuShapes.fill(activity, colors.fillsTagBackground, TakuRadius.CARDS_AND_MENUS));
        LinearLayout heading = new LinearLayout(activity);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout left = column();
        TextView title = new TextView(activity);
        title.setText("TikTok LIVE");
        TakuTheme.text(title, TakuText.TITLE_18, colors.labelsPrimary);
        left.addView(title);
        add(left, status, dp(TakuSpace.TIGHT));
        heading.addView(left, new LayoutParams(0, -2, 1));
        start.setMinWidth(dp(96));
        heading.addView(start, new LayoutParams(-2, -2));
        card.addView(heading);
        add(card, description, dp(TakuSpace.SMALL));
        body.addView(card);

        TakuListGroup suggestions = section("Suggestions");
        observation = toggle(suggestions, "Try-on reminders in TikTok LIVE",
            "Pauses when you leave or lock the screen.");
        classification = toggle(suggestions, "Identify products with system AI",
            "Check product titles for clothing.");
        vision = toggle(suggestions, "Use AI if a title is unreadable",
            "May send a screenshot before you tap Try on.");

        TakuListGroup setup = section("Setup & Permissions");
        accessibility = row(setup, "Accessibility", TakuListRowType.NAV);
        reminders = row(setup, "Try-on reminders", TakuListRowType.NAV);
        notifications = row(setup, "Notifications", TakuListRowType.NAV);
        ai = row(setup, "System AI", TakuListRowType.NAV);
        tryOnApp = row(setup, "Live Try-On App", TakuListRowType.INFO);
        tryOnApp.setClickable(false);
    }

    View page() {
        LinearLayout root = column();
        root.setBackgroundColor(colors.backgroundsPrimary);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
        TakuHeader header = new TakuHeader(activity);
        header.setTitle("Live Try-On Suggestions");
        header.setAction(false, TakuIcon.ARROW_LEFT, "Back", v -> activity.finish());
        root.addView(header);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(body);
        root.addView(scroll, new LayoutParams(-1, 0, 1));
        return root;
    }

    void setCard(String label, String message, String button, boolean ready, Runnable action) {
        status.setTone(ready ? TakuStatusTone.ACTIVE : TakuStatusTone.IDLE);
        status.setText(label);
        description.setText(message);
        TakuTheme.text(description, ready ? TakuText.CAPTION_12_COMPACT : TakuText.BODY_14_COMPACT, colors.labelsSecondary);
        start.setText(button);
        start.setOnClickListener(v -> action.run());
    }

    // The stock dialog body is unbounded. Leave room for both actions on short screens.
    View scrollableDisclosure(String disclosure) {
        Configuration config = activity.getResources().getConfiguration();
        if (config.screenHeightDp >= 620 * config.fontScale) return null;
        int limit = dp(Math.max(64, config.screenHeightDp - 176 - 48 * config.fontScale));
        ScrollView scroll = new ScrollView(activity) {
            @Override protected void onMeasure(int width, int height) {
                super.onMeasure(width, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST));
            }
        };
        TextView text = new TextView(activity);
        text.setText(disclosure);
        TakuTheme.text(text, TakuText.BODY_16_24, colors.labelsSecondary);
        scroll.addView(text);
        return scroll;
    }

    private TakuListGroup section(String title) {
        TakuListGroup group = new TakuListGroup(activity);
        group.setTitle(title);
        add(body, group, dp(TakuSpace.SMALL));
        return group;
    }

    private TakuListRow row(TakuListGroup group, String label, TakuListRowType type) {
        TakuListRow row = new TakuListRow(activity);
        row.setLabel(label);
        row.setType(type);
        group.addRow(row);
        return row;
    }

    private TakuListRow toggle(TakuListGroup group, String label, String note) {
        TakuListRow row = row(group, label, TakuListRowType.TOGGLE);
        row.setNote(note);
        return row;
    }

    private int dp(float value) { return TakuTheme.dpInt(activity, value); }

    private LinearLayout column() {
        LinearLayout result = new LinearLayout(activity);
        result.setOrientation(LinearLayout.VERTICAL);
        return result;
    }

    private void add(LinearLayout parent, View child, int top) {
        LayoutParams params = new LayoutParams(-1, -2);
        params.topMargin = top;
        parent.addView(child, params);
    }
}
