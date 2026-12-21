// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.agentos.design.TakuColors;
import org.agentos.design.TakuIcon;
import org.agentos.design.TakuIcons;
import org.agentos.design.TakuRadius;
import org.agentos.design.TakuShapes;
import org.agentos.design.TakuSize;
import org.agentos.design.TakuText;
import org.agentos.design.TakuTheme;

/** Video controls use the dark island palette even when the underlying application is light. */
final class ShoppingPreviewChrome {
    private static final TakuColors COLORS = TakuColors.DARK;
    private final Context context;
    private final float density;
    private final GradientDrawable movingBackplate = new GradientDrawable();
    private final Drawable liveDot;
    private final View grip;
    final FrameLayout header;
    final LinearLayout toolbar;
    final TextView statusChip;
    final ImageButton minimize, shoppingClose, fullscreen;
    final Button compare;
    final View compactClose, resizeTarget;
    private boolean character, full, showingResult, comparing;

    ShoppingPreviewChrome(Context context) {
        this.context = context;
        density = context.getResources().getDisplayMetrics().density;
        movingBackplate.setColor(COLORS.backgroundsCanvas);
        liveDot = TakuShapes.fill(context, COLORS.statusPositive, TakuRadius.FULL);
        int size = dp(TakuSize.STATUS_DOT);
        liveDot.setBounds(0, 0, size, size);

        header = new FrameLayout(context);
        grip = new View(context);
        grip.setBackground(TakuShapes.fill(context, COLORS.labelsQuaternary, TakuRadius.FULL));
        header.addView(grip, new FrameLayout.LayoutParams(dp(28), dp(4), Gravity.CENTER));
        minimize = iconButton(TakuIcon.MINUS, "Minimize preview. The session keeps running.", false);
        header.addView(minimize, new FrameLayout.LayoutParams(dp(TakuSize.TOUCH_TARGET), -1, Gravity.LEFT));

        statusChip = new TextView(context);
        TakuTheme.text(statusChip, TakuText.LABEL_12, COLORS.labelsPrimary);
        statusChip.setSingleLine(true);
        statusChip.setHorizontallyScrolling(false);
        statusChip.setEllipsize(TextUtils.TruncateAt.END);
        statusChip.setGravity(Gravity.CENTER);
        statusChip.setCompoundDrawablePadding(dp(6));
        statusChip.setPadding(dp(10), dp(6), dp(10), dp(6));
        statusChip.setBackground(TakuShapes.fill(context, COLORS.backgroundsTranslucentPrimary, TakuRadius.FULL));

        toolbar = new LinearLayout(context);
        toolbar.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        fullscreen = iconButton(TakuIcon.EXPAND, "Expand try-on to full screen", false);
        shoppingClose = iconButton(TakuIcon.CLOSE, "Stop and close try-on", true);
        toolbar.addView(fullscreen, new LinearLayout.LayoutParams(0, -1, 1));
        toolbar.addView(shoppingClose, new LinearLayout.LayoutParams(0, -1, 1));

        // Keep a full hit target around the island's existing left node without covering its dots.
        compactClose = new Button(context);
        compactClose.setBackground(null);
        compactClose.setStateListAnimator(null);
        compactClose.setContentDescription("Stop and close try-on");
        compactClose.setTooltipText("Stop try-on");

        compare = new Button(context);
        compare.setAllCaps(false);
        compare.setStateListAnimator(null);
        compare.setSingleLine(true);
        compare.setEllipsize(TextUtils.TruncateAt.END);
        TakuTheme.text(compare, TakuText.LABEL_14, COLORS.labelsPrimary);
        compare.setBackground(ripple(COLORS.backgroundsTranslucentPrimary, 4));
        // InsetDrawable installs its own padding when assigned to a Button.
        compare.setPadding(dp(20), 0, dp(20), 0);
        compare.setText("Hold to compare");
        compare.setContentDescription("Compare with the original camera view");

        ImageView corner = new ImageView(context);
        corner.setContentDescription("Drag the window corner to resize, or pinch with two fingers");
        corner.setTooltipText("Drag corner to resize");
        corner.setBackground(ripple(COLORS.backgroundsTranslucentPrimary, 10));
        corner.setRotation(90);
        TakuIcons.apply(corner, TakuIcon.EXPAND, COLORS.iconsPrimary, 16);
        resizeTarget = corner;
    }

    private ImageButton iconButton(TakuIcon icon, String description, boolean stop) {
        ImageButton button = new ImageButton(context);
        button.setContentDescription(description);
        button.setTooltipText(description);
        button.setPadding(0, 0, 0, 0);
        button.setBackground(ripple(stop ? COLORS.actionsDestructiveBackground : COLORS.fillsControlBackground, 4));
        TakuIcons.apply(button, icon, stop ? COLORS.labelsOnDestructive : COLORS.iconsPrimary,
                TakuSize.ICON_BUTTON_ICON_COMFORTABLE);
        return button;
    }

