package org.agentos.assistant;

import android.app.ActivityManager;
import android.content.Context;
import android.view.accessibility.AccessibilityNodeInfo;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;

/** Reads the phone and exact branch identity on the broker-owned Yelp display. */
final class DiningYelpPhoneRead {
    static final String PACKAGE = "com.yelp.android";

    private DiningYelpPhoneRead() {}

    static String read(Context context, JSONObject target, String name, String address) throws Exception {
        requireTask(context, target);
        List<String> labels = DiningPollUi.read(ui -> {
            List<String> values = new ArrayList<>();
            collect(DiningPollUi.root(ui, target.getInt("displayId"), PACKAGE), values, 0);
            return values;
        });
        requireTask(context, target);
        return DiningPhoneEvidence.branchNumber(name, address, labels);
    }

    private static void requireTask(Context context, JSONObject target) throws Exception {
        if (!PACKAGE.equals(target.optString("packageName")) || target.optInt("displayId", -1) <= 0) {
            throw new IOException("DINING_YELP_TASK_CHANGED");
        }
        for (ActivityManager.RunningTaskInfo task : context.getSystemService(ActivityManager.class).getRunningTasks(100)) {
            if (DiningPollUi.display(task) != target.getInt("displayId") || task.topActivity == null) continue;
            if (PACKAGE.equals(task.topActivity.getPackageName()) && task.taskId == target.getInt("taskId")
                    && task.getClass().getField("userId").getInt(task) == target.getInt("userId")) return;
            break;
        }
        throw new IOException("DINING_YELP_TASK_CHANGED");
    }

    private static void collect(AccessibilityNodeInfo node, List<String> values, int depth) throws IOException {
        if (depth > 40 || values.size() > 512) throw new IOException("DINING_YELP_PHONE_UNVERIFIED");
        if (!node.isVisibleToUser() || !PACKAGE.equals(DiningPollUi.value(node.getPackageName()))) return;
        String text = DiningPollUi.value(node.getText()), description = DiningPollUi.value(node.getContentDescription());
        String id = DiningPollUi.value(node.getViewIdResourceName()).toLowerCase(java.util.Locale.ROOT);
        boolean phoneField = id.contains("phone") || id.contains("telephone");
        if (!text.isEmpty()) values.add(phoneField && text.matches("[+0-9(). -]+") ? "Phone: " + text : text);
        if (!description.isEmpty() && !description.equals(text)) values.add(description);
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) collect(child, values, depth + 1);
        }
    }
}
