// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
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
import org.agentos.design.TakuSpace;
import org.agentos.design.TakuText;
import org.agentos.design.TakuTheme;

/** Video controls use the dark island palette even when the underlying application is light. */
final class ShoppingPreviewChrome {
    private static final TakuColors COLORS = TakuColors.DARK;
    private final Context context;
    private final float density;
    private final GradientDrawable movingBackplate = new GradientDrawable();
    private final Drawable liveDot;
    private final View grip, toolbarSpace;
    final FrameLayout header;
    final LinearLayout toolbar;
    final TextView statusChip;
    final ImageButton minimize, shoppingClose, fullscreen;
    final Button compare;
    Button applyCall;
    final View compactClose, resizeTarget;
    private boolean character, full, showingResult, comparing, screenOutfit;

    ShoppingPreviewChrome(Context context, boolean screenOutfit) {
        this.context = context;
        this.screenOutfit = screenOutfit;
        density = context.getResources().getDisplayMetrics().density;
        movingBackplate.setColor(COLORS.backgroundsCanvas);
        liveDot = TakuShapes.fill(context, COLORS.statusPositive, TakuRadius.FULL);
        int size = dp(TakuSize.STATUS_DOT);
        liveDot.setBounds(0, 0, size, size);

        header = new FrameLayout(context);
        grip = new View(context);
        grip.setBackground(TakuShapes.fill(context, COLORS.labelsQuaternary, TakuRadius.FULL));
        // The header grows with the drag area. Keep the grip aligned with the status chip.
        FrameLayout.LayoutParams gripLayout = new FrameLayout.LayoutParams(
                dp(28), dp(4), Gravity.LEFT | Gravity.CENTER_VERTICAL);
        gripLayout.leftMargin = dp(TakuSpace.REGULAR);
        header.addView(grip, gripLayout);
        minimize = new ImageButton(context);
        minimize.setContentDescription("Minimize preview. The session keeps running.");
        minimize.setTooltipText(minimize.getContentDescription());
        styleIconButton(minimize, TakuIcon.MINUS, false, screenOutfit);
        header.addView(minimize, new FrameLayout.LayoutParams(dp(TakuSize.TOUCH_TARGET), -1, Gravity.LEFT));

        statusChip = new TextView(context);
        TakuTheme.text(statusChip, TakuText.LABEL_12, COLORS.labelsPrimary);
        statusChip.setSingleLine(true);
        statusChip.setHorizontallyScrolling(false);
        statusChip.setEllipsize(TextUtils.TruncateAt.END);
        statusChip.setGravity(Gravity.CENTER);
        statusChip.setCompoundDrawablePadding(dp(6));
        statusChip.setPadding(dp(8), dp(6), dp(8), dp(6));
        statusChip.setBackground(TakuShapes.fill(context, COLORS.backgroundsTranslucentPrimary, TakuRadius.FULL));

        toolbar = new LinearLayout(context);
        toolbar.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        fullscreen = new ImageButton(context);
        shoppingClose = new ImageButton(context);
        shoppingClose.setContentDescription("Stop and close try-on");
        shoppingClose.setTooltipText("Stop try-on");
        updateToolbar();
        int buttonWidth = screenOutfit ? dp(TakuSize.TOUCH_TARGET) : 0;
        int weight = screenOutfit ? 0 : 1;
        toolbar.addView(fullscreen, new LinearLayout.LayoutParams(buttonWidth, -1, weight));
        toolbarSpace = new View(context);
        toolbarSpace.setVisibility(View.GONE);
        if (screenOutfit) toolbar.addView(toolbarSpace, new LinearLayout.LayoutParams(0, -1, 1));
        toolbar.addView(shoppingClose, new LinearLayout.LayoutParams(buttonWidth, -1, weight));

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
        if (screenOutfit) styleOutfitControls();

        resizeTarget = new ResizeGrip(context);
        resizeTarget.setContentDescription("Drag the window corner to resize, or pinch with two fingers");
        resizeTarget.setTooltipText("Drag corner to resize");
    }

    /** Follow the window outline so this reads as a draggable edge, even over bright video. */
    private final class ResizeGrip extends View {
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);

        ResizeGrip(Context context) {
            super(context);
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override protected void drawableStateChanged() {
            super.drawableStateChanged();
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            float x = getWidth() - dp(TakuRadius.CARDS_AND_MENUS);
            float y = getHeight() - dp(TakuRadius.CARDS_AND_MENUS);
            float radius = dp(TakuRadius.CARDS_AND_MENUS - 8);
            float stroke = (isPressed() ? 4f : 2.5f) * density;
            line.setStrokeWidth(stroke + 1.5f * density);
            line.setColor(COLORS.overlaysScrim);
            canvas.drawArc(x - radius, y - radius, x + radius, y + radius, 4, 82, false, line);
            line.setStrokeWidth(stroke);
            line.setColor(COLORS.labelsPrimary);
            canvas.drawArc(x - radius, y - radius, x + radius, y + radius, 4, 82, false, line);
        }
    }

