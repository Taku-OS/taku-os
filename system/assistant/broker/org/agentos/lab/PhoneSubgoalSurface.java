package org.agentos.lab;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;
import android.view.accessibility.AccessibilityWindowInfo;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.*;

import static org.agentos.lab.PhoneSubgoalModel.Kind;

public final class PhoneSubgoalSurface {
    static final int INSPECT_MS = 3500;
    private static final int PACKAGE_COMMAND_MS = 2000;
    static final int PROBE_COMMAND_MS = 2500;
    private static final Pattern PACKAGE_HEADER = Pattern.compile("^( +)Package \\[([^\\]]+)] \\([0-9a-f]+\\):$");
    private static final Pattern VERSION_CODE = Pattern.compile("versionCode=([0-9]+)(?: .*)?");
    private static final Pattern INSTALLED = Pattern.compile("(?:^| )installed=([^ ]*)");
    private static final long VERSION_TTL_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final Map<VersionKey, CachedVersion> INSTALLED_VERSIONS = new HashMap<>();
    static final Bounds SCREEN = new Bounds(0, 0, 720, 1280);
    private static final Pattern RISK = Pattern.compile(
            "\\b(?:password|passcode|pin|otp|credentials?|sign in|log in|login|signin|sign up|authentication|"
            + "verification code|one time code|payment|pay now|purchase|checkout|billing|credit card|card number|"
            + "subscribe|subscription|pro|premium|paywall|free trial|delete account|remove account|confirm deletion|"
            + "permissions?|grant access|allow access|allow while using|consent|authorize|share|sharing|publish|post now)\\b"
            + "|登录|登陆|注册|密码|口令|验证码|付款|支付|银行卡|信用卡|购买|订阅|付费|会员|试用|删除.{0,4}账号|"
            + "注销.{0,4}账号|系统权限|允许访问|分享|发布|登入|密碼|訂閱|發佈|ログイン|パスワード|支払い|購読|共有|公開");
    private static final Pattern CAMEL_CASE = Pattern.compile("([a-z0-9])([A-Z])");
    private static final Pattern SEPARATORS = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Pattern UNSAFE_RESOURCE_ID = Pattern.compile("[^A-Za-z0-9_.-]");

    record Bounds(int left, int top, int right, int bottom) {
        boolean usable() { return left < right && top < bottom; }

        boolean contains(Bounds other) {
            return other.usable() && other.left >= left && other.top >= top
                    && other.right <= right && other.bottom <= bottom;
        }

        boolean intersects(Bounds other) {
            return left < other.right && right > other.left && top < other.bottom && bottom > other.top;
        }

        Bounds clip(Bounds other) {
            return new Bounds(Math.max(left, other.left), Math.max(top, other.top),
                    Math.min(right, other.right), Math.min(bottom, other.bottom));
        }

        static Bounds read(JSONArray array) throws Exception {
            if (array.length() != 4) throw unavailable();
            int[] values = new int[4];
            for (int i = 0; i < values.length; i++) {
                if (!(array.get(i) instanceof Integer value)) throw unavailable();
                values[i] = value;
            }
            return new Bounds(values[0], values[1], values[2], values[3]);
        }
    }

    record Region(String identity, Bounds bounds, Kind kind, int nodeIndex) {
        Region(String identity, int left, int top, int right, int bottom, Kind kind) {
            this(identity, new Bounds(left, top, right, bottom), kind, -1);
        }
    }

    record Snapshot(String page, int window, String signature, List<Region> regions, List<Bounds> exclusions, int progress) {
        Snapshot(String page, int window, String signature, List<Region> regions, int progress) {
            this(page, window, signature, regions, List.of(), progress);
        }

        boolean samePage(Snapshot other) { return window == other.window && page.equals(other.page); }

