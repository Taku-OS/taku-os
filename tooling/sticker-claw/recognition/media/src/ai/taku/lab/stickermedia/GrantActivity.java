package ai.taku.lab.stickermedia;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;

/** Manage independent, read-only SAF grants. No media is queried on this screen. */
public final class GrantActivity extends Activity {
    private static final String PROVIDER = "com.android.externalstorage.documents";
    private static final int STICKERS = 101;
    private static final int IMAGES = 102;
    private static final int FILL = LinearLayout.LayoutParams.MATCH_PARENT;
    private static final int WRAP = LinearLayout.LayoutParams.WRAP_CONTENT;
    private boolean dark;
    private int canvas, surface, ink, secondary, border, neutral, warning;
    private FolderCard stickers, images;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        canvas = dark ? 0xff111216 : 0xfff6f6f4;
        surface = dark ? 0xff1d1f24 : 0xffffffff;
        ink = dark ? 0xfff5f6f8 : 0xff202124;
        secondary = dark ? 0xffb7bac3 : 0xff60636b;
        border = dark ? 0xff303239 : 0xffe6e7e6;
        neutral = dark ? 0xff2b2d33 : 0xfff1f2f3;
        warning = dark ? 0xffffb6a3 : 0xffae3524;
        getWindow().setBackgroundDrawable(new ColorDrawable(canvas));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return insets;
        });
        LinearLayout content = column();
        content.setPadding(dp(20), dp(8), dp(20), dp(28));
        int width = Math.min(dp(600), getResources().getDisplayMetrics().widthPixels);
        scroll.addView(content, new FrameLayout.LayoutParams(width, WRAP, Gravity.CENTER_HORIZONTAL));

        LinearLayout bar = row();
        Glyph back = new Glyph("back", ink);
        back.setContentDescription("返回");
        back.setFocusable(true);
        back.setBackground(ripple(surface, 24, border));
        back.setOnClickListener(v -> finish());
        bar.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        bar.addView(new View(this), new LinearLayout.LayoutParams(0, 0, 1));
        bar.addView(new Glyph("mark", ink), new LinearLayout.LayoutParams(dp(30), dp(30)));
        bar.addView(label("Taku", 18, ink, true));
        content.addView(bar, block(0));

        TextView heading = label("WhatsApp 贴纸授权", 26, ink, true);
        heading.setAccessibilityHeading(true);
        content.addView(heading, block(20));
        content.addView(label("请只选择 WhatsApp Stickers 文件夹。Taku 会在本机核对最近使用的贴纸，最多检查 32 个候选文件。", 15, secondary, false), block(8));
        stickers = new FolderCard("stickers", STICKERS, "原生贴纸", "贴纸", 0xffd75321, 0xffffeee5);
        images = new FolderCard("images", IMAGES, "聊天图片", "图片", 0xff6652cd, 0xffeeebff);
        content.addView(stickers.panel, block(22));
        content.addView(images.panel, block(14));

        LinearLayout note = row();
        note.setGravity(Gravity.TOP);
        note.addView(new Glyph("info", secondary), new LinearLayout.LayoutParams(dp(21), dp(21)));
        LinearLayout.LayoutParams copy = new LinearLayout.LayoutParams(0, WRAP, 1);
        copy.setMarginStart(dp(8));
        note.addView(label("最近使用的顺序以 WhatsApp 面板为准。目录可能包含多个会话的贴纸。授权会保留，直到你撤销。", 13, secondary, false), copy);
        content.addView(note, block(18));
        setContentView(scroll);
        WindowInsetsController controller = getWindow().getInsetsController();
        int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        if (controller != null) controller.setSystemBarsAppearance(dark ? 0 : light, light);
        scroll.requestApplyInsets();
    }

    @Override protected void onResume() {
        super.onResume();
        stickers.refresh();
        // Existing image grants remain revocable. The sticker flow never asks for photos.
        images.refresh();
        images.panel.setVisibility(StickerTree.granted(this,"images") ? View.VISIBLE : View.GONE);
    }

    private final class FolderCard {
        final String kind, noun;
        final int code;
        final LinearLayout panel = column();
        final TextView status = label("", 12, secondary, true);
        final TextView notice = label("", 13, warning, false);
        final Button action = new Button(GrantActivity.this);

        FolderCard(String kind, int code, String title, String noun, int accent, int tint) {
            this.kind = kind;
            this.code = code;
            this.noun = noun;
            panel.setPadding(dp(18), dp(18), dp(18), dp(16));
            panel.setBackground(shape(surface, 22, border));
            LinearLayout head = row();
            Glyph glyph = new Glyph(kind, accent);
            glyph.setBackground(shape(tint, 14, 0));
            head.addView(glyph, new LinearLayout.LayoutParams(dp(46), dp(46)));
            TextView name = label(title, 17, ink, true);
            name.setAccessibilityHeading(true);
            LinearLayout.LayoutParams flex = new LinearLayout.LayoutParams(0, WRAP, 1);
            flex.setMargins(dp(12), 0, dp(6), 0);
            head.addView(name, flex);
            status.setPadding(dp(10), dp(5), dp(10), dp(5));
            status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            head.addView(status);
            panel.addView(head, block(0));
            String root = StickerTree.root(kind);
            panel.addView(label(root.substring(root.lastIndexOf('/') + 1), 14, secondary, false), block(12));
            action.setAllCaps(false);
            action.setTextSize(15);
            action.setTextColor(surface);
            action.setTypeface(Typeface.DEFAULT_BOLD);
            action.setGravity(Gravity.CENTER);
            action.setStateListAnimator(null);
            action.setBackgroundTintList(null);
            action.setMinHeight(dp(48));
            action.setPadding(dp(8), dp(12), dp(8), dp(12));
            action.setOnClickListener(v -> change());
            panel.addView(action, block(12));
            notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            notice.setVisibility(View.GONE);
            panel.addView(notice, block(8));
        }

        void refresh() {
            boolean granted = StickerTree.granted(GrantActivity.this, kind);
            status.setText(granted ? "只读授权" : "未授权");
            status.setTextColor(granted ? (dark ? 0xff93e7c5 : 0xff126448) : secondary);
            status.setBackground(shape(granted ? (dark ? 0xff16382e : 0xffe3f6ee) : neutral, 20, 0));
            action.setText(granted ? "撤销" + noun + "授权" : "选择" + noun + "目录");
            action.setTextColor(granted ? warning : surface);
            action.setBackground(ripple(granted ? neutral : ink, 14, 0));
        }

        void error(String text) {
            notice.setText(text);
            notice.setVisibility(View.VISIBLE);
        }

        @SuppressWarnings("deprecation")
        void change() {
            notice.setVisibility(View.GONE);
            if (StickerTree.granted(GrantActivity.this, kind)) {
                try {
                    StickerTree.revoke(GrantActivity.this, kind);
                } catch (IOException | SecurityException e) {
                    error("未能撤销授权，请重试。");
                }
                refresh();
                if (code==IMAGES && !StickerTree.granted(GrantActivity.this, kind)) panel.setVisibility(View.GONE);
                return;
            }
            if(code!=STICKERS)return;
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                    .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                    .putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                            DocumentsContract.buildDocumentUri(PROVIDER, StickerTree.root(kind)))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            try {
                startActivityForResult(pick, code);
            } catch (ActivityNotFoundException | SecurityException e) {
                error("无法打开系统文件选择器。");
            }
        }
    }

    @SuppressWarnings("deprecation")
    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || request != STICKERS) return;
        FolderCard card = stickers;
        Uri tree = data == null ? null : data.getData();
        String id = StickerTree.root(card.kind);
        // Never persist a parent folder, sibling, another volume, or a different provider.
        if (tree == null || !DocumentsContract.buildTreeDocumentUri(PROVIDER, id).equals(tree)) {
            card.error("未授权。请只选择 " + id.substring(id.lastIndexOf('/') + 1) + " 文件夹。");
            return;
        }
        if ((data.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0) {
            card.error("没有获得该目录的读取权限。");
            return;
        }
        try {
            StickerTree.grant(this, card.kind, tree);
            card.notice.setVisibility(View.GONE);
        } catch (IOException | SecurityException e) {
            card.error("未能保留只读授权，请重新选择该目录。");
        }
        card.refresh();
    }

    private int dp(int value) { return Math.round(getResources().getDisplayMetrics().density * value); }
    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }
    private LinearLayout row() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }
    private LinearLayout.LayoutParams block(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(FILL, WRAP);
        p.topMargin = dp(top);
        return p;
    }
    private TextView label(String text, int size, int color, boolean strong) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        t.setLineSpacing(0, 1.15f);
        if (strong) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }
    private GradientDrawable shape(int color, int radius, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setCornerRadius(dp(radius));
        d.setColor(color);
        if (stroke != 0) d.setStroke(1, stroke);
        return d;
    }
    private RippleDrawable ripple(int fill, int radius, int stroke) {
        return new RippleDrawable(ColorStateList.valueOf(dark ? 0x30626670 : 0x326f7580),
                shape(fill, radius, stroke), null);
    }

    private final class Glyph extends View {
        final String icon;
        final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Path line = new Path();
        Glyph(String icon, int color) {
            super(GrantActivity.this);
            this.icon = icon;
            pen.setColor(color);
            pen.setStrokeWidth(1.8f);
            pen.setStrokeJoin(Paint.Join.ROUND);
            pen.setStrokeCap(Paint.Cap.ROUND);
            if (!"back".equals(icon)) setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }
        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            float size = Math.min(getWidth(), getHeight());
            float scale = size / ("info".equals(icon) || "mark".equals(icon) ? 25f : 38f);
            c.translate(getWidth()/2f, getHeight()/2f);
            c.scale(scale, scale);
            c.translate(-12, -12);
            line.reset();
            pen.setStyle(Paint.Style.STROKE);
            switch (icon) {
                case "back" -> {
                    c.drawLine(5, 12, 19, 12, pen);
                    line.moveTo(12, 5); line.lineTo(5, 12); line.lineTo(12, 19);
                }
                case "mark" -> {
                    pen.setStyle(Paint.Style.FILL);
                    pen.setColor(ink);
                    line.moveTo(2, 11); line.lineTo(13, 3); line.lineTo(13, 11); line.lineTo(2, 19); line.close();
                    c.drawPath(line, pen);
                    pen.setColor(0xffff612e);
                    c.drawCircle(16, 14, 5, pen);
                    return;
                }
                case "stickers" -> {
                    line.moveTo(4, 8); line.quadTo(4, 3, 9, 3); line.lineTo(15, 3); line.quadTo(21, 3, 21, 9);
                    line.lineTo(21, 14); line.lineTo(14, 21); line.lineTo(9, 21); line.quadTo(4, 21, 4, 16); line.close();
                    line.moveTo(14, 21); line.lineTo(14, 17); line.quadTo(14, 14, 17, 14); line.lineTo(21, 14);
                    c.drawPoint(9, 9, pen); c.drawPoint(15, 9, pen);
                    c.drawArc(8, 9, 16, 14, 30, 120, false, pen);
                }
                case "images" -> {
                    c.drawRoundRect(2.5f, 4, 21.5f, 20, 4, 4, pen);
                    c.drawCircle(8, 9, 1.7f, pen);
                    line.moveTo(4, 18); line.lineTo(10, 13); line.lineTo(13, 16); line.lineTo(17, 11); line.lineTo(21, 15);
                }
                case "info" -> {
                    c.drawCircle(12, 12, 9, pen); c.drawPoint(12, 8, pen);
                    c.drawLine(12, 12, 12, 16, pen);
                }
            }
            c.drawPath(line, pen);
        }
    }
}
