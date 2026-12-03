// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.observation;

import android.content.Context;
import android.graphics.PixelFormat;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import org.taku.tryon.ui.MeetingLegacyUi;

/** A non-focusable suggestion. Neither action starts a camera or a model session. */
public final class GarmentSuggestionWindow implements AutoCloseable {
    public interface Actions { void yes(); void no(); }
    private final WindowManager windows;
    private final LinearLayout view;
    private boolean attached;

    public GarmentSuggestionWindow(Context context, String category, Actions actions) {
        MeetingLegacyUi ui = new MeetingLegacyUi(context); windows = context.getSystemService(WindowManager.class);
        view = ui.column(); view.setPadding(ui.dp(16), ui.dp(13), ui.dp(16), ui.dp(12));
        view.setBackground(ui.rounded(0xfff8f7ef, 0xffd8decd, 18)); view.setElevation(ui.dp(10));
        view.setContentDescription("主动试穿建议");
        ui.add(view, ui.text("hat".equals(category) ? "想试戴这顶帽子吗？" : "想试试这件衣服吗？", 15, MeetingLegacyUi.INK, true));
        ui.space(view, 4); ui.add(view, ui.text("先确认选区，再决定是否开始实时试穿。", 12, MeetingLegacyUi.MUTED, false));
        LinearLayout choices = ui.row();
        Button yes = ui.button("好，看看", true); yes.setContentDescription("接受主动试穿建议");
        yes.setOnClickListener(v -> actions.yes()); choices.addView(yes, new LinearLayout.LayoutParams(0, ui.dp(44), 1));
        Button no = ui.button("暂不", false); no.setContentDescription("拒绝主动试穿建议");
        no.setOnClickListener(v -> actions.no()); choices.addView(no, new LinearLayout.LayoutParams(0, ui.dp(44), 1)); ui.add(view, choices);
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(ui.dp(292), -2,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.BOTTOM | Gravity.LEFT; params.x = ui.dp(14); params.y = ui.dp(206);
        params.setTitle("Taku 主动试穿建议"); windows.addView(view, params); attached = true;
    }
    @Override public void close() {
        if (!attached) return; attached = false;
        try { windows.removeViewImmediate(view); } catch (RuntimeException ignored) { }
    }
}