        Region region(PhoneSubgoalModel.Action action) throws IOException {
            if (action.kind() == Kind.BACK || action.kind() == Kind.TYPE_TEXT) {
                for (Region region : regions) if (region.kind == action.kind()) return region;
                throw new IOException("ACTION_REQUIRES_BRAIN");
            }
            int x = action.x(), y = action.y();
            int toX = action.swipe() == null ? x : action.swipe().toX();
            int toY = action.swipe() == null ? y : action.swipe().toY();
            Bounds path = new Bounds(Math.min(x, toX), Math.min(y, toY), Math.max(x, toX) + 1, Math.max(y, toY) + 1);
            for (Bounds exclusion : exclusions) if (exclusion.intersects(path)) throw unavailable();
            for (Region region : regions) {
                if (region.kind == action.kind() && region.bounds.contains(path)) return region;
            }
            throw unavailable();
        }
    }

    record Selector(String resourceId, String text, String contentDesc, Bounds bounds, String legacyLabel,
                    String ancestorId, boolean editable) {
        Selector(String resourceId, String text, String contentDesc, Bounds bounds) {
            this(resourceId, text, contentDesc, bounds, null);
        }

        Selector(String resourceId, String text, String contentDesc, Bounds bounds, String legacyLabel) {
            this(resourceId, text, contentDesc, bounds, legacyLabel, null, false);
        }

        Selector {
            if (resourceId == null && text == null && contentDesc == null && bounds == null)
                throw new IllegalArgumentException("Surface selectors need an anchor");
        }

        boolean matches(Node node) {
            return (resourceId == null || resourceId.equals(node.resourceId))
                    && (text == null || text.equals(node.text))
                    && (contentDesc == null || contentDesc.equals(node.contentDesc))
                    && (bounds == null || bounds.equals(node.bounds))
                    && (legacyLabel == null || legacyLabel.equals(node.label()))
                    && (ancestorId == null || node.ancestor(ancestorId) != null)
                    && (!editable || node.editable);
        }
    }

    record Target(Kind kind, Selector selector, Bounds safeArea, boolean optional) {
        Target(Kind kind, Selector selector, Bounds safeArea) { this(kind, selector, safeArea, false); }

        Target {
            switch (kind) {
                case BACK -> {
                    if (selector != null || safeArea != null) throw new IllegalArgumentException("Back does not use coordinates");
                }
                case TYPE_TEXT -> {
                    if (selector == null) throw new IllegalArgumentException("Text input needs an editor selector");
                }
                case TAP, SWIPE -> {
                    if (selector == null && safeArea == null) throw new IllegalArgumentException("Input needs a safe area");
                }
                default -> throw new IllegalArgumentException("Unsupported surface input");
            }
            if (safeArea != null && !SCREEN.contains(safeArea)) throw new IllegalArgumentException("Invalid safe area");
        }
    }

    record PageRule(String mode, String windowTitle, List<Selector> anchors, List<Target> targets,
                    List<Bounds> exclusions, String legacySignature) {
        PageRule(String mode, String windowTitle, List<Selector> anchors, List<Target> targets, List<Bounds> exclusions) {
            this(mode, windowTitle, anchors, targets, exclusions, null);
        }

        PageRule {
            anchors = List.copyOf(anchors);
            targets = List.copyOf(targets);
            exclusions = List.copyOf(exclusions);
            if (mode == null || mode.isBlank() || (windowTitle == null && anchors.isEmpty())
                    || exclusions.stream().anyMatch(exclusion -> !SCREEN.contains(exclusion))
                    || targets.stream().filter(target -> target.kind == Kind.TYPE_TEXT).count() > 1)
                throw new IllegalArgumentException("Invalid surface page rule");
        }
    }

    record SurfaceProfile(String name, String packageName, long version, String versionName, List<PageRule> pages) {
        SurfaceProfile(String name, String packageName, long version, List<PageRule> pages) {
            this(name, packageName, version, null, pages);
        }

        SurfaceProfile {
            pages = List.copyOf(pages);
            boolean pinned = versionName == null ? version > 0 : version == 0 && !versionName.isBlank();
            if (name == null || name.isBlank() || !validPackage(packageName) || !pinned || pages.isEmpty()
                    || pages.stream().map(PageRule::mode).distinct().count() != pages.size())
                throw new IllegalArgumentException("Invalid surface profile");
        }
    }

    @FunctionalInterface
    interface Probe extends AutoCloseable {
        Snapshot inspect(PhoneExecutionScreens.Screen screen, String packageName, List<SurfaceProfile> profiles,
                         PhoneSubgoalDeadline deadline) throws Exception;

