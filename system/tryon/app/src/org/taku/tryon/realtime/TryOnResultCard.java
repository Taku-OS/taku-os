// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.content.Context;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.agentos.design.TakuButton;
import org.agentos.design.TakuButtonHierarchy;
import org.agentos.design.TakuButtonSize;
import org.agentos.design.TakuColors;
import org.agentos.design.TakuIcon;
import org.agentos.design.TakuIconButton;
import org.agentos.design.TakuRadius;
import org.agentos.design.TakuShapes;
import org.agentos.design.TakuSize;
import org.agentos.design.TakuSpace;
import org.agentos.design.TakuText;
import org.agentos.design.TakuTextStyle;
import org.agentos.design.TakuTheme;
import org.taku.tryon.R;

/** The expanded island always uses the dark appearance, even over a light app. */
final class TryOnResultCard extends LinearLayout {
    TryOnResultCard(Context context, String detail, Runnable close, Runnable retry, Runnable open) {
        super(context);
        TakuTheme.setAppearance(this, TakuTheme.Appearance.DARK);
        TakuColors colors = TakuTheme.colors(this);
        int padding = dp(TakuSpace.STANDARD);
        setOrientation(VERTICAL);
        setPadding(padding, padding, padding, padding);
        setBackground(TakuShapes.fill(context, colors.dynamicIslandSurface, TakuRadius.SHEETS));
        setClipToOutline(true);

        int headerSize = dp(TakuSize.ICON_BUTTON_COMPACT);
        FrameLayout header = new FrameLayout(context);
        ImageView eyes = new ImageView(context);
        eyes.setImageResource(R.drawable.tryon_island_mark);
        eyes.setScaleType(ImageView.ScaleType.CENTER);
        eyes.setContentDescription("Taku");
        header.addView(eyes, new FrameLayout.LayoutParams(headerSize, headerSize, Gravity.START));
        TakuIconButton expand = new TakuIconButton(context);
        expand.setSize(TakuButtonSize.COMPACT);
        expand.setHierarchy(TakuButtonHierarchy.TERTIARY);
        expand.setIcon(TakuIcon.EXPAND);
        expand.setContentDescription("Open try-on details");
        expand.setOnClickListener(v -> open.run());
        header.addView(expand, new FrameLayout.LayoutParams(headerSize, headerSize, Gravity.END));
        addView(header, new LayoutParams(LayoutParams.MATCH_PARENT, headerSize));

        // Keep actions visible even when a large font or longer explanation needs scrolling.
        LinearLayout text = new LinearLayout(context);
        text.setOrientation(VERTICAL);
        TextView title = label(TryOnResultWindow.TITLE, TakuText.LABEL_18_TALL, colors.labelsPrimary);
        title.setAccessibilityHeading(true);
        text.addView(title);
        text.addView(label(detail, TakuText.BODY_16_24, colors.labelsSecondary), spaced(TakuSpace.REGULAR));
        text.addView(label(TryOnResultWindow.DISCLOSURE, TakuText.BODY_14_COMPACT, colors.labelsTertiary),
                spaced(TakuSpace.REGULAR));
        ScrollView scroll = new ScrollView(context);
        scroll.addView(text);
        LayoutParams reading = new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f);
        reading.topMargin = dp(TakuSpace.TIGHT);
        addView(scroll, reading);

        LinearLayout buttons = new LinearLayout(context);
        buttons.setOrientation(HORIZONTAL);
        buttons.addView(button("Close", TakuButtonHierarchy.SECONDARY, close),
                new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        LayoutParams retryLayout = new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1);
        retryLayout.setMarginStart(dp(TakuSpace.SMALL));
        buttons.addView(button("Retry", TakuButtonHierarchy.PRIMARY, retry), retryLayout);
        addView(buttons, spaced(TakuSpace.STANDARD));
    }

    int naturalHeightDp(int width) {
        measure(MeasureSpec.makeMeasureSpec(Math.max(1, width), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        return Math.max(96, Math.min(340, (int)Math.ceil(getMeasuredHeight() / getResources().getDisplayMetrics().density)));
    }

    int dp(float value) { return TakuTheme.dpInt(getContext(), value); }

    private LayoutParams spaced(float gap) {
        LayoutParams params = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(gap);
        return params;
    }

    private TextView label(String text, TakuTextStyle style, int color) {
        TextView view = new TextView(getContext());
        view.setText(text);
        TakuTheme.text(view, style, color);
        return view;
    }

    private TakuButton button(String title, TakuButtonHierarchy hierarchy, Runnable action) {
        TakuButton button = new TakuButton(getContext());
        button.setText(title);
        button.setHierarchy(hierarchy);
        button.setOnClickListener(v -> action.run());
        return button;
    }
}
