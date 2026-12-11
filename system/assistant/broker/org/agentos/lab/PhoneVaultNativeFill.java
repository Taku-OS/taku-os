package org.agentos.lab;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.UiAutomation;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.SparseArray;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Isolated native Android blind-fill helper using UiAutomation ACTION_SET_TEXT exclusively.
 * Zero ClipboardManager writes, zero `/system/bin/input text` argv secrets, zero plaintext logging.
 */
public final class PhoneVaultNativeFill {
    private static final String MARKER = "TAKU_VAULT_NATIVE:";

    static JSONObject fill(int displayId, String expectedPackage, JSONArray entries) throws Exception {
        PhoneTextInput.AUTOMATION_LOCK.lockInterruptibly();
        try {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            return fillLocked(displayId, expectedPackage, entries);
        } finally {
            PhoneTextInput.AUTOMATION_LOCK.unlock();
        }
    }

    private static JSONObject fillLocked(int displayId, String expectedPackage, JSONArray entries) throws Exception {
        ProcessBuilder builder = new ProcessBuilder("/system/bin/app_process", "/system/bin",
                PhoneVaultNativeFill.class.getName());
        builder.environment().put("CLASSPATH", System.getProperty("java.class.path"));
        Process helper = builder.redirectErrorStream(true).start();
        OutputStream input = helper.getOutputStream();
        try {
            JSONObject req = new JSONObject()
                    .put("displayId", displayId)
                    .put("expectedPackage", expectedPackage)
                    .put("entries", entries);
            input.write(req.toString().getBytes(StandardCharsets.UTF_8));
            input.close();
            if (!helper.waitFor(15, TimeUnit.SECONDS)) throw new IOException("TIMEOUT");
            String text;
            try (InputStream out = helper.getInputStream()) {
                text = new String(out.readNBytes(65536), StandardCharsets.UTF_8).trim();
            }
            int at = text.indexOf(MARKER);
            if (at < 0) throw new IOException("NATIVE_FILL_FAILED");
            return new JSONObject(text.substring(at + MARKER.length()));
        } finally {
            try { input.close(); } catch (IOException ignored) {}
            if (helper.isAlive()) helper.destroyForcibly();
        }
    }

    public static void main(String[] args) {
        try {
            Looper.prepareMainLooper();
            byte[] bytes = System.in.readNBytes(131073);
            if (bytes.length > 131072) throw new IOException("INVALID_ARGUMENT");
            JSONObject req = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            int displayId = req.getInt("displayId");
            String expectedPackage = req.getString("expectedPackage");
            JSONArray entries = req.getJSONArray("entries");
            JSONObject result = performNativeFill(displayId, expectedPackage, entries);
            System.out.println(MARKER + result.toString());
            System.exit(0);
        } catch (Exception err) {
            String code = (err.getMessage() != null && err.getMessage().matches("[A-Z_]+"))
                    ? err.getMessage() : "NATIVE_FILL_FAILED";
            try {
                System.out.println(MARKER + new JSONObject().put("ok", false).put("code", code).toString());
            } catch (Exception ignored) {}
            System.exit(0);
        }
    }

    private static JSONObject performNativeFill(int displayId, String expectedPackage, JSONArray entries) throws Exception {
        if (displayId <= 0 || expectedPackage.isEmpty()) throw new IOException("INVALID_ARGUMENT");
        HandlerThread callbacks = new HandlerThread("vault-native-fill");
        callbacks.start();
        UiAutomation automation = null;
        try {
            Class<?> binder = Class.forName("android.app.IUiAutomationConnection");
            Object connection = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance();
            java.lang.reflect.Constructor<UiAutomation> ctor = UiAutomation.class.getDeclaredConstructor(Looper.class, binder);
            ctor.setAccessible(true);
            automation = ctor.newInstance(callbacks.getLooper(), connection);
            UiAutomation.class.getMethod("connect", int.class).invoke(automation, 1);
            AccessibilityServiceInfo info = automation.getServiceInfo();
            info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                    | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
            automation.setServiceInfo(info);
            try { automation.waitForIdle(100, 1200); } catch (Exception ignored) {}

            SparseArray<List<AccessibilityWindowInfo>> all = automation.getWindowsOnAllDisplays();
            List<AccessibilityWindowInfo> windows = all.get(displayId);
            if (windows == null || windows.isEmpty()) throw new IOException("STALE_TARGET");

            AccessibilityNodeInfo matchedRoot = null;
            String topPkg = "";
            for (AccessibilityWindowInfo w : windows) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo root = w.getRoot();
                if (root == null) continue;
                String pkg = root.getPackageName() == null ? "" : root.getPackageName().toString();
                if (topPkg.isEmpty()) topPkg = pkg;
                if (expectedPackage.equals(pkg)) {
                    matchedRoot = root;
                    break;
                }
            }
            if (matchedRoot == null) {
                throw new IOException(topPkg.isEmpty() ? "STALE_TARGET" : "ORIGIN_MISMATCH");
            }

            List<AccessibilityNodeInfo> allNodes = new ArrayList<>();
            List<AccessibilityNodeInfo> editableNodes = new ArrayList<>();
            collectNodes(matchedRoot, allNodes, editableNodes);

            Set<AccessibilityNodeInfo> used = new HashSet<>();
            JSONArray filledFields = new JSONArray();
            JSONArray missingFields = new JSONArray();
            JSONArray redactedRects = new JSONArray();

            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.getJSONObject(i);
                String field = entry.getString("field");
                String value = entry.getString("value");
                boolean isSecret = entry.optBoolean("isSecret", true);
                int nodeId = entry.optInt("nodeId", -1);
                String resourceId = entry.optString("resourceId", "").trim();

                AccessibilityNodeInfo target = findTargetNode(allNodes, editableNodes, used, field, nodeId, resourceId);
                if (target == null) {
                    missingFields.put(field);
                    continue;
                }
                if (!target.isEditable()) {
                    throw new IOException("FIELD_TYPE_MISMATCH");
                }
                // The agent can pick the node. A secret must go into a field that is plainly that
                // field, never into a search box or message composer the agent could then send.
                if (isSecret && !fitsSecretField(target, field)) {
                    throw new IOException("FIELD_TYPE_MISMATCH");
                }
                used.add(target);
                Bundle args = new Bundle();
                args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
                if (!target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    throw new IOException("TEXT_ACTION_REJECTED");
                }
                filledFields.put(field);

                if (isSecret) {
                    Rect r = new Rect();
                    target.getBoundsInScreen(r);
                    if (r.width() > 0 && r.height() > 0) {
                        redactedRects.put(new JSONObject()
                                .put("field", field)
                                .put("x", r.left)
                                .put("y", r.top)
                                .put("width", r.width())
                                .put("height", r.height()));
                    }
                }
            }

