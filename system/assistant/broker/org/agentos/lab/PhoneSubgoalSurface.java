package org.agentos.lab;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.UiAutomation;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.json.*;

public final class PhoneSubgoalSurface {
    record Region(String identity, int left, int top, int right, int bottom,
                  PhoneSubgoalModel.Kind kind) {
        boolean contains(int x, int y) {
            return x >= left && x < right && y >= top && y < bottom;
        }
    }

    record Snapshot(String page, int window, String signature, List<Region> regions, int progress) {
        boolean samePage(Snapshot other) { return window == other.window && page.equals(other.page); }

        Region region(PhoneSubgoalModel.Action action) throws IOException {
            for (Region region : regions) {
                if (region.kind != action.kind() || !region.contains(action.x(), action.y())) continue;
                if (action.swipe() != null && !region.contains(action.swipe().toX(), action.swipe().toY())) continue;
                return region;
            }
            throw new IOException("SURFACE_UNVERIFIED");
        }
    }

    record Control(String id, String label, PhoneSubgoalModel.Kind kind) {}
    record Profile(String name, String packageName, long version, String anchorId, String anchorLabel,
                   String windowSignature, List<Control> controls) {}

    @FunctionalInterface
    interface Probe {
        Snapshot inspect(PhoneExecutionScreens.Screen screen, String packageName, List<Profile> profiles,
                         PhoneSubgoalDeadline deadline) throws Exception;
    }

    @FunctionalInterface
    interface LumaDecoder {
        Luma decode(byte[] jpeg) throws Exception;
    }

    record Luma(int width, int height, byte[] pixels) {
        private static final int BLOCKS = 8;

        boolean usable() {
            if (width < BLOCKS || height < BLOCKS || pixels.length != width * height) return false;
            for (byte pixel : pixels) if ((pixel & 255) > 12) return true;
            return false;
        }

        boolean unchanged(Luma other) {
            if (width != other.width || height != other.height) return false;
            int total = 0;
            for (int row = 0; row < BLOCKS; row++) {
                for (int col = 0; col < BLOCKS; col++) {
                    int x = col * width / BLOCKS, y = row * height / BLOCKS;
                    int right = (col + 1) * width / BLOCKS, bottom = (row + 1) * height / BLOCKS;
                    int delta = difference(other, x, y, right, bottom);
                    if (delta >= 6 * (right - x) * (bottom - y)) return false;
                    total += delta;
                }
            }
            return total < 2 * pixels.length;
        }

        boolean neighborhoodUnchanged(Luma other, int x, int y) {
            if (width != other.width || height != other.height) return false;
            int left = Math.max(0, x - 16) * width / 720, top = Math.max(0, y - 16) * height / 1280;
            int right = Math.min(width, (Math.min(720, x + 17) * width + 719) / 720);
            int bottom = Math.min(height, (Math.min(1280, y + 17) * height + 1279) / 1280);
            return difference(other, left, top, right, bottom) < 6 * (right - left) * (bottom - top);
        }

        private int difference(Luma other, int left, int top, int right, int bottom) {
            int result = 0;
            for (int y = top; y < bottom; y++) {
                for (int offset = y * width + left; offset < y * width + right; offset++) {
                    result += Math.abs((pixels[offset] & 255) - (other.pixels[offset] & 255));
                }
            }
            return result;
        }

        static byte luma(int color) {
            return (byte) ((77 * ((color >> 16) & 255) + 150 * ((color >> 8) & 255) + 29 * (color & 255)) >> 8);
        }
    }