        @Override
        default void close() throws IOException {}
    }

    @FunctionalInterface
    interface WindowProbe {
        String read(int display, PhoneSubgoalDeadline deadline) throws Exception;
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

    static List<SurfaceProfile> profiles(Object stored) throws Exception {
        return profiles(stored, CapCutSurfaceProfiles.registry());
    }

    static List<SurfaceProfile> profiles(Object stored, Map<String, SurfaceProfile> registry) throws Exception {
        if (stored == null) return List.of();
        if (!(stored instanceof JSONArray array) || array.length() > 12) throw unavailable();
        List<SurfaceProfile> profiles = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (int i = 0; i < array.length(); i++) {
            Object value = array.get(i);
            SurfaceProfile profile = value instanceof String name ? registry.get(name)
                    : value instanceof JSONObject previous ? legacyProfile(previous) : null;
            if (profile == null || !names.add(profile.name)) throw unavailable();
            profiles.add(profile);
        }
        return List.copyOf(profiles);
    }

    private static SurfaceProfile legacyProfile(JSONObject page) throws Exception {
        if (page.length() != 7) throw unavailable();
        String name = field(page, "name"), pkg = field(page, "packageName");
        Object version = page.get("versionCode");
        if (!validPackage(pkg) || !(version instanceof Integer || version instanceof Long) || ((Number) version).longValue() <= 0)
            throw unavailable();
        Selector anchor = legacySelector(page, "anchorId", "anchorLabel", pkg);
        JSONArray entries = page.getJSONArray("controls");
        if (entries.length() > 32) throw unavailable();
        List<Target> targets = new ArrayList<>();
        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.getJSONObject(i);
            if (item.length() != 3) throw unavailable();
            Kind kind = switch (field(item, "action")) {
                case "tap" -> Kind.TAP;
                case "swipe" -> Kind.SWIPE;
                default -> throw unavailable();
            };
            targets.add(new Target(kind, legacySelector(item, "id", "label", pkg), null));
        }
        if (new HashSet<>(targets).size() != targets.size()) throw unavailable();
        String signature = field(page, "windowSignature");
        if (!signature.matches("[A-Za-z0-9+/]{43}=")) throw unavailable();
        return new SurfaceProfile(name, pkg, ((Number) version).longValue(),
                List.of(new PageRule(name, null, List.of(anchor), targets, List.of(), signature)));
    }

    private static Selector legacySelector(JSONObject item, String id, String label, String pkg) throws Exception {
        String resource = field(item, id);
        if (!resource.startsWith(pkg + ":id/")) throw unavailable();
        return new Selector(resource, null, null, null, field(item, label));
    }

    private static boolean validPackage(String value) {
        return value != null && value.matches("[a-zA-Z][a-zA-Z0-9_.]*\\.[a-zA-Z0-9_]+");
    }

    private static String field(JSONObject item, String key) throws Exception {
        if (!(item.opt(key) instanceof String value) || value.isBlank() || value.length() > 160) throw unavailable();
        return value;
    }

    static void verify(Snapshot expected, Snapshot current, PhoneSubgoalModel.Action action) throws IOException {
        if (!expected.samePage(current)) throw sceneChanged("page_or_window");
        if (!expected.regions().equals(current.regions())) throw sceneChanged("regions");
        if (!expected.exclusions().equals(current.exclusions())) throw sceneChanged("exclusions");
        if (action != null) current.region(action);
    }

    static IOException sceneChanged(String reason) {
        return new SceneChange(reason);
    }

    static void warnSceneChanged(Exception failure) {
        String reason = failure instanceof SceneChange change ? change.reason : "actor_binding";
        warn("phone_subgoal scene_changed code=" + reason);
    }

    private static final class SceneChange extends IOException {
        private final String reason;

        private SceneChange(String reason) {
            super("SCENE_CHANGED");
            this.reason = reason;
        }
    }

