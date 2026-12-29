// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.text.Layout;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.agentos.design.TakuButton;
import org.agentos.design.TakuButtonHierarchy;
import org.agentos.design.TakuColors;
import org.agentos.design.TakuRadius;
import org.agentos.design.TakuShapes;
import org.agentos.design.TakuSize;
import org.agentos.design.TakuSpace;
import org.agentos.design.TakuText;
import org.agentos.design.TakuTextStyle;
import org.agentos.design.TakuTheme;
import org.taku.tryon.R;

/** Common expanded Agent card for the screen-outfit flow. Keeps the actions visible at large fonts. */
final class ScreenOutfitCard extends LinearLayout {
    private static final TakuColors COLORS = TakuColors.DARK;
    private final LinearLayout content;
    private final TakuButton primary;
    private ImageView thumbnail;

    static ScreenOutfitCard message(Context context, String title, String body,
            String left, Runnable onLeft, String right, Runnable onRight) {
        ScreenOutfitCard card = new ScreenOutfitCard(context, left, onLeft, right, onRight);
        card.content.addView(card.label(title, TakuText.BODY_18_TALL, COLORS.labelsSecondary));
        card.content.addView(card.label(body, TakuText.BODY_16_24, COLORS.labelsSecondary),
                card.spaced(TakuSpace.COMPACT));
        return card;
    }

    static ScreenOutfitCard expired(Context context, Runnable close) {
        return message(context, "This selection expired.", "Open the photo and ask me to try it on again.",
                "Close", close, null, null);
    }

    static ScreenOutfitCard review(Context context, Bitmap crop, Runnable cancel, Runnable confirm) {
        ScreenOutfitCard card = new ScreenOutfitCard(context, "Not now", cancel, "Try on", confirm);
        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        ImageView photo = new ImageView(context);
        card.thumbnail = photo;
        photo.setImageBitmap(crop);
        photo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        photo.setBackground(TakuShapes.fill(context, COLORS.fillsControlBackground, TakuRadius.MEDIUM_ELEMENTS));
        photo.setClipToOutline(true);
        photo.setContentDescription("Selected item");
        LayoutParams tile = new LayoutParams(card.dp(60), card.dp(70));
        tile.setMarginEnd(card.dp(14));
        row.addView(photo, tile);
        row.addView(card.label("Try this on?", TakuText.BODY_18_TALL, COLORS.labelsPrimary));
        card.content.addView(row);
        card.content.addView(card.label("Cloud AI uses this image and your front camera video for up to 60 seconds. "
                + "Charges may apply.", TakuText.BODY_14_COMPACT, COLORS.labelsSecondary), card.spaced(TakuSpace.REGULAR));
        card.primary.setFilterTouchesWhenObscured(true);
        return card;
    }

    void clearThumbnail() {
        if (thumbnail != null) thumbnail.setImageDrawable(null);
    }

    void setReady(boolean ready) {
        primary.setEnabled(ready);
        primary.setText(ready ? "Try on" : "Finishing…");
    }

    private ScreenOutfitCard(Context context, String left, Runnable onLeft, String right, Runnable onRight) {
        super(context);
        TakuTheme.setAppearance(this, TakuTheme.Appearance.DARK);
        setOrientation(VERTICAL);
        int pad = dp(TakuSpace.STANDARD);
        setPadding(pad, pad, pad, pad);
        setBackground(TakuShapes.fill(context, COLORS.backgroundsCanvas, TakuRadius.SHEETS));
        setClipToOutline(true);
        ImageView mark = new ImageView(context);
        mark.setImageResource(R.drawable.tryon_island_mark);
        mark.setScaleType(ImageView.ScaleType.CENTER);
        mark.setContentDescription("Taku");
        int header = dp(TakuSize.ICON_BUTTON_COMPACT);
        addView(mark, new LayoutParams(header, header));

        content = new LinearLayout(context);
        content.setOrientation(VERTICAL);
        ScrollView scroll = new ScrollView(context);
        scroll.addView(content);
        LayoutParams reading = spaced(TakuSpace.TIGHT);
        reading.weight = 1;
        addView(scroll, reading);
        LinearLayout buttons = new LinearLayout(context);
        buttons.addView(button(left, onLeft, TakuButtonHierarchy.SECONDARY),
                new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        primary = right == null ? null : button(right, onRight, TakuButtonHierarchy.PRIMARY);
        if (primary != null) {
            primary.setBackgroundTintList(new ColorStateList(
                    new int[][]{{android.R.attr.state_enabled}, {}},
                    new int[]{COLORS.dynamicIslandForeground, COLORS.fillsTagBackground}));
            LayoutParams params = new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1);
            params.setMarginStart(dp(TakuSpace.SMALL));
            buttons.addView(primary, params);
        }
        addView(buttons, spaced(TakuSpace.STANDARD));
    }

    private int dp(float value) { return TakuTheme.dpInt(getContext(), value); }

    private LayoutParams spaced(float gap) {
        LayoutParams params = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(gap);
        return params;
    }

    private TextView label(String title, TakuTextStyle style, int color) {
        TextView view = new TextView(getContext());
        TakuTheme.text(view, style, color);
        view.setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED);
        view.setText(title);
        return view;
    }

    private TakuButton button(String title, Runnable click, TakuButtonHierarchy hierarchy) {
        TakuButton action = new TakuButton(getContext());
        action.setHierarchy(hierarchy);
        action.setText(title);
        action.setOnClickListener(v -> click.run());
        return action;
    }
}
