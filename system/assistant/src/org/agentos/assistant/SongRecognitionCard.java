// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.ScaleDrawable;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.animation.LinearInterpolator;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.agentos.assistant.SongRecognition.Phase;
import org.agentos.design.TakuButton;
import org.agentos.design.TakuButtonHierarchy;
import org.agentos.design.TakuButtonSize;
import org.agentos.design.TakuColor;
import org.agentos.design.TakuColors;
import org.agentos.design.TakuGlassDrawable;
import org.agentos.design.TakuGlassPreset;
import org.agentos.design.TakuIcon;
import org.agentos.design.TakuIcons;
import org.agentos.design.TakuRadius;
import org.agentos.design.TakuShapes;
import org.agentos.design.TakuSize;
import org.agentos.design.TakuSpace;
import org.agentos.design.TakuText;
import org.agentos.design.TakuTextStyle;
import org.agentos.design.TakuTheme;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

/** The request owns all transitions. This view only renders the current phase and sample count. */
final class SongRecognitionCard extends LinearLayout {
    private final TakuColors colors;
    private final SongRecognition job;
    private final Runnable confirm;
    private final Runnable cancel;
    private final boolean compact;
    private final ScrollView scroll;
    private final LinearLayout body;
    private Phase phase;
    private TextView title, timer, hint;
    private Signal signal;
    private ScaleDrawable fill;
    private int remaining = -1;