    static Snapshot inspect(PhoneExecutionScreens.Screen screen, String pkg, List<SurfaceProfile> profiles,
                            PhoneSubgoalDeadline deadline) throws Exception {
        File output = new File(TaskBroker.ROOT, "phone-subgoal");
        return inspect(screen, pkg, profiles, deadline, (display, probeDeadline) ->
                BoundedCommand.run(output, probeDeadline, PhoneTextInput::holdUnconfirmedAutomation,
                        PhoneSubgoalSurfaceProbe.command(Integer.toString(display))));
    }

    static Snapshot inspect(PhoneExecutionScreens.Screen screen, String pkg, List<SurfaceProfile> profiles,
                            PhoneSubgoalDeadline deadline, WindowProbe probe) throws Exception {
        List<SurfaceProfile> candidates = new ArrayList<>();
        for (SurfaceProfile profile : profiles) if (profile.packageName.equals(pkg)) candidates.add(profile);
        File output = new File(TaskBroker.ROOT, "phone-subgoal");
        List<SurfaceProfile> matching;
        String result;
        String phase = "package_probe_failed";
        try {
            if (candidates.isEmpty()) throw reject("no_package_profile");
            deadline.check();
            InstalledVersion version = cachedVersion(screen.userId, pkg, System::nanoTime,
                    () -> probeVersion(output, deadline.cap(PACKAGE_COMMAND_MS), screen.userId, pkg));
            matching = version.matchingProfiles(pkg, candidates);
            if (matching.isEmpty()) throw reject("package_version_mismatch");
            phase = "window_probe_failed";
            result = probe.read(screen.displayId, deadline.cap(PROBE_COMMAND_MS));
        } catch (InterruptedException stopped) {
            throw stopped;
        } catch (SurfaceRejection rejected) {
            throw unverified(rejected, deadline);
        } catch (Exception failed) {
            if ("AUTOMATION_CLEANUP_UNVERIFIED".equals(failed.getMessage())) throw failed;
            throw unverified(reject(phase), deadline);
        }
        return match(result, screen.displayId, pkg, matching, deadline);
    }

    record InstalledVersion(long code, String name) {
        List<SurfaceProfile> matchingProfiles(String pkg, List<SurfaceProfile> candidates) {
            return candidates.stream().filter(profile -> profile.packageName.equals(pkg) && (profile.versionName == null
                    ? profile.version == code : profile.versionName.equals(name))).toList();
        }
    }

    @FunctionalInterface
    interface VersionProbe { InstalledVersion read() throws Exception; }

    private record VersionKey(int userId, String packageName) {}
    private record CachedVersion(InstalledVersion version, long expiresAt) {}

    static synchronized InstalledVersion cachedVersion(int userId, String pkg, LongSupplier clock,
                                                       VersionProbe probe) throws Exception {
        long now = clock.getAsLong();
        INSTALLED_VERSIONS.values().removeIf(entry -> entry.expiresAt - now <= 0);
        VersionKey key = new VersionKey(userId, pkg);
        CachedVersion cached = INSTALLED_VERSIONS.get(key);
        if (cached != null) return cached.version;
        InstalledVersion version = probe.read();
        INSTALLED_VERSIONS.put(key, new CachedVersion(version, clock.getAsLong() + VERSION_TTL_NANOS));
        return version;
    }

    static synchronized void clearVersionCacheForTests() { INSTALLED_VERSIONS.clear(); }

    private static InstalledVersion probeVersion(File output, PhoneSubgoalDeadline deadline, int userId, String pkg)
            throws Exception {
        String dump = BoundedCommand.run(output, deadline, "/system/bin/dumpsys", "package", pkg);
        return installedVersion(dump, pkg, userId);
    }

