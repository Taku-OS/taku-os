package org.taku.widgets;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.*;
import android.net.Uri;
import android.os.Bundle;
import android.widget.RemoteViews;
import org.json.JSONArray;
import org.json.JSONObject;
import org.taku.widgetkit.Card;

/** Primary-only RemoteViews shelf with native song-management dialogs. */
public final class MusicShelfWidget extends AppWidgetProvider {
    private static final int[] TARGETS = {R.id.music_slot_0, R.id.music_slot_1, R.id.music_slot_2,
        R.id.music_slot_3, R.id.music_slot_4, R.id.music_slot_5,
        R.id.music_slot_6, R.id.music_slot_7, R.id.music_slot_8};

    @Override public void onUpdate(Context context, AppWidgetManager manager, int[] ids) {
        renderAll(context, manager, ids);
    }

    @Override public void onAppWidgetOptionsChanged(Context context, AppWidgetManager manager, int id, Bundle options) {
        render(context, manager, id);
    }

    static void update(Context context) {
        AppWidgetManager manager = AppWidgetManager.getInstance(context);
        renderAll(context, manager, manager.getAppWidgetIds(new ComponentName(context, MusicShelfWidget.class)));
    }

    private static void renderAll(Context context, AppWidgetManager manager, int[] ids) {
        for (int id : ids) render(context, manager, id);
    }

