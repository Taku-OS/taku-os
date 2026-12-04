package org.agentos.lab;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.UiAutomation;
import android.graphics.Rect;
import android.os.HandlerThread;
import android.os.Looper;
import android.text.InputType;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import org.json.JSONArray;
import org.json.JSONObject;

public final class PhoneSubgoalSurfaceProbe {
    static final int MAX_WINDOWS = 12;
    static final int MAX_NODES = 1024;
    static final int MAX_DEPTH = 48;
    static final int MAX_BYTES = 512 * 1024;
    static final int MAX_LABEL = 256;

    record Reading(JSONObject json, List<AccessibilityNodeInfo> nodes) {}

    public static void main(String[] args) {
        int exit = 1;
        try {
            if (args.length != 1 || !args[0].matches("[1-9][0-9]{0,9}")) throw unavailable();
            int display = Integer.parseInt(args[0]);
            JSONObject summary;
            Looper.prepareMainLooper();
            try (Automation automation = new Automation()) {
                summary = read(automation.ui, display).json();
            }
            System.out.println(summary);
            exit = 0;
        } catch (Exception unavailable) {
            System.out.println("{\"error\":\"SURFACE_UNVERIFIED\"}");
        }
        System.exit(exit);
    }

    static final class Automation implements AutoCloseable {
        private final HandlerThread callbacks = new HandlerThread("phone-subgoal-window");
        UiAutomation ui;

        Automation() throws Exception {
            callbacks.start();
            try {
                Class<?> binder = Class.forName("android.app.IUiAutomationConnection");
                Object connection = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance();
                var constructor = UiAutomation.class.getDeclaredConstructor(Looper.class, binder);
                constructor.setAccessible(true);
                ui = constructor.newInstance(callbacks.getLooper(), connection);
                UiAutomation.class.getMethod("connect", int.class).invoke(ui, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
                AccessibilityServiceInfo service = ui.getServiceInfo();
                service.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
                ui.setServiceInfo(service);
            } catch (Exception failed) {
                close();
                throw failed;
            }
        }

        @Override public void close() throws Exception {
            try {
                if (ui != null) UiAutomation.class.getMethod("disconnect").invoke(ui);
            } finally {
                callbacks.quitSafely();
            }
        }
    }

    static Reading read(UiAutomation ui, int display) throws Exception {
        List<AccessibilityWindowInfo> windows = ui.getWindowsOnAllDisplays().get(display);
        if (display <= 0 || windows == null || windows.isEmpty() || windows.size() > MAX_WINDOWS) throw unavailable();
        JSONArray summaries = new JSONArray();
        List<AccessibilityNodeInfo> visible = new ArrayList<>();
        var traversal = new Traversal();
        for (AccessibilityWindowInfo window : windows) {
            if (window.getDisplayId() != display) throw unavailable();
            Rect bounds = new Rect();
            window.getBoundsInScreen(bounds);
            AccessibilityNodeInfo root = window.getRoot();
            if (root != null && !root.refresh()) throw unavailable();
            String pkg = root == null ? "" : Objects.toString(root.getPackageName(), "");
            JSONArray nodes = new JSONArray();
            if (root != null) collect(root, pkg, window.getId(), 0, -1, traversal, visible, nodes);
            summaries.put(new JSONObject().put("windowId", window.getId()).put("type", window.getType())
                    .put("layer", window.getLayer()).put("packageName", pkg).put("title", label(window.getTitle()))
                    .put("titleTruncated", tooLong(window.getTitle())).put("bounds", bounds(bounds))
                    .put("active", window.isActive()).put("focused", window.isFocused())
                    .put("childCount", window.getChildCount()).put("nodes", nodes));
        }
        JSONObject result = new JSONObject().put("displayId", display).put("windows", summaries);
        checkSize(result);
        return new Reading(result, List.copyOf(visible));
    }

    static final class Traversal {
        private int visited;

        void enter(int depth) throws IOException {
            if (++visited > MAX_NODES || depth > MAX_DEPTH) throw unavailable();
        }

        void checkChildren(int children) throws IOException {
            if (children > MAX_NODES - visited) throw unavailable();
        }
    }

    static void checkSize(JSONObject result) throws IOException {
        if (result.toString().getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw unavailable();
    }

    private static void collect(AccessibilityNodeInfo node, String pkg, int window, int depth, int parent,
                                Traversal traversal, List<AccessibilityNodeInfo> visible, JSONArray nodes) throws Exception {
        if (node == null) throw unavailable();
        traversal.enter(depth);
        if (node.isVisibleToUser()) {
            if (node.getWindowId() != window || !pkg.contentEquals(Objects.toString(node.getPackageName(), "")))
                throw unavailable();
            Rect rect = new Rect();
            node.getBoundsInScreen(rect);
            boolean password = password(node), sensitive = node.isAccessibilityDataSensitive();
            JSONObject summary = nodeLabels(Objects.toString(node.getClassName(), ""),
                    Objects.toString(node.getViewIdResourceName(), ""), password || sensitive ? null : node.getText(),
                    password || sensitive ? null : node.getContentDescription(),
                    password || sensitive ? null : node.getHintText(), password, sensitive);
            summary.put("parent", parent).put("bounds", bounds(rect)).put("clickable", node.isClickable())
                    .put("editable", node.isEditable()).put("enabled", node.isEnabled()).put("focused", node.isFocused())
                    .put("scrollable", node.isScrollable()).put("selected", node.isSelected()).put("checked", node.isChecked());
            parent = nodes.length();
            visible.add(node);
            nodes.put(summary);
        }
        int children = node.getChildCount();
        traversal.checkChildren(children);
        for (int i = 0; i < children; i++)
            collect(node.getChild(i), pkg, window, depth + 1, parent, traversal, visible, nodes);
    }

    static JSONObject nodeLabels(String className, String id, CharSequence text, CharSequence description,
                                 CharSequence hint, boolean password, boolean sensitive) throws Exception {
        if (className.length() > 256 || id.length() > 512) throw unavailable();
        if (password || sensitive) text = description = hint = null;
        return new JSONObject().put("className", className).put("resourceId", id)
                .put("text", label(text)).put("hasText", text != null).put("contentDesc", label(description))
                .put("hintText", label(hint)).put("labelsTruncated", tooLong(text) || tooLong(description) || tooLong(hint))
                .put("password", password).put("sensitive", sensitive);
    }

    static boolean password(AccessibilityNodeInfo node) {
        int type = node.getInputType(), inputClass = type & InputType.TYPE_MASK_CLASS;
        int variation = type & InputType.TYPE_MASK_VARIATION;
        return node.isPassword() || (inputClass == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
                || (inputClass == InputType.TYPE_CLASS_TEXT && (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
                || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD));
    }

    private static JSONArray bounds(Rect rect) {
        return new JSONArray().put(rect.left).put(rect.top).put(rect.right).put(rect.bottom);
    }

    private static boolean tooLong(CharSequence value) { return value != null && value.length() > MAX_LABEL; }

    private static String label(CharSequence value) {
        if (value == null) return "";
        if (!tooLong(value)) return value.toString();
        int end = Character.isHighSurrogate(value.charAt(MAX_LABEL - 1)) ? MAX_LABEL - 1 : MAX_LABEL;
        return value.subSequence(0, end).toString();
    }

    static String hash(String value) throws Exception {
        return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static IOException unavailable() { return new IOException("SURFACE_UNVERIFIED"); }
}