    static InstalledVersion installedVersion(String dump, String pkg, int userId) throws IOException {
        boolean packages = false;
        boolean found = false;
        String fieldIndent = null;
        long code = 0;
        String name = null;
        boolean installed = false;
        String userPrefix = "User " + userId + ": ";
        for (var lines = dump.lines().iterator(); lines.hasNext();) {
            String line = lines.next();
            if (line.isEmpty()) continue;
            if (line.charAt(0) != ' ') {
                if (packages) break;
                packages = line.equals("Packages:");
                continue;
            }
            if (!packages) continue;

            Matcher header = PACKAGE_HEADER.matcher(line);
            if (header.matches()) {
                fieldIndent = null;
                if (pkg.equals(header.group(2))) {
                    if (found) throw reject("package_installation");
                    found = true;
                    fieldIndent = header.group(1).repeat(2);
                }
                continue;
            }
            if (fieldIndent == null || !line.startsWith(fieldIndent)) continue;
            String field = line.substring(fieldIndent.length());
            if (field.startsWith("versionCode=")) {
                Matcher version = VERSION_CODE.matcher(field);
                if (code != 0 || !version.matches()) throw reject("package_installation");
                try {
                    code = Long.parseLong(version.group(1));
                } catch (NumberFormatException malformed) {
                    throw reject("package_installation");
                }
                if (code <= 0) throw reject("package_installation");
            } else if (field.startsWith("versionName=")) {
                if (name != null) throw reject("package_installation");
                name = field.substring("versionName=".length());
            } else if (field.startsWith(userPrefix)) {
                Matcher state = INSTALLED.matcher(field.substring(userPrefix.length()));
                if (installed || !state.find() || !state.group(1).equals("true") || state.find())
                    throw reject("package_installation");
                installed = true;
            }
        }
        if (code == 0 || name == null || !installed) throw reject("package_installation");
        return new InstalledVersion(code, name.equals("null") ? null : name);
    }

    static Snapshot match(String result, int display, String pkg, List<SurfaceProfile> profiles) throws IOException {
        return match(result, display, pkg, profiles, new PhoneSubgoalDeadline(System.nanoTime(), INSPECT_MS));
    }

    private static Snapshot match(String result, int display, String pkg, List<SurfaceProfile> profiles,
                                  PhoneSubgoalDeadline deadline) throws IOException {
        try {
            return matchScene(result, display, pkg, profiles);
        } catch (SurfaceRejection rejected) {
            throw unverified(rejected, deadline);
        } catch (Exception malformed) {
            throw unverified(reject("malformed_scene"), deadline);
        }
    }

    private static Snapshot matchScene(String result, int display, String pkg, List<SurfaceProfile> profiles) throws Exception {
        if (display <= 0) throw reject("invalid_display");
        if (result.getBytes(StandardCharsets.UTF_8).length > PhoneSubgoalSurfaceProbe.MAX_BYTES)
            throw reject("scene_size_limit");
        JSONTokener tokens = new JSONTokener(result);
        if (!(tokens.nextValue() instanceof JSONObject scene) || tokens.nextClean() != 0)
            throw reject("malformed_scene");
        if (number(scene, "displayId") != display) throw reject("display_mismatch");
        SceneWindows windows = sceneWindows(scene.getJSONArray("windows"));
        JSONObject window = windows.application;
        List<Bounds> windowExclusions = windows.keyboard == null ? List.of() : List.of(windows.keyboard);
        int windowId = number(window, "windowId");
        number(window, "layer");
        // Android can report a focused application on a virtual display as inactive.
        flag(window, "active");
        String title = string(window, "title", PhoneSubgoalSurfaceProbe.MAX_LABEL);
        if (!pkg.equals(string(window, "packageName", 256))) throw reject("window_package");
        if (!flag(window, "focused")) throw reject("window_unfocused");
        if (number(window, "childCount") != 0) throw reject("child_windows");
        if (!SCREEN.equals(Bounds.read(window.getJSONArray("bounds")))) throw reject("window_bounds");
        if (flag(window, "titleTruncated") || risky(title)) throw reject("window_title");

        List<Node> nodes = new ArrayList<>();
        JSONArray entries = window.getJSONArray("nodes");
        if (entries.length() == 0 || entries.length() > PhoneSubgoalSurfaceProbe.MAX_NODES)
            throw reject("node_count");
        for (int i = 0; i < entries.length(); i++) nodes.add(Node.read(entries.getJSONObject(i), nodes));
        String signature = sceneSignature(result);
        List<SurfaceProfile> capcut = profiles.stream().filter(CapCutSurfaceProfiles.registry()::containsValue).toList();
        if (CapCutSurfaceProfiles.PACKAGE.equals(pkg) && !capcut.isEmpty()) {
            SurfaceProfile front = CapCutSurfaceProfiles.frontPage(title, nodes);
            PageRule page = front.pages.get(0);
            if (!capcut.contains(front)) throw reject("profile_disabled", page.mode, "-");
            List<Target> targets = CapCutSurfaceProfiles.targets(front, nodes);
            List<Bounds> exclusions = exclusions(CapCutSurfaceProfiles.exclusions(front, nodes), windowExclusions);
            List<Region> regions = resolveTargets(targets, exclusions, nodes, false);
            if (regions == null) throw reject("required_target_missing", page.mode, "-");
            return new Snapshot(front.name + "/" + page.mode, windowId, signature, regions, exclusions, -1);
        }
        for (Node node : nodes) if (node.hasRisk())
            throw rejectRiskyNode("-", node);
        List<Snapshot> matches = new ArrayList<>();
        for (SurfaceProfile profile : profiles) {
            if (!profile.packageName.equals(pkg)) continue;
            for (PageRule page : profile.pages) {
                List<Bounds> exclusions = exclusions(page.exclusions, windowExclusions);
                List<Region> regions = regions(page, title, nodes, exclusions);
                if (regions != null)
                    matches.add(new Snapshot(profile.name + "/" + page.mode, windowId, signature, regions, exclusions, -1));
            }
        }
        if (matches.size() != 1) throw reject("profile_match_count");
        return matches.get(0);
    }

