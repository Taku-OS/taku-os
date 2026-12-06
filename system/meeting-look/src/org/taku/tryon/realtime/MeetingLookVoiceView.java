// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.RuntimeShader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.os.Build;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.IOException;
import java.io.InputStream;

/** Native, width-scaled implementation of the compact voice layer in Figma 58:5408. */
final class MeetingLookVoiceView extends FrameLayout {
    interface Listener {
        void expand();
        void cancel();
        void keepTalking();
        void finish();
        void suggestion(String value);
        default void text() { }
    }

    private static final String ASSETS = "meeting-look/voice-v54/";
    private final Listener listener;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Typeface body, medium;
    private final Bitmap expandIcon;
    private final MeetingLookVoiceArtwork artwork;
    private final Header header;
    private final Waveform waveform;
    private final TextView transcript;
    private final Button cancel, keepTalking;
    private MeetingLookVoiceGeometry geometry;
    private String phase = "speech_preparing", titleOverride;
    private boolean canContinue, canSuggest, textActionMode;
    private float level;

    MeetingLookVoiceView(Context context, Listener listener) {
        super(context); this.listener = listener;
        setWillNotDraw(false); setClipChildren(true); setClipToPadding(false);
        setClickable(true);
        setBackgroundColor(Color.TRANSPARENT);
        body = Typeface.createFromAsset(context.getAssets(), "meeting-look/hanken-regular.ttf");
        medium = Typeface.createFromAsset(context.getAssets(), "meeting-look/hanken-medium.ttf");
        artwork = new MeetingLookVoiceArtwork(context);
        expandIcon = image("ExpandAndCollapse");
        header = new Header(context); addView(header);
        waveform = new Waveform(context); waveform.setContentDescription("Finish speaking");
        waveform.setOnClickListener(view -> listener.finish()); addView(waveform);
        transcript = new TextView(context); transcript.setTypeface(body);
        transcript.setIncludeFontPadding(false); transcript.setGravity(Gravity.CENTER);
        transcript.setLetterSpacing(-.01f); transcript.setTextColor(0xcc000000);
        transcript.setMaxLines(4); transcript.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        addView(transcript);
        cancel = semanticButton(context, "Cancel voice input", listener::cancel); addView(cancel);
        keepTalking = semanticButton(context, "Keep talking", () -> { if (textActionMode) listener.text(); else listener.keepTalking(); }); addView(keepTalking);
    }

    void setSuggestions(String[] values) { header.setSuggestions(values == null ? new String[0] : values); }
    void setTitle(String value) { titleOverride = value; updateTitle(); }
    void setTextActionMode(boolean value) {
        textActionMode = value; keepTalking.setContentDescription(value ? "Switch to text input" : "Keep talking");
        keepTalking.setEnabled(value || canContinue); invalidate();
    }
    String releaseActionAt(float screenX, float screenY) {
        if (getVisibility() != View.VISIBLE) return "finish";
        for (View action : new View[]{cancel, keepTalking}) {
            int[] location = new int[2]; action.getLocationOnScreen(location);
            if (screenX >= location[0] && screenX <= location[0] + action.getWidth()
                    && screenY >= location[1] && screenY <= location[1] + action.getHeight())
                return action == cancel ? "cancel" : textActionMode ? "text" : "finish";
        }
        return "finish";
    }
    void setLevel(float value) {
        level = Math.max(0f, Math.min(1f, value)); waveform.invalidate();
    }

    void setState(String phase, String partial, boolean canContinue, boolean canSuggest) {
        render(phase, partial, level, canContinue, canSuggest);
    }

    void render(String phase, String partial, float level, boolean canContinue, boolean canSuggest) {
        this.phase = phase == null ? "speech_preparing" : phase;
        this.canContinue = canContinue; this.canSuggest = canSuggest;
        String value = partial == null ? "" : partial.trim();
        String display = value.isEmpty() ? "" : "“" + unquote(value) + "”";
        boolean textChanged = !TextUtils.equals(transcript.getText(), display);
        if (textChanged) transcript.setText(display);
        transcript.setContentDescription(value);
        keepTalking.setEnabled(textActionMode || canContinue); waveform.setEnabled("listening".equals(this.phase));
        header.setSuggestionsEnabled(canSuggest); updateTitle(); setLevel(level);
        if (textChanged) requestLayout(); invalidate();
    }