            return new JSONObject()
                    .put("ok", true)
                    .put("packageName", expectedPackage)
                    .put("filledFields", filledFields)
                    .put("missingFields", missingFields)
                    .put("redactedRects", redactedRects);
        } finally {
            if (automation != null) {
                try { UiAutomation.class.getMethod("disconnect").invoke(automation); } catch (Exception ignored) {}
            }
            callbacks.quitSafely();
        }
    }

    private static void collectNodes(AccessibilityNodeInfo node, List<AccessibilityNodeInfo> all, List<AccessibilityNodeInfo> editable) {
        if (node == null) return;
        all.add(node);
        if (node.isEditable() && node.isVisibleToUser() && node.isEnabled()) {
            editable.add(node);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            collectNodes(node.getChild(i), all, editable);
        }
    }

    /** Passwords need a password field; other secrets a password field or one labelled as that field. */
    static boolean fitsSecretField(AccessibilityNodeInfo node, String field) {
        if (node.isPassword()) return true;
        if ("password".equals(field)) return false;
        return hintScore(node, field) > 0;
    }

    private static int hintScore(AccessibilityNodeInfo n, String field) {
        String meta = ((n.getViewIdResourceName() == null ? "" : n.getViewIdResourceName()) + " "
                + (n.getHintText() == null ? "" : n.getHintText()) + " "
                + (n.getContentDescription() == null ? "" : n.getContentDescription())).toLowerCase(Locale.ROOT);
        String[] hints = hintsFor(field);
        int score = 0;
        for (int i = 0; i < hints.length; i++) {
            if (meta.contains(hints[i])) score += (hints.length - i);
        }
        return score;
    }

    private static AccessibilityNodeInfo findTargetNode(
            List<AccessibilityNodeInfo> allNodes,
            List<AccessibilityNodeInfo> editableNodes,
            Set<AccessibilityNodeInfo> used,
            String field,
            int nodeId,
            String resourceId) {
        if (nodeId >= 0 && nodeId < allNodes.size()) {
            AccessibilityNodeInfo byIdx = allNodes.get(nodeId);
            if (byIdx != null && !used.contains(byIdx)) return byIdx;
        }
        if (!resourceId.isEmpty()) {
            for (AccessibilityNodeInfo n : editableNodes) {
                if (used.contains(n)) continue;
                String rid = n.getViewIdResourceName();
                if (rid != null && (rid.equals(resourceId) || rid.endsWith("/" + resourceId))) return n;
            }
        }
        if ("password".equals(field) || "pin".equals(field)) {
            for (AccessibilityNodeInfo n : editableNodes) {
                if (!used.contains(n) && n.isPassword()) return n;
            }
        }
        String[] hints = hintsFor(field);
        AccessibilityNodeInfo best = null;
        int bestScore = 0;
        for (AccessibilityNodeInfo n : editableNodes) {
            if (used.contains(n)) continue;
            if ("username".equals(field) && n.isPassword()) continue;
            String meta = ((n.getViewIdResourceName() == null ? "" : n.getViewIdResourceName()) + " "
                    + (n.getHintText() == null ? "" : n.getHintText()) + " "
                    + (n.getContentDescription() == null ? "" : n.getContentDescription())).toLowerCase(Locale.ROOT);
            int score = 0;
            for (int i = 0; i < hints.length; i++) {
                if (meta.contains(hints[i])) score += (hints.length - i);
            }
            if (score > bestScore) {
                bestScore = score;
                best = n;
            }
        }
        if (best != null) return best;
        // Fallback: if exactly one unused editable field exists for a single-field fill (like OTP code)
        if ("code".equals(field)) {
            for (AccessibilityNodeInfo n : editableNodes) {
                if (!used.contains(n)) return n;
            }
        }
        return null;
    }

    private static String[] hintsFor(String field) {
        return switch (field) {
            case "username" -> new String[]{"username", "email", "login", "account", "user", "phone"};
            case "password" -> new String[]{"password", "passwd", "pass", "pwd"};
            case "number" -> new String[]{"card_number", "cardnumber", "card number", "cc_number", "pan"};
            case "exp_mmyy", "exp_mmyyyy" -> new String[]{"expir", "exp_date", "mm/yy", "exp"};
            case "cvv" -> new String[]{"cvv", "cvc", "csc", "security"};
            case "holder" -> new String[]{"holder", "name_on_card", "card_name", "name"};
            case "code" -> new String[]{"otp", "code", "totp", "verify", "token", "2fa"};
            default -> new String[]{field.toLowerCase(Locale.ROOT)};
        };
    }
}