    record SceneWindows(JSONObject application, Bounds keyboard) {}

    static SceneWindows sceneWindows(JSONArray windows) throws Exception {
        if (windows.length() < 1 || windows.length() > 2) throw reject("window_count");
        JSONObject application = null;
        Bounds keyboard = null;
        Set<Integer> ids = new HashSet<>();
        for (int i = 0; i < windows.length(); i++) {
            JSONObject window = windows.getJSONObject(i);
            int id = number(window, "windowId");
            if (id < 0 || !ids.add(id)) throw reject("window_id");
            int type = number(window, "type");
            if (type == AccessibilityWindowInfo.TYPE_APPLICATION && application == null) {
                application = window;
            } else if (type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && keyboard == null) {
                keyboard = SCREEN.clip(Bounds.read(window.getJSONArray("bounds")));
                if (!keyboard.usable()) throw reject("ime_bounds");
            } else {
                throw reject("window_type");
            }
        }
        if (application == null) throw reject("window_type");
        return new SceneWindows(application, keyboard);
    }

    private static List<Bounds> exclusions(List<Bounds> page, List<Bounds> windows) {
        if (windows.isEmpty()) return page;
        List<Bounds> combined = new ArrayList<>(page);
        combined.addAll(windows);
        return List.copyOf(combined);
    }

    static String sceneSignature(String result) throws Exception { return hash(result.strip()); }

    record Node(int index, Node parent, String className, String resourceId, String text, boolean hasText,
                String contentDesc, String hint, Bounds bounds, boolean enabled, boolean focused, boolean clickable,
                boolean scrollable, boolean editable, boolean selected, boolean checked) {
        static Node read(JSONObject node, List<Node> prior) throws Exception {
            if (flag(node, "password") || flag(node, "sensitive") || flag(node, "labelsTruncated"))
                throw reject("protected_node", "-", Integer.toString(prior.size()));
            int parent = node.has("parent") ? number(node, "parent") : -1;
            if (parent < -1 || parent >= prior.size())
                throw reject("node_parent", "-", Integer.toString(prior.size()));
            return new Node(prior.size(), parent < 0 ? null : prior.get(parent), string(node, "className", 256),
                    string(node, "resourceId", 512), string(node, "text", PhoneSubgoalSurfaceProbe.MAX_LABEL),
                    flag(node, "hasText"), string(node, "contentDesc", PhoneSubgoalSurfaceProbe.MAX_LABEL),
                    string(node, "hintText", PhoneSubgoalSurfaceProbe.MAX_LABEL), Bounds.read(node.getJSONArray("bounds")),
                    flag(node, "enabled"), flag(node, "focused"), flag(node, "clickable"), flag(node, "scrollable"),
                    flag(node, "editable"), flag(node, "selected"), flag(node, "checked"));
        }

        boolean hasRisk() { return hasRisk(RISK); }

        boolean hasRisk(Pattern rules) {
            return risky(text, rules) || risky(contentDesc, rules) || risky(hint, rules)
                    || hasStructuralRisk(rules);
        }

        boolean hasStructuralRisk(Pattern rules) {
            return risky(localId(), rules) || risky(className, rules);
        }

        String localId() { return resourceId.substring(resourceId.lastIndexOf('/') + 1); }
        String label() { return hasText ? text : contentDesc; }

        Node ancestor(String id) {
            for (Node node = parent; node != null; node = node.parent) {
                if (id.equals(node.resourceId)) return node;
            }
            return null;
        }

        Node clickableTarget() {
            for (Node node = this; node != null; node = node.parent) if (node.clickable) return node;
            return null;
        }
    }

