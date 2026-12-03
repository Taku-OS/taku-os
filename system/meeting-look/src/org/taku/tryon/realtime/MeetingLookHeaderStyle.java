// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

/** The authored compact-header mark and chips, independent of the page's action buttons. */
final class MeetingLookHeaderStyle {
    private MeetingLookHeaderStyle() { }

    /** Native View equivalent of Home DynamicIsland: bodySm header, bodyXl message. */
    static void workingText(TextView header, TextView message) {
        float scale = header.getResources().getDisplayMetrics().scaledDensity;
        header.setTextSize(12); header.setTextColor(0xa3ffffff);
        header.setIncludeFontPadding(false); header.setLetterSpacing(-.01f);
        header.setLineHeight(Math.round(12 * 1.3f * scale));
        message.setTextSize(18); message.setTextColor(0xccffffff);
        message.setIncludeFontPadding(false); message.setLetterSpacing(-.01f);
        message.setLineHeight(Math.round(18 * 1.55f * scale));
    }

    static int workingSurface(Context context) {
        // Home's Content/900 composited over Main/Canvas, made opaque to avoid text bleed.
        boolean dark = (context.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        return dark ? 0xff020202 : 0xff121212;
    }

    static View listeningMark(Context context) {
        return new View(context) {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            {
                setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                paint.setColor(Color.WHITE);
            }

            @Override protected void onDraw(Canvas canvas) {
                super.onDraw(canvas);
                float density = getResources().getDisplayMetrics().density;
                // Header padding is 16dp; the mark begins at x=24dp, y=26dp.
                float top = getHeight() / 2f - 4f * density;
                float bottom = top + 12f * density;
                canvas.drawRoundRect(8f * density, top, 14f * density, bottom,
                        3f * density, 3f * density, paint);
                canvas.drawRoundRect(18f * density, top, 24f * density, bottom,
                        3f * density, 3f * density, paint);
            }
        };
    }

    static View workingMark(Context context) {
        return new View(context) {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            {
                setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            }

            @Override protected void onDraw(Canvas canvas) {
                float density = getResources().getDisplayMetrics().density;
                float x = getWidth() / 2f, y = getHeight() / 2f;
                for (int row = -1; row <= 1; row++) {
                    for (int column = -1; column <= 1; column++) {
                        paint.setColor(row == 0 && column == 0 ? Color.WHITE : 0xffa0a0a0);
                        canvas.drawCircle(x + column * 4.5f * density, y + row * 4.5f * density,
                                1.6f * density, paint);
                    }
                }
            }
        };
    }

    static Button suggestion(Context context, String label, Typeface typeface) {
        float density = context.getResources().getDisplayMetrics().density;
        Button button = new Button(context);
        button.setText(label); button.setAllCaps(false); button.setSingleLine(true);
        button.setTypeface(typeface); button.setTextSize(16); button.setTextColor(0xebffffff);
        button.setIncludeFontPadding(false); button.setLetterSpacing(-.01f);
        button.setGravity(Gravity.CENTER); button.setLineHeight(Math.round(24f * density));
        button.setMinHeight(0); button.setMinimumHeight(0);
        button.setMinWidth(0); button.setMinimumWidth(0); button.setStateListAnimator(null);
        button.setPadding(Math.round(12f * density), Math.round(8f * density),
                Math.round(12f * density), Math.round(8f * density));
        GradientDrawable background = new GradientDrawable();
        background.setColor(0xff232323); background.setCornerRadius(20f * density);
        button.setBackground(background);
        return button;
    }
}
