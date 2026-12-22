package org.agentos.notebook;

import android.app.Activity;
import android.content.Context;
import android.graphics.ImageDecoder;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.view.WindowInsets;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.agentos.design.TakuHeader;
import org.agentos.design.TakuIcon;
import org.agentos.design.TakuSpace;
import org.agentos.design.TakuText;
import org.agentos.design.TakuTextStyle;
import org.agentos.design.TakuTheme;

public final class NotebookActionActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        var uri = getIntent().getData();
        if (uri == null) { finish(); return; }

        NotebookAppearance.applyToWindow(this);
        Context themed = NotebookAppearance.themed(this);
        var colors = TakuTheme.colors(themed);
        var header = new TakuHeader(themed);
        header.setTitle("Captured frame");
        header.setAction(false, TakuIcon.ARROW_LEFT, "Back", view -> finish());
        var title = line(themed, getIntent().getStringExtra("title"), TakuText.LABEL_16_TALL, colors.labelsPrimary);
        var source = line(themed, getIntent().getStringExtra("source"), TakuText.CAPTION_12_COMPACT, colors.labelsSecondary);
        var image = new ImageView(themed);
        image.setContentDescription("Original screenshot");
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);

        var content = new LinearLayout(themed);
        content.setOrientation(LinearLayout.VERTICAL);
        int side = TakuTheme.dpInt(themed, TakuSpace.STANDARD);
        content.setPadding(side, 0, side, side);
        content.addView(title);
        content.addView(source);
        var imageSize = new LinearLayout.LayoutParams(-1, 0, 1);
        imageSize.topMargin = side;
        content.addView(image, imageSize);

        var page = new LinearLayout(themed);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setOnApplyWindowInsetsListener((view, insets) -> {
            var safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return WindowInsets.CONSUMED;
        });
        page.addView(header, new LinearLayout.LayoutParams(-1, -2));
        page.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(page);

        new Thread(() -> {
            try {
                var bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(getContentResolver(), uri),
                        (decoder, info, src) -> decoder.setTargetSampleSize(2));
                showResult(() -> image.setImageBitmap(bitmap));
            } catch (Exception unavailable) {
                showResult(() -> {
                    title.setText("Screenshot unavailable");
                    source.setVisibility(View.GONE);
                });
            }
        }, "notebook-preview").start();
    }

    /** Decoding can outlast the screen; its result is then dropped. */
    private void showResult(Runnable update) {
        runOnUiThread(() -> {
            if (!isFinishing() && !isDestroyed()) update.run();
        });
    }

    private static TextView line(Context context, String text, TakuTextStyle style, int color) {
        var line = new TextView(context);
        line.setText(text);
        line.setSingleLine();
        line.setEllipsize(TextUtils.TruncateAt.END);
        TakuTheme.text(line, style, color);
        return line;
    }
}