    private void styleIconButton(ImageButton button, TakuIcon icon, boolean stop, boolean small) {
        float diameter = small ? TakuSize.FLOATING_CONTROL_SMALL : TakuSize.FLOATING_CONTROL_MEDIUM;
        int inset = Math.round((TakuSize.TOUCH_TARGET - diameter) / 2);
        float size = small ? TakuSize.FLOATING_CONTROL_ICON_SMALL
                : screenOutfit ? TakuSize.FLOATING_CONTROL_ICON_MEDIUM : TakuSize.ICON_BUTTON_ICON_COMFORTABLE;
        button.setBackground(ripple(stop ? COLORS.actionsDestructiveBackground : COLORS.fillsControlBackground, inset));
        TakuIcons.apply(button, icon, stop ? COLORS.labelsOnDestructive : COLORS.iconsPrimary, size);
        // Native vectors have a 24dp intrinsic size. Constrain the glyph, not the 48dp hit area.
        int padding = small || screenOutfit ? Math.round((dp(TakuSize.TOUCH_TARGET) - dp(size)) / 2f) : 0;
        button.setScaleType(small || screenOutfit ? ImageView.ScaleType.FIT_CENTER : ImageView.ScaleType.CENTER);
        button.setPadding(padding, padding, padding, padding);
    }

    private Drawable ripple(int fill, int inset) {
        Drawable surface = TakuShapes.fill(context, fill, TakuRadius.FULL);
        return new InsetDrawable(new RippleDrawable(ColorStateList.valueOf(COLORS.referenceSurfaceOpacity24),
                surface, null), dp(inset));
    }

    void characterPreview() {
        character = true;
        screenOutfit = false;
        for (View exit : new View[]{shoppingClose, compactClose}) {
            exit.setContentDescription("Stop and close cosplay");
            exit.setTooltipText("Stop cosplay");
        }
        updateToolbar();
    }

    private void updateToolbar() {
        styleIconButton(fullscreen, full ? TakuIcon.COLLAPSE : TakuIcon.EXPAND, false, !full);
        styleIconButton(shoppingClose, TakuIcon.CLOSE, true, !full);
        String subject = character ? "cosplay" : "try-on";
        String label = full ? "Return to the floating " + subject + " window" : "Expand " + subject + " to full screen";
        fullscreen.setContentDescription(label);
        fullscreen.setTooltipText(label);
    }

    private void styleOutfitControls() {
        TakuTheme.text(statusChip, full ? TakuText.LABEL_14 : TakuText.LABEL_12, COLORS.dynamicIslandForeground);
        statusChip.setPadding(dp(8), 0, dp(8), 0);
        statusChip.setMinWidth(full ? dp(98) : 0);
        statusChip.setBackground(TakuShapes.fill(context, full ? COLORS.fillsControlBackground
                : COLORS.backgroundsTranslucentPrimary, TakuRadius.FULL));
        TakuTheme.text(compare, full ? TakuText.LABEL_16 : TakuText.BODY_14_COMPACT, COLORS.labelsSecondary);
        compare.setGravity(Gravity.CENTER);
        compare.setBackground(full ? ripple(COLORS.fillsControlBackground, 0) : null);
        int padding = dp(full ? 18 : 4);
        compare.setPadding(padding, 0, padding, 0);
        compare.setCompoundDrawablePadding(dp(7));
        compareIcon();
    }

    private void compareIcon() {
        Drawable eye = TakuIcons.drawable(context, comparing ? TakuIcon.EYE_OFF : TakuIcon.EYE_ON,
                COLORS.iconsSecondary, TakuSize.FLOATING_CONTROL_ICON_SMALL);
        compare.setCompoundDrawablesRelative(eye, null, null, null);
    }

    /** The same three actions are right aligned when floating. In full screen the
     * two remaining controls sit on either side of the centered timer. */
    Button callAction(Runnable action) {
        applyCall = new Button(context);
        applyCall.setAllCaps(false);
        applyCall.setText("Apply to call");
        applyCall.setFilterTouchesWhenObscured(true);
        applyCall.setSingleLine(true);
        applyCall.setPadding(dp(8), 0, dp(8), 0);
        applyCall.setBackground(TakuShapes.fill(context, COLORS.labelsPrimary, TakuRadius.FULL));
        TakuTheme.text(applyCall, TakuText.LABEL_14, COLORS.backgroundsCanvas);
        applyCall.setVisibility(View.GONE);
        applyCall.setOnClickListener(view -> {
            if (showingResult && !comparing && view.isShown() && view.isEnabled()) action.run();
        });
        return applyCall;
    }

