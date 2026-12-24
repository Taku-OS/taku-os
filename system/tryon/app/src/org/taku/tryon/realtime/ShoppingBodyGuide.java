// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.content.Context;
import android.graphics.Canvas;
import android.util.TypedValue;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

import org.agentos.design.TakuColors;
import org.agentos.design.TakuText;
import org.agentos.design.TakuTheme;

/** Local positioning guide only. It performs no body detection or image processing. */
final class ShoppingBodyGuide extends View {
    private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint caption = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint captionBackground = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;
    private final RectF head = new RectF();
    private final Path body = new Path();

    ShoppingBodyGuide(Context context) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        TakuColors colors = TakuColors.DARK;
        outline.setColor(colors.labelsPrimary);
        outline.setStyle(Paint.Style.STROKE);
        outline.setStrokeWidth(1.5f * density);
        outline.setStrokeCap(Paint.Cap.ROUND);
        outline.setPathEffect(new DashPathEffect(new float[]{6 * density, 5 * density}, 0));
        shadow.set(outline);
        shadow.setColor(colors.overlaysScrim);
        shadow.setStrokeWidth(3.5f * density);
        caption.setColor(colors.labelsPrimary);
        caption.setTypeface(TakuTheme.typeface(context, TakuText.LABEL_12));
        caption.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,
                TakuText.LABEL_12.sizeSp, getResources().getDisplayMetrics()));
        caption.setTextAlign(Paint.Align.CENTER);
        captionBackground.setColor(colors.backgroundsTranslucentPrimary);
        setContentDescription("Align your head and shoulders with the outline.");
        setClickable(false);
        setFocusable(false);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float width = getWidth(), height = getHeight();
        if (width < 1 || height < 1) return;
        // Keep the head beneath the draggable status strip and the caption above controls.
        float top = Math.max(56 * density, height * .15f);
        float captionHeight = caption.descent() - caption.ascent() + 10 * density;
        float available = height - top - captionHeight - 16 * density;
        if (available < 36 * density) return;
        float center = width * .5f;
        float headWidth = Math.min(width * .25f, available * .35f);
        float headHeight = headWidth * 1.24f;
        head.set(center - headWidth / 2, top, center + headWidth / 2, top + headHeight);
        canvas.drawOval(head, shadow);
        canvas.drawOval(head, outline);

        float neck = top + headHeight;
        float shoulder = neck + available * .09f;
        float waist = top + available * .96f;
        body.rewind();
        body.moveTo(center - headWidth * .24f, neck + 3 * density);
        body.lineTo(center - headWidth * .24f, shoulder - available * .04f);
        body.cubicTo(center - width * .20f, shoulder, center - width * .33f, shoulder,
            center - width * .36f, shoulder + available * .14f);
        body.lineTo(center - width * .42f, waist);
        body.moveTo(center + headWidth * .24f, neck + 3 * density);
        body.lineTo(center + headWidth * .24f, shoulder - available * .04f);
        body.cubicTo(center + width * .20f, shoulder, center + width * .33f, shoulder,
            center + width * .36f, shoulder + available * .14f);
        body.lineTo(center + width * .42f, waist);
        body.moveTo(center - width * .26f, shoulder + available * .23f);
        body.lineTo(center - width * .25f, waist);
        body.moveTo(center + width * .26f, shoulder + available * .23f);
        body.lineTo(center + width * .25f, waist);
        canvas.drawPath(body, shadow);
        canvas.drawPath(body, outline);

        String text = "Align head & shoulders";
        if (caption.measureText(text) > width - 32 * density) text = "Align here";
        float half = caption.measureText(text) / 2 + 8 * density;
        if (half > center - 4 * density) return;
        float bottom = height - 8 * density;
        canvas.drawRoundRect(center - half, bottom - captionHeight, center + half, bottom,
                captionHeight / 2, captionHeight / 2, captionBackground);
        canvas.drawText(text, center, bottom - 5 * density - caption.descent(), caption);
    }
}