    private static List<Region> regions(PageRule page, String title, List<Node> nodes, List<Bounds> exclusions)
            throws Exception {
        if (page.windowTitle != null && !page.windowTitle.equals(title)) return null;
        if (page.legacySignature != null && !page.legacySignature.equals(legacySignature(nodes))) return null;
        for (Selector selector : page.anchors) {
            if (unique(nodes, selector, page.legacySignature != null) == null) return null;
        }
        return resolveTargets(page.targets, exclusions, nodes, page.legacySignature != null);
    }

    private static List<Region> resolveTargets(List<Target> targets, List<Bounds> exclusions, List<Node> nodes, boolean legacy) {
        List<Region> regions = new ArrayList<>();
        for (Target target : targets) {
            Region region = resolve(target, exclusions, nodes, legacy);
            if (region == null && !target.optional && target.kind != Kind.TYPE_TEXT) return null;
            if (region != null) regions.add(region);
        }
        return List.copyOf(regions);
    }

    private static Region resolve(Target target, List<Bounds> exclusions, List<Node> nodes, boolean legacy) {
        if (target.kind == Kind.BACK) return new Region("back", SCREEN, Kind.BACK, -1);
        if (target.selector == null) return new Region(target.kind.name(), target.safeArea, target.kind, -1);
        Node node = unique(nodes, target.selector, legacy);
        if (node == null || !node.enabled || !capable(node, target.kind)) return null;
        Bounds bounds = SCREEN.clip(node.bounds);
        if (target.safeArea != null) bounds = bounds.clip(target.safeArea);
        if (!bounds.usable()) return null;
        if (target.kind == Kind.TYPE_TEXT) {
            if (node != editor(nodes) || !SCREEN.contains(node.bounds)
                    || (target.safeArea != null && !target.safeArea.contains(node.bounds))) return null;
            for (Bounds exclusion : exclusions) if (exclusion.intersects(node.bounds)) return null;
        }
        return new Region(node.resourceId + "/" + node.index, bounds, target.kind, node.index);
    }

    private static boolean capable(Node node, Kind kind) {
        return switch (kind) {
            case TAP -> node.clickable;
            case SWIPE -> node.scrollable;
            case TYPE_TEXT -> node.editable;
            default -> false;
        };
    }

    private static Node editor(List<Node> nodes) {
        List<Node> editors = new ArrayList<>(), focused = new ArrayList<>();
        for (Node node : nodes) {
            if (!node.editable || !node.enabled || !SCREEN.clip(node.bounds).usable()) continue;
            editors.add(node);
            if (node.focused) focused.add(node);
        }
        if (focused.size() == 1) return focused.get(0);
        return focused.isEmpty() && editors.size() == 1 ? editors.get(0) : null;
    }

    private static Node unique(List<Node> nodes, Selector selector, boolean legacy) {
        Node found = null;
        for (Node node : nodes) {
            if ((!node.enabled && !legacy) || !SCREEN.clip(node.bounds).usable() || !selector.matches(node)) continue;
            if (found != null) return null;
            found = node;
        }
        return found;
    }