    private static String unquote(String value) {
        if (value.length() > 1 && (value.startsWith("“") && value.endsWith("”")
                || value.startsWith("\"") && value.endsWith("\""))) return value.substring(1, value.length() - 1);
        return value;
    }

    private void updateTitle() {
        String title = titleOverride != null ? titleOverride : "listening".equals(phase)
                ? "Taku is listening, how can I help you?" : "speech_processing".equals(phase)
                ? "Listening to your request…" : "Preparing voice input…";
        if (!TextUtils.equals(header.title.getText(), title)) header.title.setText(title);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec), height = MeasureSpec.getSize(heightSpec);
        setMeasuredDimension(width, height);
        if (width <= 0 || height <= 0) return;
        geometry = new MeetingLookVoiceGeometry(width, height);
        float scale = geometry.scale;
        header.measure(exact(geometry.px(MeetingLookVoiceGeometry.CARD_WIDTH)),
                exact(geometry.px(MeetingLookVoiceGeometry.CARD_HEIGHT)));
        transcript.setTextSize(TypedValue.COMPLEX_UNIT_PX, 18f * scale);
        transcript.setLineHeight(geometry.px(MeetingLookVoiceGeometry.TRANSCRIPT_LINE));
        transcript.measure(exact(geometry.px(372f)), MeasureSpec.makeMeasureSpec(geometry.px(112f), MeasureSpec.AT_MOST));
        int lines = Math.max(1, Math.min(4, transcript.getLineCount()));
        transcript.measure(exact(geometry.px(372f)), exact(geometry.px(lines * MeetingLookVoiceGeometry.TRANSCRIPT_LINE)));
        waveform.measure(exact(geometry.px(90f)), exact(geometry.px(48f)));
        cancel.measure(exact(geometry.px(198f)), exact(geometry.px(126f)));
        keepTalking.measure(exact(geometry.px(198f)), exact(geometry.px(126f)));
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        if (geometry == null) return;
        place(header, 8f, 8f);
        float textHeight = Math.max(MeetingLookVoiceGeometry.TRANSCRIPT_LINE, transcript.getMeasuredHeight() / geometry.scale);
        float waveTop = geometry.waveformTop(textHeight);
        place(waveform, 161f, waveTop - 10f);
        place(transcript, 20f, geometry.transcriptTop(textHeight));
        place(cancel, 0f, geometry.actionTop()); place(keepTalking, 214f, geometry.actionTop());
    }

    private void place(View view, float x, float y) {
        int left = geometry.px(x), top = geometry.px(y);
        view.layout(left, top, left + view.getMeasuredWidth(), top + view.getMeasuredHeight());
    }
    private static int exact(int value) { return MeasureSpec.makeMeasureSpec(value, MeasureSpec.EXACTLY); }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (geometry == null) return;
        int count = canvas.save(); canvas.scale(geometry.scale, geometry.scale);
        float height = geometry.logicalHeight;
        canvas.clipRect(0f, geometry.bottomTop(), 412f, height);
        artwork.draw(canvas, height, canContinue, textActionMode);
        canvas.restoreToCount(count);
    }

    private Bitmap image(String name) {
        try (InputStream input = getContext().getAssets().open(ASSETS + name + ".png")) {
            BitmapFactory.Options options = new BitmapFactory.Options(); options.inScaled = false;
            Bitmap value = BitmapFactory.decodeStream(input, null, options);
            if (value == null) throw new IllegalStateException("Invalid Figma asset: " + name);
            return value;
        } catch (IOException missing) { throw new IllegalStateException("Missing Figma asset: " + name, missing); }
    }

    private Button semanticButton(Context context, String description, Runnable action) {
        Button button = new Button(context) {
            @Override protected void onDraw(Canvas canvas) { /* Artwork is rendered in the parent at the original coordinates. */ }
        };
        button.setText(""); button.setContentDescription(description); button.setBackgroundColor(Color.TRANSPARENT);
        button.setStateListAnimator(null); button.setMinHeight(0); button.setMinimumHeight(0);
        button.setMinWidth(0); button.setMinimumWidth(0); button.setPadding(0, 0, 0, 0);
        button.setOnClickListener(view -> action.run()); return button;
    }

    private final class Header extends FrameLayout {
        private final TextView title;
        private final Button expand;
        private final HorizontalScrollView scroll;
        private final LinearLayout suggestions;
        private float scale = 1f;
        private boolean styleNeeded = true;
        private RuntimeShader edgeShader;

        Header(Context context) {
            super(context); setWillNotDraw(false); setClipToOutline(true); setClipChildren(true);
            title = new TextView(context); title.setIncludeFontPadding(false); title.setGravity(Gravity.CENTER_VERTICAL);
            title.setTypeface(body); title.setTextColor(0xccffffff); title.setLetterSpacing(-.01f);
            title.setSingleLine(true); addView(title);
            expand = semanticButton(context, "Expand conversation", listener::expand); addView(expand);
            scroll = new HorizontalScrollView(context); scroll.setHorizontalScrollBarEnabled(false);
            scroll.setOverScrollMode(View.OVER_SCROLL_NEVER); scroll.setClipToPadding(false);
            suggestions = new LinearLayout(context); suggestions.setOrientation(LinearLayout.HORIZONTAL);
            suggestions.setGravity(Gravity.CENTER_VERTICAL); scroll.addView(suggestions,
                    new HorizontalScrollView.LayoutParams(-2, -1)); addView(scroll);
        }

        void setSuggestions(String[] values) {
            suggestions.removeAllViews();
            for (String value : values) {
                if (value == null || value.isBlank()) continue;
                Button chip = new Button(getContext()); chip.setAllCaps(false); chip.setText(value);
                chip.setTypeface(medium); chip.setTextColor(0xebffffff); chip.setIncludeFontPadding(false);
                chip.setGravity(Gravity.CENTER); chip.setLetterSpacing(-.01f); chip.setSingleLine(true);
                chip.setStateListAnimator(null); chip.setMinHeight(0); chip.setMinimumHeight(0);
                chip.setMinWidth(0); chip.setMinimumWidth(0);
                chip.setOnClickListener(view -> listener.suggestion(value));
                suggestions.addView(chip, new LinearLayout.LayoutParams(-2, -1));
            }
            setSuggestionsEnabled(canSuggest); styleNeeded = true; requestLayout();
        }
        void setSuggestionsEnabled(boolean enabled) {
            for (int index = 0; index < suggestions.getChildCount(); index++) {
                View chip = suggestions.getChildAt(index); chip.setEnabled(enabled); chip.setAlpha(enabled ? 1f : .42f);
            }
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int width = MeasureSpec.getSize(widthSpec);
            float nextScale = width / 396f;
            boolean restyle = styleNeeded || Math.abs(scale - nextScale) > .0001f;
            scale = nextScale;
            setMeasuredDimension(width, MeasureSpec.getSize(heightSpec));
            if (restyle) {
                GradientDrawable card = new GradientDrawable(); card.setColor(0xeb000000);
                card.setCornerRadius(40f * scale); setBackground(card);
                title.setTextSize(TypedValue.COMPLEX_UNIT_PX, 18f * scale); title.setLineHeight(Math.round(27.9f * scale));
            }
            title.measure(exact(Math.round(364f * scale)), exact(Math.round(27.9f * scale)));
            expand.measure(exact(Math.round(44f * scale)), exact(Math.round(44f * scale)));
            for (int index = 0; restyle && index < suggestions.getChildCount(); index++) {
                Button chip = (Button) suggestions.getChildAt(index);
                chip.setTextSize(TypedValue.COMPLEX_UNIT_PX, 16f * scale); chip.setLineHeight(Math.round(24f * scale));
                chip.setPadding(Math.round(12f * scale), Math.round(8f * scale), Math.round(12f * scale), Math.round(8f * scale));
                GradientDrawable shape = new GradientDrawable(); shape.setColor(0x14ffffff); shape.setCornerRadius(9999f);
                chip.setBackground(shape);
                LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) chip.getLayoutParams();
                params.height = Math.round(40f * scale); params.rightMargin = Math.round(8f * scale); chip.setLayoutParams(params);
            }
            scroll.measure(exact(Math.round(380f * scale)), exact(Math.round(40f * scale)));
            if (restyle) applyEdgeRefraction();
            styleNeeded = false;
        }

        @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            layout(title, 16f, 52f); layout(expand, 342f, 10f); layout(scroll, 16f, 95.9f);
        }
        private void layout(View view, float left, float top) {
            int x = Math.round(left * scale), y = Math.round(top * scale);
            view.layout(x, y, x + view.getMeasuredWidth(), y + view.getMeasuredHeight());
        }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas); int count = canvas.save(); canvas.scale(scale, scale);
            paint.setColor(Color.WHITE);
            canvas.drawRoundRect(24f, 26f, 30f, 38f, 3f, 3f, paint);
            canvas.drawRoundRect(34f, 26f, 40f, 38f, 3f, 3f, paint);
            paint.setColor(Color.WHITE);
            canvas.drawBitmap(expandIcon, null, new RectF(354f, 22f, 374f, 42f), paint);
            canvas.restoreToCount(count);
        }

        private void applyEdgeRefraction() {
            if (Build.VERSION.SDK_INT < 33) return;
            // Native AGSL translation of the authored Figma Edge Refraction
            // shader (dispersion .4, flare .25), restricted to its 16px band.
            if (edgeShader == null) edgeShader = new RuntimeShader(
                    "uniform shader content; uniform float2 size; uniform float band; uniform float pad;\n"
                    + "half4 main(float2 p) {\n"
                    + "  if (p.x < size.x-band) return content.eval(p);\n"
                    + "  float t=smoothstep(0.,1.,(p.x-size.x+band)/band);\n"
                    + "  float stretch=1.+.25*t*t;\n"
                    + "  float y=(p.y+pad-(size.y+2.*pad)*.5)/stretch+(size.y+2.*pad)*.5-pad;\n"
                    + "  float shift=.4*t*t;\n"
                    + "  half4 cr=content.eval(float2(p.x,clamp(y+shift,0.,size.y)));\n"
                    + "  half4 cg=content.eval(float2(p.x,clamp(y,0.,size.y)));\n"
                    + "  half4 cb=content.eval(float2(p.x,clamp(y-shift,0.,size.y)));\n"
                    + "  return half4(cr.r,cg.g,cb.b,max(cr.a,max(cg.a,cb.a)));\n"
                    + "}");
            edgeShader.setFloatUniform("size", 380f * scale, 40f * scale);
            edgeShader.setFloatUniform("band", 16f * scale); edgeShader.setFloatUniform("pad", 5f * scale);
            scroll.setRenderEffect(RenderEffect.createRuntimeShaderEffect(edgeShader, "content"));
        }
    }

    private final class Waveform extends View {
        Waveform(Context context) { super(context); setFocusable(true); setClickable(true); }
        @Override protected void onDraw(Canvas canvas) {
            if (geometry == null) return;
            float scale = geometry.scale;
            paint.setColor(0xff1b1b1b); paint.setStyle(Paint.Style.FILL);
            float start = getWidth() / 2f - 33f * scale;
            for (int index = 0; index < MeetingLookVoiceGeometry.WAVE_BARS.length; index++) {
                float profile = MeetingLookVoiceGeometry.WAVE_BARS[index];
                float height = (4f + (profile - 4f) * (.35f + .65f * level)) * scale;
                float x = start + index * 7f * scale, y = (getHeight() - height) / 2f;
                canvas.drawRoundRect(x, y, x + 3f * scale, y + height, 1.5f * scale, 1.5f * scale, paint);
            }
        }
    }
}