    private static synchronized void render(Context context, AppWidgetManager manager, int widgetId) {
        Card card = new Card(context, widgetId);
        float w = card.w, h = card.h;
        SilverMaterial.drawSilver(card.canvas, new RectF(0, 0, w, h), 1f);
        JSONArray slots = MusicShelfStore.slots(context);
        float left = w * .08f, right = w * .92f, top = h * .07f;
        float usableH = h * .83f, rowGap = usableH * .07f;
        float rowH = (usableH - rowGap * 2) / 3;
        float colGap = (right - left) * .07f;
        float cellW = (right - left - colGap * 2) / 3;
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.music_shelf);
        StringBuilder description = new StringBuilder("Record shelf");
        for (int i = 0; i < TARGETS.length; i++) {
            JSONObject record = slots.optJSONObject(i);
            float x = left + (i % 3) * (cellW + colGap), y = top + (i / 3) * (rowH + rowGap);
            float size = Math.min(cellW, rowH);
            x += (cellW - size) / 2; y += rowH - size;
            Bitmap art = record == null ? null : MusicShelfStore.art(context, record);
            drawItem(card.canvas, card.paint, art, new RectF(x, y, x + size, y + size), i % 2 == 0, record != null);
            Intent open = new Intent(context, MusicShelfActionsActivity.class)
                .setData(Uri.parse("taku-music://widget/" + widgetId + "/slot/" + i))
                .putExtra("slot", i);
            views.setOnClickPendingIntent(TARGETS[i], PendingIntent.getActivity(context, widgetId * 16 + i,
                open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
            String label = record == null ? "Add a track to slot " + (i + 1) : record.optString("title", "Record");
            views.setContentDescription(TARGETS[i], label);
            if (record != null) description.append(", ").append(label);
        }
        for (int row = 0; row < 3; row++) drawRail(card.canvas, card.paint,
            new RectF(w * .055f, top + row * (rowH + rowGap) + rowH - h * .018f,
                w * .945f, top + row * (rowH + rowGap) + rowH + h * .021f), w, h);
        views.setImageViewBitmap(R.id.music_image, card.bitmap);
        views.setContentDescription(R.id.music_image, description.toString());
        float density = context.getResources().getDisplayMetrics().density;
        views.setViewPadding(R.id.music_slots, Math.round(w * .06f * density),
            Math.round(h * .055f * density), Math.round(w * .06f * density), Math.round(h * .07f * density));
        manager.updateAppWidget(widgetId, views);
    }

    private static void drawItem(Canvas canvas, Paint paint, Bitmap art, RectF r, boolean vinyl, boolean occupied) {
        paint.setShader(null); paint.setStyle(Paint.Style.FILL);
        if (!occupied) {
            paint.setColor(0x48ffffff); canvas.drawRoundRect(r, 4, 4, paint);
            paint.setColor(0x48000000); paint.setStrokeWidth(1.2f);
            float d = r.width() * .10f;
            canvas.drawLine(r.centerX() - d, r.centerY(), r.centerX() + d, r.centerY(), paint);
            canvas.drawLine(r.centerX(), r.centerY() - d, r.centerX(), r.centerY() + d, paint);
            return;
        }
        paint.setShadowLayer(3, 1.5f, 3, 0x60000000);
        paint.setColor(0xffd5d5d5);
        if (vinyl) canvas.drawCircle(r.centerX(), r.centerY(), r.width() / 2, paint);
        else canvas.drawRoundRect(r, 1.5f, 1.5f, paint);
        paint.clearShadowLayer();
        if (vinyl) {
            int tint = sampleColor(art);
            paint.setShader(new SweepGradient(r.centerX(), r.centerY(),
                new int[]{mix(tint, 0xff000000, .38f), mix(tint, 0xffffffff, .5f), tint,
                    mix(tint, 0xff000000, .28f), mix(tint, 0xffffffff, .35f), tint,
                    mix(tint, 0xff000000, .38f)}, null));
            canvas.drawCircle(r.centerX(), r.centerY(), r.width() / 2, paint); paint.setShader(null);
            paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(.5f); paint.setColor(0x24ffffff);
            for (float radius = r.width() * .29f; radius < r.width() * .49f; radius += 2.2f)
                canvas.drawCircle(r.centerX(), r.centerY(), radius, paint);
            paint.setStyle(Paint.Style.FILL);
            float size = r.width() * .51f;
            // The complete cover remains visible inside the record label.
            drawArt(canvas, paint, art, new RectF(r.centerX() - size / 2, r.centerY() - size / 2,
                r.centerX() + size / 2, r.centerY() + size / 2));
        } else drawArt(canvas, paint, art, r);
    }

    private static void drawArt(Canvas canvas, Paint paint, Bitmap art, RectF rect) {
        paint.setShader(null); paint.setColor(0xffeeeeee); canvas.drawRect(rect, paint);
        if (art == null) return;
        float scale = Math.min(rect.width() / art.getWidth(), rect.height() / art.getHeight());
        float w = art.getWidth() * scale, h = art.getHeight() * scale;
        canvas.drawBitmap(art, null, new RectF(rect.centerX() - w / 2, rect.centerY() - h / 2,
            rect.centerX() + w / 2, rect.centerY() + h / 2), paint);
    }

    private static int sampleColor(Bitmap art) {
        if (art == null) return 0xffbcbcbc;
        long red = 0, green = 0, blue = 0; int count = 0;
        for (int y = 1; y < 8; y++) for (int x = 1; x < 8; x++) {
            int color = art.getPixel(art.getWidth() * x / 8, art.getHeight() * y / 8);
            red += Color.red(color); green += Color.green(color); blue += Color.blue(color); count++;
        }
        return Color.rgb((int)(red / count), (int)(green / count), (int)(blue / count));
    }

    private static int mix(int a, int b, float amount) {
        return Color.rgb(Math.round(Color.red(a) * (1 - amount) + Color.red(b) * amount),
            Math.round(Color.green(a) * (1 - amount) + Color.green(b) * amount),
            Math.round(Color.blue(a) * (1 - amount) + Color.blue(b) * amount));
    }

    private static void drawRail(Canvas canvas, Paint paint, RectF r, float w, float h) {
        paint.setStyle(Paint.Style.FILL); paint.setShadowLayer(5, 0, 4, 0x50000000);
        paint.setColor(0xffbdbdbd); canvas.drawRect(r, paint); paint.clearShadowLayer();
        paint.setShader(new LinearGradient(0, r.top, 0, r.bottom,
            new int[]{0xfffafafa, 0xff969696, 0xaac7c7c7, 0xffefefef, 0xff787878},
            new float[]{0, .12f, .5f, .88f, 1}, Shader.TileMode.CLAMP));
        canvas.drawRect(r, paint); paint.setShader(null);
        for (float x : new float[]{r.left + w * .012f, r.right - w * .018f}) {
            RectF clamp = new RectF(x, r.top - h * .012f, x + w * .013f, r.bottom + h * .012f);
            paint.setShader(new LinearGradient(clamp.left, 0, clamp.right, 0,
                new int[]{0xff888888, 0xfff5f5f5, 0xffa8a8a8}, null, Shader.TileMode.CLAMP));
            canvas.drawRoundRect(clamp, 1, 1, paint); paint.setShader(null);
        }
    }
}