    SongRecognitionCard(Context context, SongRecognition job, Runnable confirm, Runnable cancel) {
        super(context);
        this.job = job;
        this.confirm = confirm;
        this.cancel = cancel;
        colors = TakuTheme.colors(this);
        var config = getResources().getConfiguration();
        compact = config.screenHeightDp < 520 || (config.fontScale > 1.3f && config.screenHeightDp < 680);
        setOrientation(VERTICAL);
        setPadding(dp(18), dp(compact ? 14 : 20), dp(18), dp(compact ? 14 : 18));
        // The full-screen window dims the entire backdrop. Keep disclosure text legible over chat bubbles.
        int surface = TakuColor.over(colors.overlaysPopupSurface,
                TakuColor.over(colors.fillsControlBackground, colors.backgroundsTranslucentPrimary));
        setBackground(new TakuGlassDrawable(this, TakuGlassPreset.LIGHT, surface, colors, TakuRadius.SHEETS));
        scroll = new ScrollView(context);
        scroll.setScrollBarStyle(SCROLLBARS_OUTSIDE_OVERLAY);
        body = new LinearLayout(context);
        body.setOrientation(VERTICAL);
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        scroll.addView(body, MATCH_PARENT, WRAP_CONTENT);
        addView(scroll, new LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1));
    }

    @Override protected void onMeasure(int width, int height) {
        int size = Math.min(dp(TakuSize.DIALOG_WIDTH), MeasureSpec.getSize(width));
        super.onMeasure(MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY), height);
    }

    void show(Phase next) {
        if (next == phase) return;
        phase = next;
        body.removeAllViews();
        scroll.scrollTo(0, 0);
        if (next == Phase.CONSENT || next == Phase.WAITING_FOR_INPUT || next == Phase.READY) {
            consent(next == Phase.CONSENT);
        } else {
            // Keep Cancel reachable even when large text or landscape requires scrolling.
            if (getChildCount() == 1) {
                addView(button(android.R.string.cancel, TakuButtonHierarchy.SECONDARY, cancel), row(compact ? 8 : 16));
            }
            progress(next);
        }
    }

    private void consent(boolean enabled) {
        if (!compact) body.addView(sourceIcon(), dp(48), dp(48));
        heading(R.string.song_title, compact ? 0 : 12);

        String question = job.ambient ? string(R.string.song_ambient, job.seconds)
                : string(job.attachment == null ? R.string.song_file_prompt : R.string.song_attachment_prompt);
        body.addView(text(question, TakuText.BODY_16, colors.labelsSecondary), row(compact ? 4 : 12));
        if (job.attachment != null) attachment();
        else if (!compact) parameters();

        disclosure();
        var save = new android.widget.CheckBox(getContext());
        save.setText(R.string.song_save_match);
        save.setTextColor(colors.labelsSecondary);
        save.setFilterTouchesWhenObscured(true);
        save.setChecked(job.saveMatch != null);
        save.setEnabled(enabled);
        save.setOnCheckedChangeListener((view, checked) ->
                job.saveMatch = checked ? HistoryRecords::saveSong : null);
        body.addView(save, row(4));
        actions(enabled);
    }

    private ImageView sourceIcon() {
        ImageView icon = new ImageView(getContext());
        int brand = colors.accentsBrand;
        if (job.ambient) TakuIcons.apply(icon, TakuIcon.MIC, brand, 24);
        else {
            icon.setImageResource(R.drawable.ic_taku_music);
            icon.setColorFilter(colors.iconsPrimary);
            icon.setScaleType(ImageView.ScaleType.CENTER);
        }
        icon.setBackground(TakuShapes.fill(getContext(), job.ambient ? tint(brand, 36) : colors.fillsControlBackground,
                TakuRadius.FULL));
        return icon;
    }

    private void disclosure() {
        String disclosure = string(R.string.song_disclosure);
        if (!job.ambient) {
            int notice = job.attachment == null ? R.string.song_file : R.string.song_attachment;
            disclosure = string(notice, job.seconds) + "\n" + disclosure;
        }
        TextView notice = text(disclosure, TakuText.BODY_12, colors.labelsSecondary);
        notice.setGravity(Gravity.START);
        inset(notice);
        body.addView(notice, row(compact ? 6 : 14));
    }

    private void actions(boolean enabled) {
        TakuButton dismiss = button(android.R.string.cancel, TakuButtonHierarchy.SECONDARY, cancel);
        int action = job.ambient ? R.string.song_listen : job.attachment == null ? R.string.song_pick : R.string.song_match;
        TakuButton accept = button(action, job.ambient ? TakuButtonHierarchy.ATTENTION : TakuButtonHierarchy.PRIMARY, confirm);
        accept.setFilterTouchesWhenObscured(true);
        accept.setEnabled(enabled);
        LinearLayout actions = new LinearLayout(getContext());
        dismiss.measure(0, 0);
        accept.measure(0, 0);
        int needed = 2 * Math.max(dismiss.getMeasuredWidth(), accept.getMeasuredWidth()) + dp(8);
        if (needed > availableWidth()) {
            actions.setOrientation(VERTICAL);
            actions.addView(dismiss, row(0));
            actions.addView(accept, row(8));
        } else {
            actions.addView(dismiss, cell(0));
            actions.addView(accept, cell(8));
        }
        body.addView(actions, row(compact ? 8 : 16));
    }

    private int availableWidth() {
        int screen = dp(getResources().getConfiguration().screenWidthDp - 2 * TakuSpace.STANDARD);
        return Math.min(dp(TakuSize.DIALOG_WIDTH), screen) - getPaddingLeft() - getPaddingRight();
    }

    private void parameters() {
        TextView length = pill(string(job.ambient ? R.string.song_clip : R.string.song_limit, job.seconds));
        TextView cost = pill(string(R.string.song_cost));
        LinearLayout pair = new LinearLayout(getContext());
        pair.setGravity(Gravity.CENTER);
        length.measure(0, 0);
        cost.measure(0, 0);
        boolean stack = length.getMeasuredWidth() + cost.getMeasuredWidth() + dp(6) > availableWidth();
        if (stack) pair.setOrientation(VERTICAL);
        pair.addView(length);
        LayoutParams gap = new LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
        if (stack) gap.topMargin = dp(6);
        else gap.setMarginStart(dp(6));
        pair.addView(cost, gap);
        body.addView(pair, row(14));
        LayoutParams provider = new LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
        provider.topMargin = dp(6);
        body.addView(pill(string(R.string.song_provider)), provider);
    }

    private TextView pill(String label) {
        TextView view = text(label, TakuText.LABEL_12, colors.labelsSecondary);
        view.setPadding(dp(12), dp(6), dp(12), dp(6));
        view.setBackground(TakuShapes.fill(getContext(), colors.fillsTagBackground, TakuRadius.FULL,
                colors.separatorsDefault, .5f));
        return view;
    }

    private void attachment() {
        LinearLayout file = new LinearLayout(getContext());
        file.setGravity(Gravity.CENTER_VERTICAL);
        inset(file);
        ImageView icon = new ImageView(getContext());
        icon.setImageResource(R.drawable.ic_taku_music);
        icon.setScaleType(ImageView.ScaleType.CENTER);
        icon.setColorFilter(colors.accentsBrand);
        icon.setBackground(TakuShapes.fill(getContext(), tint(colors.accentsBrand, 38), TakuRadius.MEDIUM_ELEMENTS));
        file.addView(icon, dp(40), dp(40));
        LinearLayout details = new LinearLayout(getContext());
        details.setOrientation(VERTICAL);
        // Preserve the complete verified name, even when only the suffix distinguishes two files.
        TextView name = text(job.attachment.name(), TakuText.LABEL_14, colors.labelsPrimary);
        name.setGravity(Gravity.START);
        details.addView(name, row(0));
        String size = Formatter.formatShortFileSize(getContext(), job.attachment.size());
        TextView info = text(string(R.string.song_attachment_info, size, job.seconds), TakuText.BODY_12, colors.labelsSecondary);
        info.setGravity(Gravity.START);
        details.addView(info, row(4));
        file.addView(details, cell(10));
        body.addView(file, row(14));
    }

    private void progress(Phase stage) {
        int step = stage == Phase.CHECKING ? 0 : stage == Phase.ACQUIRING_AUDIO ? 1 : 2;
        boolean mic = step == 1 && job.ambient;
        heading(switch (step) {
            case 0 -> R.string.song_title;
            case 1 -> mic ? R.string.song_preparing : R.string.song_reading;
            default -> R.string.song_identifying;
        }, 0);
        title.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        signal = new Signal();
        LinearLayout indicator = new LinearLayout(getContext());
        indicator.setOrientation(compact ? HORIZONTAL : VERTICAL);
        indicator.setGravity(Gravity.CENTER);
        int diameter = dp(compact ? 44 : 116);
        indicator.addView(signal, diameter, diameter);
        if (mic) {
            timer = text(time(job.seconds), TakuText.EMPHASIS_32, colors.labelsPrimary);
            timer.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            LayoutParams digits = new LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
            if (compact) digits.setMarginStart(dp(10));
            else digits.topMargin = dp(8);
            indicator.addView(timer, digits);
        }
        if (!compact) indicator.setMinimumHeight(dp(162));
        body.addView(indicator, row(compact ? 4 : 14));
        String status = switch (step) {
            case 0 -> string(R.string.song_checking);
            case 1 -> mic ? string(R.string.song_hold) : string(R.string.song_extracting, job.seconds);
            default -> string(R.string.song_matching);
        };
        hint = text(status, TakuText.BODY_14, colors.labelsSecondary);
        body.addView(hint, row(4));

        View bar = new View(getContext());
        bar.setBackground(TakuShapes.fill(getContext(), colors.fillsControlBackground, TakuRadius.FULL));
        fill = new ScaleDrawable(TakuShapes.fill(getContext(), colors.accentsBrand, TakuRadius.FULL), Gravity.START, 1f, -1f);
        bar.setForeground(fill);
        fill.setLevel(step * 10000 / 3);
        LayoutParams track = row(compact ? 6 : 16);
        track.height = dp(4);
        body.addView(bar, track);
        LinearLayout steps = new LinearLayout(getContext());
        int[] labels = { R.string.song_step_check, job.ambient ? R.string.song_step_listen : R.string.song_step_read,
                R.string.song_step_match };
        int done = TakuTheme.isDark(this) ? colors.accentsGreen
                : TakuColor.over(tint(colors.labelsSolid, 150), colors.accentsGreen);
        for (int i = 0; i < labels.length; i++) {
            int color = i < step ? done : colors.labelsPrimary;
            int bg = i < step ? tint(colors.accentsGreen, 30)
                    : i == step ? tint(colors.accentsBrand, 46) : colors.fillsTagBackground;
            String prefix = i < step ? "✓ " : i == step ? "● " : "";
            TextView item = text(prefix + string(labels[i]), TakuText.LABEL_12,
                    i > step ? colors.labelsTertiary : color);
            item.setBackground(TakuShapes.fill(getContext(), bg, TakuRadius.MEDIUM_ELEMENTS));
            item.setPadding(dp(2), dp(6), dp(2), dp(6));
            LayoutParams slot = cell(i == 0 ? 0 : 6);
            slot.height = MATCH_PARENT;
            steps.addView(item, slot);
        }
        body.addView(steps, row(compact ? 6 : 10));
    }

    void updateCapture(float fraction) {
        // No clock while waiting for the first frame. The recorder can be released before LOOKUP arrives.
        if (fraction <= 0 || phase != Phase.ACQUIRING_AUDIO || !job.ambient) return;
        if (remaining < 0) {
            title.setText(R.string.song_recording);
            signal.recording = true;
            signal.invalidate();
        }
        fill.setLevel(Math.round((1 + fraction) * 10000 / 3));
        int seconds = job.seconds - (int) (job.seconds * fraction);
        if (seconds != remaining) {
            remaining = seconds;
            timer.setText(time(seconds));
            hint.setText(string(R.string.song_remaining, seconds));
        }
    }

    private String time(int seconds) {
        return String.format(getResources().getConfiguration().getLocales().get(0), "0:%02d", seconds);
    }

    private void heading(int label, int gap) {
        title = text(string(label), TakuText.LABEL_18, colors.labelsPrimary);
        title.setAccessibilityHeading(true);
        body.addView(title, row(gap));
    }

    private void inset(View view) {
        int vertical = dp(compact ? 6 : 12);
        view.setPadding(dp(12), vertical, dp(12), vertical);
        view.setBackground(TakuShapes.fill(getContext(), colors.fillsInsetContentBackground, TakuRadius.COMPACT_CARDS));
    }

    private TakuButton button(int label, TakuButtonHierarchy hierarchy, Runnable action) {
        TakuButton button = new TakuButton(getContext());
        button.setText(label);
        button.setSize(TakuButtonSize.COMFORTABLE);
        button.setHierarchy(hierarchy);
        button.setOnClickListener(v -> {
            if (!v.isEnabled()) return;
            v.setEnabled(false);
            action.run();
        });
        return button;
    }

    private TextView text(String value, TakuTextStyle style, int color) {
        TextView view = new TextView(getContext());
        view.setText(value);
        view.setGravity(Gravity.CENTER);
        TakuTheme.text(view, style, color);
        return view;
    }

    private LayoutParams row(int gap) {
        LayoutParams params = new LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        params.topMargin = dp(gap);
        return params;
    }

    private LayoutParams cell(int gap) {
        LayoutParams params = new LayoutParams(0, WRAP_CONTENT, 1);
        params.setMarginStart(dp(gap));
        return params;
    }

    private int dp(float value) { return TakuTheme.dpInt(getContext(), value); }
    private String string(int id, Object... args) { return getResources().getString(id, args); }
    private static int tint(int rgb, int alpha) { return (rgb & 0xffffff) | (alpha << 24); }

    /** Decorative pulse only. No audio samples or levels are passed to the UI. */
    private final class Signal extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final ValueAnimator animator = ValueAnimator.ofFloat(0, 1);
        private final Drawable note;
        private boolean recording;

        Signal() {
            super(SongRecognitionCard.this.getContext());
            note = getContext().getDrawable(R.drawable.ic_taku_music).mutate();
            note.setTint(colors.iconsPrimary);
            note.setBounds(-12, -12, 12, 12);
            paint.setStrokeCap(Paint.Cap.ROUND);
            animator.setDuration(1450);
            animator.setRepeatCount(ValueAnimator.INFINITE);
            animator.setInterpolator(new LinearInterpolator());
            animator.addUpdateListener(a -> invalidate());
        }

        @Override public void onVisibilityAggregated(boolean visible) {
            super.onVisibilityAggregated(visible);
            if (visible && ValueAnimator.areAnimatorsEnabled()) animator.start();
            else animator.cancel();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.translate(getWidth() / 2f, getHeight() / 2f);
            canvas.scale(getWidth() / 116f, getHeight() / 116f);
            float phase = animator.getAnimatedFraction();
            int brand = colors.accentsBrand;
            paint.setStyle(Paint.Style.FILL);
            if (recording) {
                float wave = (float) Math.cos(phase * 2 * Math.PI);
                paint.setColor(tint(brand, 30));
                canvas.drawCircle(0, 0, 54 + 3 * wave, paint);
                paint.setColor(tint(brand, 54));
                canvas.drawCircle(0, 0, 41 + 2 * wave, paint);
                paint.setColor(brand);
                canvas.drawCircle(0, 0, 29, paint);
                paint.setColor(colors.actionsAttentionForeground);
                paint.setStrokeWidth(3.5f);
                for (int i = -2; i <= 2; i++) {
                    float h = 11 - 3 * Math.abs(i) + 3 * (float) Math.sin(phase * 4 * Math.PI + i * 2);
                    canvas.drawLine(i * 6, -h, i * 6, h, paint);
                }
            } else {
                paint.setColor(colors.fillsTagBackground);
                canvas.drawCircle(0, 0, 47, paint);
                paint.setColor(colors.fillsControlBackground);
                canvas.drawCircle(0, 0, 29, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(2);
                canvas.drawCircle(0, 0, 29, paint);
                paint.setColor(brand);
                canvas.drawArc(-29, -29, 29, 29, phase * 360 - 135, 90, false, paint);
                note.draw(canvas);
            }
        }
    }
}