    private static String legacySignature(List<Node> nodes) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (Node node : nodes) {
            if (node.editable) return "";
            Bounds rect = SCREEN.clip(node.bounds);
            if (!rect.usable()) continue;
            JSONArray entry = new JSONArray().put(node.resourceId).put(hash(node.label())).put(rect.left).put(rect.top)
                    .put(rect.right).put(rect.bottom).put(node.enabled && node.clickable)
                    .put(node.enabled && node.scrollable).put(node.selected).put(node.checked);
            digest.update(entry.toString().getBytes(StandardCharsets.UTF_8));
        }
        return Base64.getEncoder().encodeToString(digest.digest());
    }

    static Pattern withAdditionalRisks(String risks) { return Pattern.compile(RISK.pattern() + "|" + risks); }

    private static boolean risky(String value) { return risky(value, RISK); }

    private static boolean risky(String value, Pattern rules) {
        if (value.isEmpty()) return false;
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFKC);
        normalized = CAMEL_CASE.matcher(normalized).replaceAll("$1 $2").toLowerCase(Locale.ROOT);
        return rules.matcher(SEPARATORS.matcher(normalized).replaceAll(" ")).find();
    }

    private static boolean flag(JSONObject object, String key) throws IOException {
        if (!(object.opt(key) instanceof Boolean value)) throw unavailable();
        return value;
    }

    private static int number(JSONObject object, String key) throws IOException {
        if (!(object.opt(key) instanceof Integer value)) throw unavailable();
        return value;
    }

    private static String string(JSONObject object, String key, int max) throws IOException {
        if (!(object.opt(key) instanceof String value) || value.length() > max) throw unavailable();
        return value;
    }

    static String hash(String value) throws Exception { return PhoneSubgoalSurfaceProbe.hash(value); }

    static IOException unavailable() { return new IOException("SURFACE_UNVERIFIED"); }

    static final class SurfaceRejection extends IOException {
        private final String code, page, id, resourceId;

        private SurfaceRejection(String code, String page, String id, String resourceId) {
            super("SURFACE_UNVERIFIED");
            this.code = code;
            this.page = page;
            this.id = id;
            this.resourceId = resourceId;
        }
    }

    static SurfaceRejection reject(String code) { return reject(code, "-", "-"); }

    static SurfaceRejection reject(String code, String page, String id) {
        return new SurfaceRejection(code, page, id, null);
    }

    static SurfaceRejection rejectRiskyNode(String page, Node node) {
        String localId = UNSAFE_RESOURCE_ID.matcher(node.localId()).replaceAll("");
        String resourceId = localId.isEmpty() ? "-" : localId.substring(0, Math.min(localId.length(), 48));
        return new SurfaceRejection("risky_node", page, Integer.toString(node.index()), resourceId);
    }

    private static IOException unverified(SurfaceRejection rejection, PhoneSubgoalDeadline deadline) {
        // Only risky-node rejections include a sanitized local resource identifier.
        String line = "phone_subgoal surface_unverified code=" + rejection.code + " page=" + rejection.page
                + " id=" + rejection.id + (rejection.resourceId == null ? "" : " rid=" + rejection.resourceId)
                + " elapsedMs=" + deadline.elapsedMs()
                + " timestampMs=" + System.currentTimeMillis();
        warn(line);
        writeRuntimeRejection("last_surface_reject.txt", line);
        return rejection;
    }

    private static void warn(String line) {
        System.err.println(line);
        try {
            Log.w("TaskBroker", line);
        } catch (RuntimeException | LinkageError ignored) {
            // The Android SDK Log stub cannot log on a host JVM.
        }
    }

    static void writeRuntimeRejection(String filename, String line) {
        File root = TaskBroker.ROOT;
        if (root != null) writeRejection(root.toPath().resolve("phone-subgoal").resolve(filename), line);
    }

    static void writeRejection(Path destination, String line) {
        try {
            Path directory = destination.getParent();
            Files.createDirectories(directory);
            Path temp = Files.createTempFile(directory, ".surface-reject-", ".tmp");
            try {
                Files.write(temp, (line + "\n").getBytes(StandardCharsets.UTF_8));
                Files.move(temp, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException | RuntimeException ignored) {
            // Diagnostics are best-effort even when runtime storage is unavailable.
        }
    }
}