    static Luma decode(byte[] jpeg) throws IOException {
        BitmapFactory.Options sample = new BitmapFactory.Options();
        sample.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, sample);
        if (sample.outWidth != 720 || sample.outHeight != 1280 || !"image/jpeg".equals(sample.outMimeType))
            throw unavailable();
        sample.inJustDecodeBounds = false;
        sample.inSampleSize = 8;
        Bitmap bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, sample);
        if (bitmap == null) throw unavailable();
        try {
            int width = bitmap.getWidth(), height = bitmap.getHeight();
            int[] colors = new int[width * height];
            bitmap.getPixels(colors, 0, width, 0, 0, width, height);
            byte[] luma = new byte[colors.length];
            for (int i = 0; i < colors.length; i++) luma[i] = Luma.luma(colors[i]);
            return new Luma(width, height, luma);
        } finally {
            bitmap.recycle();
        }
    }

    static List<Profile> profiles(Object stored) throws Exception {
        if (stored == null) return List.of();
        if (!(stored instanceof JSONArray array) || array.length() > 12) throw unavailable();
        List<Profile> profiles = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (int i = 0; i < array.length(); i++) {
            JSONObject page = array.getJSONObject(i);
            if (page.length() != 7) throw unavailable();
            String name = field(page, "name");
            String pkg = field(page, "packageName");
            if (!names.add(name) || !pkg.matches("[a-zA-Z][a-zA-Z0-9_.]*\\.[a-zA-Z0-9_]+")) throw unavailable();
            Object version = page.get("versionCode");
            if (!(version instanceof Integer || version instanceof Long) || ((Number) version).longValue() <= 0)
                throw unavailable();
            String anchorId = resource(page, "anchorId", pkg);
            JSONArray entries = page.getJSONArray("controls");
            if (entries.length() > 32) throw unavailable();
            List<Control> controls = new ArrayList<>();
            for (int j = 0; j < entries.length(); j++) {
                JSONObject item = entries.getJSONObject(j);
                if (item.length() != 3) throw unavailable();
                PhoneSubgoalModel.Kind kind = switch (field(item, "action")) {
                    case "tap" -> PhoneSubgoalModel.Kind.TAP;
                    case "swipe" -> PhoneSubgoalModel.Kind.SWIPE;
                    default -> throw unavailable();
                };
                controls.add(new Control(resource(item, "id", pkg), field(item, "label"), kind));
            }
            if (new HashSet<>(controls).size() != controls.size()) throw unavailable();
            String signature = field(page, "windowSignature");
            if (!signature.matches("[A-Za-z0-9+/]{43}=")) throw unavailable();
            profiles.add(new Profile(name, pkg, ((Number) version).longValue(), anchorId,
                    field(page, "anchorLabel"), signature, List.copyOf(controls)));
        }
        return List.copyOf(profiles);
    }

    private static String resource(JSONObject item, String key, String pkg) throws Exception {
        String value = field(item, key);
        if (!value.startsWith(pkg + ":id/")) throw unavailable();
        return value;
    }

    private static String field(JSONObject item, String key) throws Exception {
        if (!(item.opt(key) instanceof String value) || value.isBlank() || value.length() > 160) throw unavailable();
        return value;
    }

    static void verify(Snapshot expected, Snapshot current, PhoneSubgoalModel.Action action) throws IOException {
        if (!expected.equals(current)) throw new IOException("SCENE_CHANGED");
        if (action != null) current.region(action);
    }

    static Snapshot inspect(PhoneExecutionScreens.Screen screen, String pkg, List<Profile> profiles,
                            PhoneSubgoalDeadline deadline) throws Exception {
        List<Profile> candidates = new ArrayList<>();
        for (Profile profile : profiles) if (profile.packageName.equals(pkg)) candidates.add(profile);
        if (candidates.isEmpty()) throw unavailable();
        PhoneSubgoalDeadline probe = deadline.cap(1500);
        File output = new File(TaskBroker.ROOT, "phone-subgoal");
        String version = BoundedCommand.run(output, probe, "/system/bin/cmd", "package", "list", "packages",
                "--show-versioncode", "--user", Integer.toString(screen.userId), pkg);
        String prefix = "package:" + pkg + " versionCode:";
        List<Profile> matching = new ArrayList<>();
        Set<String> packages = new HashSet<>(Arrays.asList(version.split("\n")));
        for (Profile profile : candidates) if (packages.contains(prefix + profile.version)) matching.add(profile);
        if (matching.isEmpty()) throw unavailable();
        String result = BoundedCommand.run(output, probe, "/system/bin/env",
                "CLASSPATH=" + System.getProperty("java.class.path"), "/system/bin/app_process",
                "/system/bin", PhoneSubgoalSurface.class.getName(), Integer.toString(screen.displayId), pkg);
        if (result.length() > 128 * 1024) throw unavailable();
        return match(new JSONObject(result), matching);
    }

    static Snapshot match(JSONObject window, List<Profile> profiles) throws Exception {
        JSONArray children = window.getJSONArray("nodes");
        List<Snapshot> matches = new ArrayList<>();
        for (Profile profile : profiles) {
            if (!profile.windowSignature.equals(window.getString("signature"))) continue;
            int anchors = 0;
            String anchorLabel = hash(profile.anchorLabel);
            Map<Control, String> allowed = new LinkedHashMap<>();
            for (Control control : profile.controls) allowed.put(control, hash(control.label));
            List<Region> regions = new ArrayList<>();
            for (int i = 0; i < children.length(); i++) {
                JSONArray node = children.getJSONArray(i);
                String id = node.getString(0), label = node.getString(1);
                if (profile.anchorId.equals(id) && anchorLabel.equals(label)) anchors++;
                for (Map.Entry<Control, String> entry : allowed.entrySet()) {
                    Control control = entry.getKey();
                    if (!control.id.equals(id) || !entry.getValue().equals(label)) continue;
                    if (!node.getBoolean(control.kind == PhoneSubgoalModel.Kind.TAP ? 6 : 7)) continue;
                    regions.add(new Region(id + "/" + label, node.getInt(2), node.getInt(3), node.getInt(4),
                            node.getInt(5), control.kind));
                }
            }
            if (anchors == 1 && regions.size() == profile.controls.size()
                    && regions.stream().map(region -> region.identity + region.kind).distinct().count() == regions.size()) {
                matches.add(new Snapshot(profile.name, window.getInt("window"), window.getString("signature"),
                        List.copyOf(regions), -1));
            }
        }
        if (matches.size() != 1) throw unavailable();
        return matches.get(0);
    }

    /** Separate read-only app_process, scoped to the execution display and expected package. */
    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !args[0].matches("[1-9][0-9]{0,5}")) throw unavailable();
        Looper.prepareMainLooper();
        HandlerThread callbacks = new HandlerThread("phone-subgoal-window");
        callbacks.start();
        UiAutomation ui = null;
        try {
            Class<?> binder = Class.forName("android.app.IUiAutomationConnection");
            Object connection = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance();
            var constructor = UiAutomation.class.getDeclaredConstructor(Looper.class, binder);
            constructor.setAccessible(true);
            ui = constructor.newInstance(callbacks.getLooper(), connection);
            UiAutomation.class.getMethod("connect", int.class).invoke(ui, 1);
            AccessibilityServiceInfo service = ui.getServiceInfo();
            service.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
            ui.setServiceInfo(service);
            System.out.println(readWindow(ui, Integer.parseInt(args[0]), args[1]));
        } finally {
            if (ui != null) UiAutomation.class.getMethod("disconnect").invoke(ui);
            callbacks.quitSafely();
        }
        System.exit(0);
    }

    private static JSONObject readWindow(UiAutomation ui, int display, String pkg) throws Exception {
        List<AccessibilityWindowInfo> windows = ui.getWindowsOnAllDisplays().get(display);
        if (windows == null || windows.size() != 1) throw unavailable();
        AccessibilityWindowInfo window = windows.get(0);
        if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION || !window.isActive()
                || !window.isFocused() || window.getChildCount() != 0) throw unavailable();
        Rect bounds = new Rect();
        window.getBoundsInScreen(bounds);
        if (!bounds.equals(new Rect(0, 0, 720, 1280))) throw unavailable();
        AccessibilityNodeInfo root = window.getRoot();
        if (root == null || !root.refresh()) throw unavailable();
        JSONArray nodes = new JSONArray();
        MessageDigest signature = MessageDigest.getInstance("SHA-256");
        collect(root, pkg, window.getId(), bounds, signature, nodes, new int[1], 0);
        return new JSONObject().put("window", window.getId()).put("nodes", nodes)
                .put("signature", Base64.getEncoder().encodeToString(signature.digest()));
    }

    private static void collect(AccessibilityNodeInfo node, String pkg, int window, Rect bounds,
                                MessageDigest signature, JSONArray nodes, int[] count, int depth) throws Exception {
        if (node == null || !node.isVisibleToUser()) return;
        if (++count[0] > 450 || depth > 30 || !pkg.contentEquals(node.getPackageName())
                || node.getWindowId() != window || node.isPassword() || node.isEditable()
                || node.isAccessibilityDataSensitive()) throw unavailable();
        Rect rect = new Rect();
        node.getBoundsInScreen(rect);
        if (!rect.isEmpty() && rect.intersect(bounds)) {
            String id = Objects.toString(node.getViewIdResourceName(), "");
            String label = Objects.toString(node.getText() == null ? node.getContentDescription() : node.getText(), "");
            if (label.length() > 256) throw unavailable();
            JSONArray entry = new JSONArray().put(id).put(hash(label)).put(rect.left).put(rect.top)
                    .put(rect.right).put(rect.bottom).put(node.isEnabled() && node.isClickable())
                    .put(node.isEnabled() && node.isScrollable());
            signature.update(entry.put(node.isSelected()).put(node.isChecked()).toString().getBytes(StandardCharsets.UTF_8));
            if (!id.isEmpty()) nodes.put(entry);
        }
        for (int i = 0; i < node.getChildCount(); i++)
            collect(node.getChild(i), pkg, window, bounds, signature, nodes, count, depth + 1);
    }

    static String hash(String text) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        return Base64.getEncoder().encodeToString(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    private static IOException unavailable() { return new IOException("SURFACE_UNVERIFIED"); }
}