    private Drawable ripple(int fill, int inset) {
        Drawable surface = TakuShapes.fill(context, fill, TakuRadius.FULL);
        return new InsetDrawable(new RippleDrawable(ColorStateList.valueOf(COLORS.referenceSurfaceOpacity24),
                surface, null), dp(inset));
    }

    void characterPreview() {
        character = true;
        for (View exit : new View[]{shoppingClose, compactClose}) {
            exit.setContentDescription("Stop and close cosplay");
            exit.setTooltipText("Stop cosplay");
        }
        setExpandAction();
    }

    private void setExpandAction() {
        TakuIcons.apply(fullscreen, full ? TakuIcon.COLLAPSE : TakuIcon.EXPAND,
                COLORS.iconsPrimary, TakuSize.ICON_BUTTON_ICON_COMFORTABLE);
        String subject = character ? "cosplay" : "try-on";
        String label = full ? "Return to the floating " + subject + " window" : "Expand " + subject + " to full screen";
        fullscreen.setContentDescription(label);
        fullscreen.setTooltipText(label);
    }

    void layout(ShoppingIslandGeometry.Layout layout, boolean expanded) {
        if (expanded != full) {
            full = expanded;
            setExpandAction();
        }
        var controls = ShoppingPreviewLayout.shoppingControls(layout, density);
        var video = layout.video();
        int edge = dp(12), target = controls.height();
        place(toolbar, controls.width(), target, controls.x(), controls.y());
        header.setVisibility(View.VISIBLE);
        grip.setVisibility(full ? View.GONE : View.VISIBLE);
        header.setContentDescription(full ? null : "Drag to move the preview. Double tap to minimize.");
        minimize.setVisibility(full ? View.VISIBLE : View.GONE);
        place(header, Math.max(1, controls.x() - edge), target, edge, controls.y());

        if (full) {
            int left = edge + target + dp(4);
            statusChip.setMaxWidth(Math.max(1, controls.x() - left));
            place(statusChip, -2, target, left, controls.y());
        } else {
            // Keep the floating label at the bottom, away from the toolbar and corner grip.
            statusChip.setMaxWidth(Math.max(1, video.width() - edge * 2 - (character ? target : 0)));
            place(statusChip, -2, -2, edge, edge, Gravity.LEFT | Gravity.BOTTOM);
        }
        place(compare, -2, dp(TakuSize.TOUCH_TARGET), 0, edge, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        compare.setMaxWidth(Math.max(1, video.width() - edge * 2));
        place(resizeTarget, target, target, 0, 0, Gravity.RIGHT | Gravity.BOTTOM);
        compare.setVisibility(full && showingResult ? View.VISIBLE : View.GONE);
    }

    /** The timer follows the service snapshot. Only the decoder can promote a camera frame to Live. */
    void state(boolean cameraReady, boolean result, boolean original, long seconds) {
        if (result != showingResult) {
            showingResult = result;
            statusChip.setCompoundDrawablesRelative(result ? liveDot : null, null, null, null);
            compare.setVisibility(full && result ? View.VISIBLE : View.GONE);
        }
        String label = !cameraReady ? "Opening camera" : !result ? "Connecting"
                : (original ? "Original" : "Live") + " · " + seconds + "s";
        if (!TextUtils.equals(statusChip.getText(), label)) statusChip.setText(label);
        if (comparing != original) {
            comparing = original;
            compare.setText(original ? "Release to return" : "Hold to compare");
            compare.setContentDescription(original ? "Return to preview" : "Compare with the original camera view");
            compare.setPressed(original);
        }
    }

    Drawable motionBackplate(float radiusPx) {
        movingBackplate.setCornerRadius(Math.max(0, radiusPx));
        return movingBackplate;
    }

    View compactMark() {
        ImageView mark = new ImageView(context);
        TakuIcons.apply(mark, TakuIcon.CLOSE, COLORS.dynamicIslandForeground, 16);
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return mark;
    }

    private void place(View view, int w, int h, int x, int y) {
        place(view, w, h, x, y, Gravity.TOP | Gravity.LEFT);
    }

    private void place(View view, int w, int h, int x, int y, int gravity) {
        FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) view.getLayoutParams();
        p.width = w; p.height = h; p.gravity = gravity;
        p.setMargins(x, (gravity & Gravity.VERTICAL_GRAVITY_MASK) == Gravity.TOP ? y : 0, 0,
                (gravity & Gravity.VERTICAL_GRAVITY_MASK) == Gravity.BOTTOM ? y : 0);
        view.setLayoutParams(p);
    }

    private int dp(float value) { return TakuTheme.dpInt(context, value); }
}
