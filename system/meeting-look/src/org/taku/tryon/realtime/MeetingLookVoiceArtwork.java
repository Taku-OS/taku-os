// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BlendMode;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Path;
import android.graphics.Typeface;
import java.io.IOException;
import java.io.InputStream;

/** Original Figma 58:5410 art layers, without an exported material's baked backdrop. */
final class MeetingLookVoiceArtwork {
    private static final String ASSETS = "meeting-look/voice-v54/";
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Bitmap vector2, vector3, vector4, vector5, glass, arcLeft, arcRight, cancelLabel, continueLabel;
    private final Typeface body;

    MeetingLookVoiceArtwork(Context context) {
        body = Typeface.createFromAsset(context.getAssets(), "meeting-look/hanken-regular.ttf");
        vector2 = image(context, "Vector2"); vector3 = image(context, "Vector3");
        vector4 = image(context, "Vector4"); vector5 = image(context, "Vector5");
        glass = image(context, "LiveRefractiveGlass");
        arcLeft = image(context, "LeftArc64PxGap16Px"); arcRight = image(context, "RightArc64PxGap16Px");
        cancelLabel = image(context, "label-cancel"); continueLabel = image(context, "label-continue");
    }

    void draw(Canvas canvas, float height, boolean canContinue) {
        draw(canvas, height, canContinue, false);
    }
    void draw(Canvas canvas, float height, boolean canContinue, boolean textActionMode) {
        // These complete SVG-root bounds retain the original 58px glow filter
        // extents and 32px glass/arc extents. Figma's scaleY(-1)+rotate(180)
        // transforms on Vector5/Vector2 are horizontal reflections, not vertical.
        layer(canvas, vector4, 89.54f, height - 158.89f, 246.783f, 304.424f, false, BlendMode.PLUS, 255);
        layer(canvas, vector5, -51.23f, height - 85.48f, 516.224f, 190.823f, true, BlendMode.PLUS, 255);
        layer(canvas, vector3, 70f, height - 106f, 317f, 213f, false, BlendMode.SRC_OVER, 255);
        layer(canvas, vector2, -15.88f, height - 153.753f, 442.877f, 270.753f, true, BlendMode.PLUS, 255);
        layer(canvas, glass, -95f, height - 193f, 602f, 323f, false, BlendMode.SRC_OVER, 255);
        // Figma's GLASS material creates its optical highlight separately from
        // the SVG fill/shadow. Reuse the reference HTML's 1px white94% material
        // highlight on the original Figma ellipse, not the HTML's wider ellipse.
        paint.setColor(0xf0ffffff); paint.setStrokeWidth(1f); paint.setStyle(Paint.Style.STROKE);
        canvas.drawOval(new RectF(-63f, height - 161f, 475f, height + 98f), paint);
        paint.setStyle(Paint.Style.FILL); paint.setAlpha(255);
        layer(canvas, arcLeft, -98.72f, height - 239.68f, 296.719f, 146.563f, false, BlendMode.SRC_OVER, 255);
        layer(canvas, arcRight, 214f, height - 239.68f, 296.719f, 146.563f, false, BlendMode.SRC_OVER, 255);
        // Transparent exports of the original TEXT_PATH nodes retain their
        // curved glyphs and exact bounds; no rotated straight-text substitute.
        layer(canvas, cancelLabel, 54.76611328125f, height - 207.7763671875f,
                57.064697265625f, 24.113525390625f, false, BlendMode.SRC_OVER, 255);
        if (textActionMode) {
            Path path = new Path(); path.moveTo(278f, height - 203f);
            path.cubicTo(310f, height - 202f, 348f, height - 194f, 380f, height - 181f);
            paint.setTypeface(body); paint.setTextSize(18f); paint.setColor(0xff555555);
            paint.setStyle(Paint.Style.FILL); canvas.drawTextOnPath("Text", path, 35f, 0f, paint);
        } else layer(canvas, continueLabel, 281.77197265625f, height - 210.923095703125f,
                98.64501953125f, 37.732666015625f, false, BlendMode.SRC_OVER, 255);
    }

    private void layer(Canvas canvas, Bitmap bitmap, float left, float top, float width, float height,
            boolean flipX, BlendMode blend, int alpha) {
        int count = canvas.save();
        if (flipX) canvas.scale(-1f, 1f, left + width / 2f, top + height / 2f);
        paint.setBlendMode(blend); paint.setAlpha(alpha);
        canvas.drawBitmap(bitmap, null, new RectF(left, top, left + width, top + height), paint);
        paint.setBlendMode(BlendMode.SRC_OVER); paint.setAlpha(255); canvas.restoreToCount(count);
    }

    private static Bitmap image(Context context, String name) {
        try (InputStream input = context.getAssets().open(ASSETS + name + ".png")) {
            BitmapFactory.Options options = new BitmapFactory.Options(); options.inScaled = false;
            Bitmap value = BitmapFactory.decodeStream(input, null, options);
            if (value == null) throw new IllegalStateException("Invalid Figma artwork: " + name);
            return value;
        } catch (IOException missing) { throw new IllegalStateException("Missing Figma artwork: " + name, missing); }
    }
}