    private void layoutOutfit(ShoppingIslandGeometry.Layout layout) {
        int width = layout.window().width(), top = layout.headerContentTop();
        int hit = dp(TakuSize.TOUCH_TARGET), edge = dp(12);
        grip.setVisibility(View.GONE);
        header.setVisibility(full ? View.GONE : View.VISIBLE);
        minimize.setVisibility(full ? View.GONE : View.VISIBLE);
        place(header, hit, hit, width - hit * 3, top);
        toolbarSpace.setVisibility(full ? View.VISIBLE : View.GONE);
        place(toolbar, full ? width - 2 * edge : 2 * hit, hit, full ? edge : width - 2 * hit, top);
        int chipHeight = dp(full ? 32 : 24);
        int callHeight = applyCall == null ? 0 : dp(48);
        if (applyCall != null) {
            place(applyCall, Math.max(1, width - edge * 2), dp(40), edge, layout.footerTop() - callHeight);
        }
        if (full) {
            statusChip.setMaxWidth(Math.max(1, width - 2 * (edge + hit)));
            place(statusChip, -2, chipHeight, 0, top + (hit - chipHeight) / 2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        } else {
            statusChip.setMaxWidth(Math.max(1, width - 2 * edge));
            place(statusChip, -2, chipHeight, edge, layout.video().bottom() - edge - chipHeight - callHeight);
        }
        compare.setMaxWidth(Math.max(1, width - dp(8)));
        place(compare, -2, dp(ShoppingPreviewLayout.COMPARE_DP), 0, layout.footerTop(), Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        compare.setVisibility(showingResult ? View.VISIBLE : View.GONE);
    }

    void layout(ShoppingIslandGeometry.Layout layout, boolean expanded) {
        if (expanded != full) {
            full = expanded;
            updateToolbar();
            if (screenOutfit) styleOutfitControls();
        }
        if (screenOutfit) { layoutOutfit(layout); return; }
        var controls = ShoppingPreviewLayout.shoppingControls(layout, density);
        var video = layout.video();
        int edge = dp(TakuSpace.REGULAR), target = controls.height();
        place(toolbar, controls.width(), target, controls.x(), controls.y());
        header.setVisibility(View.VISIBLE);
        grip.setVisibility(full ? View.GONE : View.VISIBLE);
        header.setContentDescription(full ? null : "Drag to move the preview. Double tap to minimize.");
        minimize.setVisibility(full ? View.VISIBLE : View.GONE);
        int dragLeft = full ? edge : 0;
        place(header, Math.max(1, controls.x() - dragLeft), target, dragLeft, controls.y());

        if (full) {
            int left = edge + target + dp(4);
            statusChip.setMaxWidth(Math.max(1, controls.x() - left));
            place(statusChip, -2, target, left, controls.y());
        } else {
            // Keep the floating label at the bottom, away from the toolbar and corner grip.
            statusChip.setMaxWidth(Math.max(1, video.width() - edge - (character ? target : edge)));
            place(statusChip, -2, -2, edge, edge, Gravity.LEFT | Gravity.BOTTOM);
        }
        place(compare, -2, dp(TakuSize.TOUCH_TARGET), 0, edge, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        compare.setMaxWidth(Math.max(1, video.width() - edge * 2));
        place(resizeTarget, target, target, 0, 0, Gravity.RIGHT | Gravity.BOTTOM);
        compare.setVisibility(full && showingResult ? View.VISIBLE : View.GONE);
    }

    /** The timer follows the service snapshot. Only the decoder can promote a camera frame to Live. */
    void state(boolean cameraReady, boolean result, boolean original, long seconds) {
        if (applyCall != null) applyCall.setVisibility(result && !original ? View.VISIBLE : View.GONE);
        if (result != showingResult || comparing != original) {
            showingResult = result;
            statusChip.setCompoundDrawablesRelative(result && !original ? liveDot : null, null, null, null);
            compare.setVisibility((full || screenOutfit) && result ? View.VISIBLE : View.GONE);
        }
        String label = !cameraReady ? "Opening camera" : !result ? "Connecting"
                : (original ? "Original" : applyCall != null ? "Private" : "Live") + " · " + (screenOutfit ? ShoppingPreviewLayout.countdown(seconds) : seconds + "s");
        if (!TextUtils.equals(statusChip.getText(), label)) statusChip.setText(label);
        if (comparing != original) {
            comparing = original;
            if (screenOutfit) compareIcon();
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
        TakuIcons.apply(mark, TakuIcon.CLOSE, COLORS.dynamicIslandForeground, TakuSize.FLOATING_CONTROL_ICON_SMALL);
        // Centering the 24dp vector at its intrinsic size cuts off the ends in the compact slot.
        mark.setScaleType(ImageView.ScaleType.FIT_CENTER);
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
