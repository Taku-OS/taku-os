// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import org.taku.tryon.ui.MeetingLegacyUi;

/** Local scene picker. The compact widget uses category illustrations, never effect previews. */
public final class RealtimeEffectSelector extends LinearLayout {
    public interface Listener { void selected(RealtimeEffectPreset preset); }
    private final MeetingLegacyUi ui;
    private final Button[] buttons;
    private final SceneCard[] cards;
    private final RealtimeEffectPreset[] presets = RealtimeEffectPreset.all();
    private RealtimeEffectPreset selected = RealtimeEffectPreset.OUTFIT;
    public RealtimeEffectSelector(Context context, MeetingLegacyUi ui, Listener listener) {
        this(context, ui, listener, false);
    }
    public RealtimeEffectSelector(Context context, MeetingLegacyUi ui, Listener listener, boolean compact) {
        super(context); this.ui = ui; setOrientation(VERTICAL);
        if (compact) {
            buttons = null;
            cards = new SceneCard[presets.length];
            HorizontalScrollView scroll = new HorizontalScrollView(context);
            scroll.setHorizontalScrollBarEnabled(false);
            scroll.setOverScrollMode(OVER_SCROLL_NEVER);
            scroll.setClipToPadding(false);
            LinearLayout row = ui.row();
            Typeface typeface;
            try { typeface = Typeface.createFromAsset(context.getAssets(), "fonts/hanken-grotesk.ttf"); }
            catch (RuntimeException unavailable) { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); }
            for (int i = 0; i < presets.length; i++) {
                RealtimeEffectPreset preset = presets[i];
                SceneCard card = new SceneCard(context, i, typeface);
                card.setContentDescription("选择" + preset.label + "场景");
                card.setOnClickListener(view -> { if (isEnabled()) listener.selected(preset); });
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ui.dp(78), ui.dp(88));
                if (i > 0) params.leftMargin = ui.dp(8);
                row.addView(card, params);
                cards[i] = card;
            }
            scroll.addView(row, new HorizontalScrollView.LayoutParams(-2, -2));
            ui.add(this, scroll);
            setSelected(selected);
            return;
        }
        cards = null;
        buttons = new Button[presets.length];
        for (int i = 0; i < presets.length; i += 3) {
            LinearLayout row = ui.row();
            for (int j = i; j < Math.min(i + 3, presets.length); j++) {
                RealtimeEffectPreset preset = presets[j];
                Button button = ui.button(preset.label, false);
                button.setTextSize(12); button.setMinHeight(0); button.setMinimumHeight(0);
                button.setPadding(ui.dp(5), ui.dp(5), ui.dp(5), ui.dp(5));
                button.setContentDescription("选择" + preset.label + "场景");
                button.setOnClickListener(view -> { if (isEnabled()) listener.selected(preset); });
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ui.dp(40), 1);
                if (j > i) params.leftMargin = ui.dp(6);
                row.addView(button, params); buttons[j] = button;
            }
            ui.add(this, row); if (i + 3 < presets.length) ui.space(this, 6);
        }
        setSelected(selected);
    }
    public void setSelected(RealtimeEffectPreset value) {
        selected = value;
        if (cards != null) {
            for (int i = 0; i < cards.length; i++) cards[i].setSelected(presets[i] == value);
            return;
        }
        for (int i = 0; i < buttons.length; i++) {
            boolean active = presets[i] == selected;
            buttons[i].setTextColor(active ? Color.WHITE : Color.rgb(29, 29, 28));
            buttons[i].setBackground(ui.rounded(active ? Color.rgb(29, 29, 28) : Color.rgb(239, 235, 229), 0, 12));
            buttons[i].setSelected(active);
        }
    }
    @Override public void setEnabled(boolean enabled) {
        super.setEnabled(enabled);
        if (buttons != null) for (Button button : buttons) ui.enable(button, enabled);
        if (cards != null) for (SceneCard card : cards) {
            card.setEnabled(enabled);
            card.setAlpha(enabled ? 1f : .42f);
        }
    }

    /** Vector category artwork keeps the picker lightweight without suggesting generated results. */
    private static final class SceneCard extends View {
        private static final int INK = Color.rgb(23, 24, 23);
        private static final int MUTED = Color.rgb(119, 122, 119);
        private static final int SAGE = Color.rgb(196, 223, 203);
        private static final int PEACH = Color.rgb(243, 206, 185);
        private static final int SAND = Color.rgb(236, 229, 207);
        private static final int MIST = Color.rgb(197, 220, 239);
        private static final int[] COLORS = {SAGE, PEACH, MIST, SAND, PEACH, SAGE};
        private static final String[] LABELS = {"换装", "配饰", "角色", "物品", "室内", "背景"};
        private final int index;
        private final float density, textSize;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final Typeface typeface;

        SceneCard(Context context, int index, Typeface typeface) {
            super(context);
            this.index = index;
            this.typeface = typeface;
            density = getResources().getDisplayMetrics().density;
            textSize = 11 * getResources().getDisplayMetrics().scaledDensity;
            setFocusable(true);
            setClickable(true);
        }

        @Override public void setSelected(boolean selected) {
            super.setSelected(selected);
            invalidate();
        }
        @Override protected void drawableStateChanged() {
            super.drawableStateChanged();
            invalidate();
        }
        @Override public CharSequence getAccessibilityClassName() { return Button.class.getName(); }
        @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(info);
            info.setCheckable(true);
            info.setChecked(isSelected());
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.save();
            canvas.scale(density, density);
            float width = getWidth() / density;
            float height = getHeight() / density;
            fill(isPressed() ? Color.rgb(248, 250, 248) : Color.WHITE);
            canvas.drawRoundRect(.75f, .75f, width - .75f, height - .75f, 9, 9, paint);
            stroke(isFocused() ? INK : isSelected() ? SAGE : 0x10000000, isSelected() ? 1.5f : 1);
            canvas.drawRoundRect(.75f, .75f, width - .75f, height - .75f, 9, 9, paint);
            fill(COLORS[index]);
            paint.setAlpha(105);
            canvas.drawRoundRect(6, 6, width - 6, 59, 6, 6, paint);
            paint.setAlpha(255);
            canvas.save();
            canvas.translate(width / 2 - 24, 8);
            drawIllustration(canvas);
            canvas.restore();
            if (isSelected()) {
                fill(SAGE);
                canvas.drawCircle(width - 13, 13, 6.5f, paint);
                stroke(INK, 1.5f);
                path.reset(); path.moveTo(width - 16, 13); path.lineTo(width - 14, 15); path.lineTo(width - 10, 11);
                canvas.drawPath(path, paint);
            }
            canvas.restore();
            fill(isSelected() ? INK : MUTED);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTypeface(typeface);
            paint.setTextSize(textSize);
            Paint.FontMetrics metrics = paint.getFontMetrics();
            float baseline = 73 * density - (metrics.ascent + metrics.descent) / 2;
            canvas.drawText(LABELS[index], getWidth() / 2f, baseline, paint);
        }

        private void drawIllustration(Canvas canvas) {
            switch (index) {
                case 0: drawOutfit(canvas); break;
                case 1: drawCap(canvas); break;
                case 2: drawRobot(canvas); break;
                case 3: drawObject(canvas); break;
                case 4: drawSofa(canvas); break;
                default: drawLandscape(canvas);
            }
        }
        private void fill(int color) {
            paint.setColor(color); paint.setStyle(Paint.Style.FILL); paint.setAlpha(255);
        }
        private void stroke(int color, float width) {
            paint.setColor(color); paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(width);
            paint.setStrokeCap(Paint.Cap.ROUND); paint.setStrokeJoin(Paint.Join.ROUND); paint.setAlpha(Color.alpha(color));
        }
        private void line(Canvas canvas, float x1, float y1, float x2, float y2) {
            canvas.drawLine(x1, y1, x2, y2, paint);
        }
        private void drawOutfit(Canvas canvas) {
            path.reset();
            path.moveTo(16, 10); path.lineTo(7, 15); path.lineTo(3, 27); path.lineTo(11, 30);
            path.lineTo(14, 24); path.lineTo(14, 41); path.lineTo(34, 41); path.lineTo(34, 24);
            path.lineTo(37, 30); path.lineTo(45, 27); path.lineTo(41, 15); path.lineTo(32, 10);
            path.quadTo(24, 16, 16, 10); path.close();
            fill(SAGE); canvas.drawPath(path, paint);
            stroke(INK, 1.5f); canvas.drawPath(path, paint);
            line(canvas, 24, 15, 24, 40);
            path.reset(); path.moveTo(16, 10); path.lineTo(19, 20); path.lineTo(24, 15);
            path.lineTo(29, 20); path.lineTo(32, 10); canvas.drawPath(path, paint);
            line(canvas, 28, 28, 31, 28);
        }
        private void drawCap(Canvas canvas) {
            path.reset(); path.moveTo(9, 28); path.cubicTo(7, 6, 36, 5, 37, 28);
            path.quadTo(23, 34, 9, 28); path.close();
            fill(PEACH); canvas.drawPath(path, paint);
            stroke(INK, 1.5f); canvas.drawPath(path, paint);
            path.reset(); path.moveTo(9, 28); path.cubicTo(0, 34, 5, 39, 19, 36);
            path.lineTo(37, 28); canvas.drawPath(path, paint);
            path.reset(); path.moveTo(23, 11); path.quadTo(17, 18, 19, 29); canvas.drawPath(path, paint);
            fill(INK); canvas.drawCircle(23, 10, 1.7f, paint);
        }
        private void drawRobot(Canvas canvas) {
            stroke(INK, 1.5f); line(canvas, 24, 6, 24, 12);
            fill(PEACH); canvas.drawCircle(24, 5, 2.5f, paint);
            fill(MIST); canvas.drawRoundRect(9, 13, 39, 38, 7, 7, paint);
            stroke(INK, 1.5f); canvas.drawRoundRect(9, 13, 39, 38, 7, 7, paint);
            canvas.drawRoundRect(4, 22, 9, 29, 2, 2, paint);
            canvas.drawRoundRect(39, 22, 44, 29, 2, 2, paint);
            fill(Color.WHITE); canvas.drawRoundRect(14, 19, 34, 28, 4, 4, paint);
            fill(INK); canvas.drawCircle(19, 23.5f, 1.7f, paint); canvas.drawCircle(29, 23.5f, 1.7f, paint);
            stroke(INK, 1.5f); line(canvas, 20, 33, 28, 33);
            line(canvas, 18, 39, 18, 42); line(canvas, 30, 39, 30, 42);
        }
        private void drawObject(Canvas canvas) {
            fill(SAND); canvas.drawRoundRect(14, 9, 34, 41, 5, 5, paint);
            stroke(INK, 1.5f); canvas.drawRoundRect(14, 9, 34, 41, 5, 5, paint);
            canvas.drawOval(15, 9, 33, 14, paint);
            fill(PEACH); canvas.drawRoundRect(16, 18, 32, 34, 2, 2, paint);
            stroke(INK, 1.2f); line(canvas, 20, 24, 28, 24); line(canvas, 22, 28, 26, 28);
            line(canvas, 22, 11.5f, 26, 11.5f);
        }
        private void drawSofa(Canvas canvas) {
            fill(PEACH); canvas.drawRoundRect(9, 13, 39, 31, 6, 6, paint);
            stroke(INK, 1.5f); canvas.drawRoundRect(9, 13, 39, 31, 6, 6, paint);
            line(canvas, 24, 15, 24, 28);
            fill(SAND); canvas.drawRoundRect(5, 25, 43, 38, 4, 4, paint);
            stroke(INK, 1.5f); canvas.drawRoundRect(5, 25, 43, 38, 4, 4, paint);
            line(canvas, 12, 26, 12, 32); line(canvas, 36, 26, 36, 32); line(canvas, 12, 32, 36, 32);
            line(canvas, 10, 38, 10, 42); line(canvas, 38, 38, 38, 42);
        }
        private void drawLandscape(Canvas canvas) {
            fill(MIST); canvas.drawRoundRect(5, 9, 43, 40, 4, 4, paint);
            fill(SAND); canvas.drawCircle(32, 18, 4.5f, paint);
            path.reset(); path.moveTo(6, 34); path.lineTo(17, 21); path.lineTo(27, 33);
            path.lineTo(34, 26); path.lineTo(42, 34); path.lineTo(42, 39); path.lineTo(6, 39); path.close();
            fill(SAGE); canvas.drawPath(path, paint);
            stroke(INK, 1.5f); canvas.drawRoundRect(5, 9, 43, 40, 4, 4, paint);
            path.reset(); path.moveTo(6, 34); path.lineTo(17, 21); path.lineTo(27, 33);
            path.lineTo(34, 26); path.lineTo(42, 34); canvas.drawPath(path, paint);
        }
    }
}
