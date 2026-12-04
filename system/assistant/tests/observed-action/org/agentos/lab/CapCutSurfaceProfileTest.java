package org.agentos.lab;

import android.view.accessibility.AccessibilityWindowInfo;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPInputStream;
import org.json.JSONArray;
import org.json.JSONObject;

import static org.agentos.lab.ObservedActionTest.body;
import static org.agentos.lab.ObservedActionTest.check;
import static org.agentos.lab.PhoneSubgoalActorTest.*;
import static org.agentos.lab.PhoneSubgoalModel.Kind;
import static org.agentos.lab.PhoneSubgoalSurface.*;

public final class CapCutSurfaceProfileTest {
    private static final int DISPLAY = 26;
    private static final String PACKAGE = CapCutSurfaceProfiles.PACKAGE;
    private static final Path FIXTURES = Path.of("system/assistant/tests/observed-action/fixtures");
    // Intentionally use the opposite of matching precedence.
    private static final JSONArray NAMES = new JSONArray(List.of("capcut_home_v20", "capcut_editor_v20",
            "capcut_picker_v20", "capcut_tts_panel_v20", "capcut_text_input_v20"));
    private static final JSONObject SETTINGS = new JSONObject().put("enabled", true).put("enabledSurfaceProfiles", NAMES);
    private static final List<String> PAGES = List.of("home", "editor", "picker", "tts", "text");
    private static final List<String> MODES = List.of("home", "editor", "picker", "tts_panel", "text_input");

    private static JSONObject replay(JSONObject raw, int display) throws Exception {
        JSONArray windows = new JSONArray();
        for (int i = 0; i < raw.getJSONArray("windows").length(); i++) {
            JSONObject window = raw.getJSONArray("windows").getJSONObject(i);
            var traversal = new PhoneSubgoalSurfaceProbe.Traversal();
            JSONArray visible = new JSONArray();
            flatten(window.getJSONObject("root"), 0, -1, traversal, visible);
            // The original survey did not record the window activation/focus or child-window count.
            windows.put(new JSONObject().put("windowId", window.getInt("id")).put("type", window.getInt("type"))
                    .put("layer", window.getInt("layer")).put("title", window.getString("title"))
                    .put("bounds", window.getJSONArray("bounds")).put("packageName", window.getJSONObject("root").getString("package"))
                    .put("active", true).put("focused", true).put("childCount", 0).put("titleTruncated", false).put("nodes", visible));
        }
        JSONObject result = new JSONObject().put("displayId", display).put("windows", windows);
        PhoneSubgoalSurfaceProbe.checkSize(result);
        return result;
    }

    private static void flatten(JSONObject node, int depth, int parent, PhoneSubgoalSurfaceProbe.Traversal traversal,
                                JSONArray visible) throws Exception {
        traversal.enter(depth);
        if (node.getBoolean("visible")) {
            check(PACKAGE.equals(node.getString("package")), "visible captured node belongs to CapCut");
            JSONObject normalized = PhoneSubgoalSurfaceProbe.nodeLabels(node.getString("class"), node.optString("id"),
                    (String) node.opt("text"), (String) node.opt("description"), null, false, false);
            normalized.put("parent", parent).put("bounds", node.getJSONArray("bounds"))
                    .put("clickable", node.getBoolean("clickable")).put("editable", node.getBoolean("editable"))
                    .put("enabled", node.getBoolean("enabled")).put("focused", node.getBoolean("focused"))
                    .put("scrollable", false).put("selected", false).put("checked", false);
            check(!normalized.getBoolean("labelsTruncated"), "captured labels fit the probe budget");
            parent = visible.length();
            visible.put(normalized);
        }
        JSONArray children = node.optJSONArray("children");
        if (children == null) return;
        traversal.checkChildren(children.length());
        for (int i = 0; i < children.length(); i++) flatten(children.getJSONObject(i), depth + 1, parent, traversal, visible);
    }

    private static JSONObject find(JSONObject scene, String id, String text) {
        JSONArray nodes = nodes(scene);
        for (int i = 0; i < nodes.length(); i++) {
            JSONObject node = nodes.getJSONObject(i);
            if (node.getString("resourceId").equals(PACKAGE + ":id/" + id)
                    && (text == null || text.equals(node.getString("text")))) return node;
        }
        throw new AssertionError("Missing real node " + id);
    }

    private static Snapshot inspect(JSONObject scene, List<SurfaceProfile> profiles) throws Exception {
        return match(scene.toString(), scene.getInt("displayId"), PACKAGE, profiles);
    }

    private static void allow(Snapshot surface, String... actions) throws Exception {
        for (String action : actions) {
            var parsed = singleAction(action);
            check(surface.region(parsed).kind() == parsed.kind(), surface.page() + " permits " + action);
        }
    }

    @FunctionalInterface interface Checked { void run() throws Exception; }

    private static void deny(Checked attempted, String message) throws Exception {
        try {
            attempted.run();
            throw new AssertionError(message);
        } catch (IOException denied) {
            check("SURFACE_UNVERIFIED".equals(denied.getMessage()), message + " fails closed");
        }
    }

    private static void sceneChanged(Checked attempted, String message) throws Exception {
        try {
            attempted.run();
            throw new AssertionError(message);
        } catch (IOException changed) {
            check("SCENE_CHANGED".equals(changed.getMessage()), message);
        }
    }

    private static JSONObject overlay(JSONObject scene, String id, String text, int parent) {
        JSONObject clone = new JSONObject(scene.toString());
        nodes(clone).put(node(PACKAGE + ":id/" + id, text, rect(0, 760, 720, 1280)).put("parent", parent).put("clickable", true));
        return clone;
    }

    private static JSONObject extraWindow(JSONObject scene, int type) {
        JSONObject clone = new JSONObject(scene.toString());
        JSONArray windows = clone.getJSONArray("windows");
        windows.put(new JSONObject(windows.getJSONObject(0).toString()).put("windowId", 999).put("type", type).put("layer", 1));
        return clone;
    }

    private static void checkLiveHome(List<SurfaceProfile> profiles) throws Exception {
        String raw = Files.readString(FIXTURES.resolve("live_probe_home.json"));
        int display = 27;
        Snapshot home = match(raw, display, PACKAGE, profiles);
        check(home.page().equals("capcut_home_v20/home"), "production probe matches the CapCut home profile");
        allow(home, tap(232, 560));
        deny(() -> home.region(singleAction(tap(120, 137))), "live subscription bar");
        deny(() -> home.region(singleAction(tap(675, 1086))), "live first project menu");
        deny(() -> home.region(singleAction(tap(675, 1222))), "live second project menu");

        var scene = new JSONObject(raw);
        deny(() -> match(raw, DISPLAY, PACKAGE, profiles), "live scene on a different display");
        deny(() -> inspect(extraWindow(scene, 4), profiles), "overlay above the virtual display app");
        deny(() -> inspect(extraWindow(scene, 1), profiles), "second app window on the virtual display");
        scene.getJSONArray("windows").getJSONObject(0).put("focused", false).put("active", true);
        deny(() -> inspect(scene, profiles), "unfocused virtual display app");
    }

    private static void checkActions(List<JSONObject> scenes, List<SurfaceProfile> profiles) throws Exception {
        Snapshot home = inspect(scenes.get(0), profiles);
        Snapshot editor = inspect(scenes.get(1), profiles);
        JSONObject pickerScene = scenes.get(2);
        Snapshot picker = inspect(pickerScene, profiles);
        Snapshot tts = inspect(scenes.get(3), profiles);
        Snapshot text = inspect(scenes.get(4), profiles);
        allow(home, tap(24, 456), tap(232, 560), tap(439, 635));
        deny(() -> home.region(singleAction(tap(440, 635))), "card boundary");
        allow(editor, tap(400, 870), tap(240, 1244), swipe(540, 874, 390, 874), swipe(600, 1244, 320, 1244), BACK);
        allow(picker, tap(155, 170), tap(130, 130), swipe(160, 804, 160, 220), BACK);
        deny(() -> picker.region(singleAction(tap(640, 1220))), "disabled Add");
        JSONObject selected = new JSONObject(pickerScene.toString());
        find(selected, "sb_media_select_done", "Add").put("enabled", true).put("text", "Add (1)");
        allow(inspect(selected, profiles), tap(640, 1220));
        allow(tts, tap(420, 880), tap(190, 984), tap(128, 1253), tap(680, 803), tap(500, 1198),
                swipe(630, 874, 370, 874), swipe(570, 1140, 570, 970), BACK);
        allow(text, tap(300, 420), tap(671, 420), TYPE, BACK);
        check(nodes(scenes.get(4)).getJSONObject(text.region(singleAction(TYPE)).nodeIndex())
                .getString("resourceId").equals(PACKAGE + ":id/etTextContent"), "typing is bound to the measured node index");
        for (String action : List.of(tap(640, 35), tap(510, 35), tap(479, 18), tap(50, 1100), swipe(450, 900, 550, 25)))
            deny(() -> editor.region(singleAction(action)), "editor reserved region");
        for (Snapshot panel : List.of(text, tts)) {
            check(panel.exclusions().contains(new Bounds(0, 0, 720, 140)), "panel excludes the editor top bar");
            for (String action : List.of(tap(640, 35), tap(510, 35)))
                deny(() -> panel.region(singleAction(action)), "panel export exclusion");
        }
    }

    private static void checkShiftedHeader(List<JSONObject> scenes, List<SurfaceProfile> profiles) throws Exception {
        for (int page : new int[]{0, 2}) {
            JSONObject scene = new JSONObject(scenes.get(page).toString());
            int header = indexOf(scene, "main_activity_header_layout");
            shiftSubtree(scene, header, 86);
            nodes(scene).getJSONObject(header).put("bounds", rect(0, 185, 720, 255));
            find(scene, "fragment_container_topbar", null).put("bounds", rect(0, 185, 720, 255));
            find(scene, "fl_subscribe_with_text_container", null);
            find(scene, "marquee_tv_subscribe", "Try Standard 7 days for ¥0");

            Snapshot surface = inspect(scene, profiles);
            check(surface.page().endsWith("/" + PAGES.get(page)), "shifted subscription header permits the front page");
            Bounds excluded = page == 0 ? new Bounds(0, 0, 720, 320) : new Bounds(0, 185, 720, 255);
            check(surface.exclusions().contains(excluded), "shifted header is fully excluded");
            deny(() -> surface.region(singleAction(tap(130, 220))), "shifted subscription header");
            if (page == 0) {
                allow(surface, tap(232, 560));
                JSONObject overlap = new JSONObject(scene.toString());
                shiftSubtree(overlap, header, 245);
                find(overlap, "fragment_container_topbar", null).put("bounds", rect(0, 430, 720, 500));
                check(rejectionLine(() -> inspect(overlap, profiles), "header covering the card").contains("code=home_card_overlap"),
                        "an overlapping header is diagnosed as home_card_overlap");
                int creation = indexOf(scene, "fragment_container_creation");
                shiftSubtree(scene, creation, -137);
                check(rejectionLine(() -> inspect(scene, profiles), "card starting at y=319").contains("code=home_card_overlap"),
                        "the card cannot enter the fixed header exclusion");
                shiftSubtree(scene, creation, 1);
                allow(inspect(scene, profiles), tap(232, 320));
            } else {
                allow(surface, tap(130, 130), tap(155, 280), swipe(160, 804, 160, 260));
                deny(() -> surface.region(singleAction(swipe(160, 804, 160, 180))),
                        "a swipe cannot cross the shifted header");
            }

            JSONObject blocked = new JSONObject(scene.toString());
            int risky = appendNode(blocked, header, "subscriptionDialog", "Continue", rect(90, 208, 210, 245), true);
            JSONObject node = nodes(blocked).getJSONObject(risky);
            for (String id : List.of("subscriptionDialog", "paywall", "permissionController", "promoPopup")) {
                node.put("resourceId", PACKAGE + ":id/" + id);
                deny(() -> inspect(blocked, profiles), "shifted chrome cannot hide " + id);
            }
            node.put("resourceId", PACKAGE + ":id/promo").put("className", "android.app.Dialog");
            deny(() -> inspect(blocked, profiles), "dialog class inside the shifted header");
            node.put("className", "android.widget.Button").put("contentDesc", "Permission required");
            deny(() -> inspect(blocked, profiles), "permission prompt inside the shifted header");
            node.put("parent", indexOf(blocked, "main_root_slide")).put("contentDesc", "").put("text", "Upgrade");
            deny(() -> inspect(blocked, profiles), "a risky promotion must descend from known chrome");
        }
    }

    private static void checkCarouselAndKeyboard(List<JSONObject> scenes, List<SurfaceProfile> profiles) throws Exception {
        for (int page : new int[]{0, 2}) {
            JSONObject scene = new JSONObject(scenes.get(page).toString());
            int carousel = indexOf(scene, "fragment_container_background");
            int offer = appendNode(scene, carousel, "carousel_offer", "", rect(500, 300, 700, 400), true);
            JSONObject promo = nodes(scene).getJSONObject(offer);
            for (String label : List.of("Pro", "VIP", "Free trial", "Share")) {
                promo.put("text", label).put("contentDesc", label);
                Snapshot snapshot = inspect(scene, profiles);
                check(snapshot.page().endsWith(page == 0 ? "/home" : "/picker"), "the covered carousel copy is harmless");
                allow(snapshot, page == 0 ? tap(232, 560) : tap(155, 170));
                if (page == 0) deny(() -> snapshot.region(singleAction(tap(600, 350))), "carousel has no home tap region");
            }
            promo.put("parent", indexOf(scene, "main_root_slide"));
            deny(() -> inspect(scene, profiles), "the promo exception requires carousel ancestry");
            promo.put("parent", carousel);
            for (String id : List.of("subscriptionDialog", "paywall", "permissionController")) {
                promo.put("resourceId", PACKAGE + ":id/" + id).put("text", "Continue").put("contentDesc", "");
                deny(() -> inspect(scene, profiles), "structural " + id + " within carousel");
            }
        }

        JSONObject keyboardScene = new JSONObject(scenes.get(4).toString());
        JSONArray windows = keyboardScene.getJSONArray("windows");
        JSONObject app = windows.getJSONObject(0);
        JSONObject ime = keyboard();
        keyboardScene.put("windows", new JSONArray().put(ime).put(app));
        Snapshot input = inspect(keyboardScene, profiles);
        check(input.exclusions().contains(new Bounds(0, 460, 720, 1280)), "IME bounds are clipped to the verified display");
        allow(input, tap(300, 420), tap(671, 420), TYPE);
        deny(() -> input.region(singleAction(tap(300, 500))), "keyboard key tap");
        int editorIndex = input.region(singleAction(TYPE)).nodeIndex();
        check(app.getJSONArray("nodes").getJSONObject(editorIndex).getString("resourceId").endsWith(":id/etTextContent")
                && PhoneTextInput.verifiedApplicationWindow(keyboardScene, input.signature()) == app.getInt("windowId"),
                "text input verifies the same signed scene and uses the application-local node index");

        JSONObject coveredEditor = new JSONObject(scenes.get(1).toString());
        coveredEditor.getJSONArray("windows").put(keyboard().put("bounds", rect(300, 800, 720, 1280)));
        Snapshot editor = inspect(coveredEditor, profiles);
        allow(editor, tap(240, 1244));
        deny(() -> editor.region(singleAction(tap(400, 870))), "IME overrides an approved tap region");
        deny(() -> editor.region(singleAction(swipe(240, 874, 390, 874))), "swipe cannot cross the keyboard");

        ime.put("bounds", rect(0, 410, 720, 1280));
        try {
            PhoneTextInput.verifiedApplicationWindow(keyboardScene, input.signature());
            throw new AssertionError("a moving keyboard invalidates the verified text signature");
        } catch (IOException stale) {
            check(stale.getMessage().equals("SCENE_CHANGED"), "the text helper verifies keyboard geometry again");
        }
        check(inspect(keyboardScene, profiles).regions().stream().noneMatch(region -> region.kind() == Kind.TYPE_TEXT),
                "an editor partially covered by the keyboard cannot receive text");
        for (int type : new int[]{AccessibilityWindowInfo.TYPE_APPLICATION, AccessibilityWindowInfo.TYPE_SYSTEM,
                AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY}) {
            deny(() -> inspect(extraWindow(scenes.get(4), type), profiles), "only an IME can accompany the app");
        }
        keyboardScene.put("windows", new JSONArray().put(app).put(keyboard()).put(keyboard().put("windowId", 1000)));
        deny(() -> inspect(keyboardScene, profiles), "another window is rejected even when two are valid");
    }

    private static JSONObject keyboard() {
        return new JSONObject().put("windowId", 999).put("type", AccessibilityWindowInfo.TYPE_INPUT_METHOD)
                .put("bounds", rect(-10, 460, 730, 1320));
    }

    private static void checkSceneStability(List<JSONObject> scenes, List<SurfaceProfile> profiles) throws Exception {
        JSONObject home = new JSONObject(Files.readString(FIXTURES.resolve("live_probe_home.json")));
        Snapshot initial = inspect(home, profiles);
        var newVideo = singleAction(tap(232, 560));
        find(home, "home_background_large_title", null).put("text", "Animate photos in AI Lab");
        find(home, "home_background_indicator_progress", null).put("bounds", rect(633, 413, 680, 418));
        Snapshot animated = inspect(home, profiles);
        check(!initial.signature().equals(animated.signature()), "carousel changed the raw tree");
        verify(initial, animated, newVideo);
        deny(() -> verify(initial, animated, singleAction(tap(120, 137))), "unchanged header stays excluded");

        JSONObject window = home.getJSONArray("windows").getJSONObject(0);
        window.put("windowId", initial.window() + 1);
        sceneChanged(() -> verify(initial, inspect(home, profiles), newVideo), "different window fails stability");
        window.put("windowId", initial.window());
        JSONObject picker = new JSONObject(scenes.get(2).toString()).put("displayId", home.getInt("displayId"));
        picker.getJSONArray("windows").getJSONObject(0).put("windowId", initial.window());
        sceneChanged(() -> verify(initial, inspect(picker, profiles), null), "different page in the same window fails stability");

        find(home, "creation_view", null).put("bounds", rect(25, 456, 441, 636));
        Snapshot moved = inspect(home, profiles);
        allow(moved, tap(232, 560));
        sceneChanged(() -> verify(initial, moved, newVideo), "moving New video fails stability even when the tap still fits");
    }

    private static void closeCapturedPanel(JSONObject node) {
        if ((PACKAGE + ":id/panelFragmentContainer").equals(node.optString("id"))) {
            node.put("children", new JSONArray());
            return;
        }
        var children = node.optJSONArray("children");
        if (children != null) {
            for (int i = 0; i < children.length(); i++) closeCapturedPanel(children.getJSONObject(i));
        }
    }

    private static void shiftSubtree(JSONObject scene, int root, int dy) {
        JSONArray entries = nodes(scene);
        for (int i = root; i < entries.length(); i++) {
            JSONObject entry = entries.getJSONObject(i);
            int ancestor = i;
            while (ancestor > root) ancestor = entries.getJSONObject(ancestor).getInt("parent");
            if (ancestor == root) {
                JSONArray bounds = entry.getJSONArray("bounds");
                entry.put("bounds", rect(bounds.getInt(0), bounds.getInt(1) + dy, bounds.getInt(2), bounds.getInt(3) + dy));
            }
        }
    }

    private static void checkDynamicLayouts(List<JSONObject> scenes, List<SurfaceProfile> profiles) throws Exception {
        JSONObject home = new JSONObject(scenes.get(0).toString());
        shiftSubtree(home, indexOf(home, "fragment_container_creation"), -48);
        for (String banner : List.of("Pro", "Standard", "Try Standard 7 days for ¥0", "Upgrade for the full experience")) {
            find(home, "marquee_tv_subscribe", null).put("text", banner);
            Snapshot surface = inspect(home, profiles);
            check(surface.page().equals("capcut_home_v20/home"), "home recognition accepts changed header copy");
            check(surface.exclusions().contains(new Bounds(0, 0, 720, 320)), "the whole home header is excluded");
            allow(surface, tap(228, 410), tap(228, 512));
            deny(() -> surface.region(singleAction(tap(228, 600))), "tap outside the shifted New video card");
            deny(() -> surface.region(singleAction(tap(120, 137))), "top bar");
        }
        appendNode(home, indexOf(home, "main_activity_header_layout"), "memberBadge", "Pro", rect(90, 113, 150, 155), true);
        allow(inspect(home, profiles), tap(228, 512));
        var headerModal = new JSONObject(home.toString());
        appendNode(headerModal, indexOf(headerModal, "main_activity_header_layout"),
                "subscriptionDialog", "Pro", rect(90, 113, 210, 155), true);
        deny(() -> inspect(headerModal, profiles), "a modal inside the header cannot be treated as chrome");
        JSONObject clickableCard = find(home, "creation_view", null);
        clickableCard.put("clickable", true);
        allow(inspect(home, profiles), tap(228, 512));
        clickableCard.put("bounds", rect(24, 408, 440, 950));
        deny(() -> inspect(home, profiles), "expanded card cannot reach the projects list");

        JSONObject picker = new JSONObject(scenes.get(2).toString());
        find(picker, "marquee_tv_subscribe", null).put("text", "Pro");
        find(picker, "sb_media_select_done", "Add").put("enabled", true).put("text", "Add (1)");
        appendNode(picker, indexOf(picker, "grid_root"), "selectionDecoration", "", rect(0, 147, 120, 260), false);
        Snapshot pickerSurface = inspect(picker, profiles);
        check(pickerSurface.page().equals("capcut_picker_v20/picker"), "the picker covers the home Pro badge");
        allow(pickerSurface, tap(130, 130), tap(155, 170), tap(640, 1220), swipe(160, 804, 160, 220));
        deny(() -> pickerSurface.region(singleAction(tap(120, 155))), "header overlapping the picker grid");

        JSONObject editor = new JSONObject(scenes.get(1).toString());
        JSONObject statusBar = find(editor, "status_bar_view", null);
        for (JSONArray invalid : List.of(rect(0, 0, 720, 0), rect(0, 0, 720, 141),
                rect(1, 0, 720, 99), rect(0, 1, 720, 99), rect(0, 0, 719, 99))) {
            statusBar.put("bounds", invalid);
            deny(() -> inspect(editor, profiles), "status bar cannot cover content outside its reserved bounds");
        }
        statusBar.put("bounds", rect(0, 0, 720, 140));
        shiftSubtree(editor, indexOf(editor, "topBarContainer"), 60);
        int state = indexOf(editor, "editStateUiLayout");
        appendNode(editor, state, "floatingTooltipContainer", "Drag to adjust", rect(180, 800, 340, 830), false);
        appendNode(editor, indexOf(editor, "previewerContainer"), "selectionOutline", "", rect(300, 200, 420, 500), false);
        int secondaryTools = appendNode(editor, indexOf(editor, "dockerContainer"), "secondaryTools",
                "", rect(100, 1175, 700, 1280), false);
        int delete = appendNode(editor, secondaryTools, "toolItem", "", rect(460, 1175, 550, 1280), true);
        appendNode(editor, delete, "toolTitle", "Delete", rect(470, 1225, 540, 1250), false);
        for (String resolution : List.of("1080P", "720P", "4K", "AI UHD")) {
            find(editor, "tv_export_resolution", null).put("text", resolution);
            Snapshot surface = inspect(editor, profiles);
            check(surface.page().equals("capcut_editor_v20/editor"), "dynamic toolbar matches editor");
            check(surface.exclusions().contains(new Bounds(0, 0, 720, 140)), "editor excludes export");
            allow(surface, tap(400, 870), tap(240, 1244), tap(500, 1190));
            for (String action : List.of(tap(640, 95), tap(510, 95)))
                deny(() -> surface.region(singleAction(action)), "dynamic editor reserved control");
        }
        JSONObject previewDelete = new JSONObject(editor.toString());
        int selection = appendNode(previewDelete, indexOf(previewDelete, "previewerContainer"),
                "select_frame_layout", "", rect(440, 825, 550, 980), false);
        int previewButton = appendNode(previewDelete, selection, "delete", "", rect(470, 865, 500, 900), true);
        nodes(previewDelete).getJSONObject(previewButton).put("className", "android.widget.ImageButton");
        deny(() -> inspect(previewDelete, profiles).region(singleAction(tap(485, 880))), "preview Delete stays reserved");
        JSONObject movedDelete = new JSONObject(editor.toString());
        nodes(movedDelete).getJSONObject(delete).put("bounds", rect(450, 760, 550, 1280));
        deny(() -> inspect(movedDelete, profiles), "Delete outside the toolbar is unsafe");
        JSONObject deleteDialog = overlay(editor, "confirmation_dialog", "Delete", secondaryTools);
        deny(() -> inspect(deleteDialog, profiles), "Delete in a dialog is unsafe");
        JSONObject accountDelete = new JSONObject(editor.toString());
        appendNode(accountDelete, secondaryTools, "delete_account", "Delete", rect(460, 1175, 550, 1280), true);
        deny(() -> inspect(accountDelete, profiles), "account Delete cannot be treated as a segment tool");
        JSONObject homeDelete = overlay(home, "project_menu_delete", "Delete", indexOf(home, "base_container"));
        deny(() -> inspect(homeDelete, profiles), "home project Delete is unsafe");
    }

    private static int indexOf(JSONObject scene, String id) {
        JSONObject target = find(scene, id, null);
        JSONArray entries = nodes(scene);
        for (int i = 0; i < entries.length(); i++) if (entries.getJSONObject(i) == target) return i;
        throw new AssertionError("Missing node index");
    }

    private static int appendNode(JSONObject scene, int parent, String id, String text, JSONArray bounds, boolean clickable) {
        JSONArray entries = nodes(scene);
        int index = entries.length();
        entries.put(node(PACKAGE + ":id/" + id, text, bounds).put("parent", parent).put("clickable", clickable));
        return index;
    }

    private static String rejectionLine(Checked attempted, String message) throws Exception {
        var bytes = new ByteArrayOutputStream();
        PrintStream previous = System.err;
        try (var captured = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            System.setErr(captured);
            deny(attempted, message);
        } finally {
            System.setErr(previous);
        }
        return bytes.toString(StandardCharsets.UTF_8).stripTrailing();
    }

    private static void checkRedactedDiagnostic(JSONObject original, List<SurfaceProfile> profiles) throws Exception {
        JSONObject editor = new JSONObject(original.toString());
        String sanitized = "login_sheet_" + "aB0_.-".repeat(6);
        int index = appendNode(editor, indexOf(editor, "editStateUiLayout"),
                "login_sheet_?\n" + "aB0_.-".repeat(6) + "余tail", "Log in: private synthetic caption",
                rect(0, 760, 720, 1280), true);
        JSONObject node = nodes(editor).getJSONObject(index);
        node.put("contentDesc", "private synthetic description").put("hintText", "private synthetic hint");
        Path runtime = Files.createTempDirectory("surface-reject-test");
        Path directory = runtime.resolve("phone-subgoal");
        Path rejected = directory.resolve("last_surface_reject.txt");
        var previous = TaskBroker.ROOT;
        TaskBroker.ROOT = runtime.toFile();
        try {
            writeRejection(rejected, "older rejection");
            String prefix = "phone_subgoal surface_unverified code=risky_node page=editor id=" + index + " rid=";
            String suffix = " elapsedMs=[0-9]+ timestampMs=[0-9]+";
            String line = rejectionLine(() -> inspect(editor, profiles), "diagnosed risky node");
            check(line.matches(java.util.regex.Pattern.quote(prefix + sanitized) + suffix),
                    "diagnostic contains only the first 48 safe local ID characters and timing");
            check(Files.readString(rejected).equals(line + "\n"), "same redacted diagnostic replaces the prior record");

            node.put("resourceId", PACKAGE + ":id/※!");
            String emptyId = rejectionLine(() -> inspect(editor, profiles), "no safe resource ID characters");
            check(emptyId.matches(java.util.regex.Pattern.quote(prefix + "-") + suffix), "empty resource ID is represented by a dash");
            check(Files.readString(rejected).equals(emptyId + "\n"), "latest redacted diagnostic is persisted");
            try (var files = Files.list(directory)) {
                check(files.toList().equals(List.of(rejected)), "no temporary diagnostics are left behind");
            }
            writeRejection(rejected.resolve("child"), line);
            check(Files.readString(rejected).equals(emptyId + "\n"), "unwritable destination leaves the current record intact");
        } finally {
            TaskBroker.ROOT = previous;
            Files.deleteIfExists(rejected);
            Files.deleteIfExists(directory);
            Files.deleteIfExists(runtime);
        }
    }

    private static void checkPackageDump(List<SurfaceProfile> profiles) throws Exception {
        String dump = """
                Activity Resolver Table:
                  Non-Data Actions:
                      android.intent.action.MAIN:

                Packages:
                 Package [com.lemon.lvoverseas] (c9b3f7):
                  appId=10421
                  versionCode=20400000 minSdk=24 targetSdk=35
                  minExtensionVersions=[]
                  versionName=20.4.0
                  User 0: ceDataInode=548 deDataInode=250 installed=true hidden=false suspended=false stopped=false enabled=0
                   installReason=0
                  User 10: ceDataInode=0 deDataInode=0 installed=false hidden=false suspended=false stopped=true enabled=0
                """;
        InstalledVersion installed = installedVersion(dump, PACKAGE, 0);
        check(installed.equals(new InstalledVersion(20400000L, "20.4.0")), "Android package dump provides both versions");
        check(installed.matchingProfiles(PACKAGE, profiles).size() == 5, "the measured version selects all five profiles");
        check(installedVersion(dump.replace("versionName=20.4.0", "versionName=20.4.1"), PACKAGE, 0)
                .matchingProfiles(PACKAGE, profiles).isEmpty(), "an unmeasured release enables no CapCut profiles");
        check(installedVersion(dump.replace("20400000", "4294967297").replace("versionName=20.4.0", "versionName=null"),
                PACKAGE, 0).equals(new InstalledVersion(4294967297L, null)), "full version code survives a null version name");

        deny(() -> installedVersion(dump, PACKAGE, 10), "uninstalled user");
        deny(() -> installedVersion(dump.replace("installed=false", "installed=true"), PACKAGE, 1),
                "absent user ID cannot match installed user 10");
        deny(() -> installedVersion(dump.replace("User 0:", "User 20:"), PACKAGE, 0), "another installed user");
        deny(() -> installedVersion(dump.replace(PACKAGE, PACKAGE + ".clone"), PACKAGE, 0), "package name prefix");
        deny(() -> installedVersion(dump.replace(PACKAGE, "clone." + PACKAGE), PACKAGE, 0), "package name suffix");
        deny(() -> installedVersion(dump.replace("Packages:", "Hidden system packages:"), PACKAGE, 0), "inactive system copy");
        deny(() -> installedVersion(dump.replace("installed=true", "notinstalled=true"), PACKAGE, 0), "installation key boundary");
        deny(() -> installedVersion(dump.replace("installed=true", "installed=trueish"), PACKAGE, 0), "installation value boundary");
        deny(() -> installedVersion(dump.replace("installed=true", "installed=true installed=false"), PACKAGE, 0),
                "duplicate installation values");
        deny(() -> installedVersion(dump.replace("versionCode=20400000", "versionCode=20400000oops"), PACKAGE, 0),
                "version code must be numeric");
        deny(() -> installedVersion(dump.replace("versionName=20.4.0", "split=A"), PACKAGE, 0), "missing version field");
        deny(() -> installedVersion(dump.replace("  versionName=20.4.0", "    versionName=20.4.0"), PACKAGE, 0),
                "nested fields cannot provide the package version");

        String block = dump.substring(dump.indexOf(" Package ["));
        String other = block.replace(PACKAGE, PACKAGE + ".clone");
        check(installedVersion(dump + other, PACKAGE, 0).equals(installed), "sibling package does not affect exact match");
        deny(() -> installedVersion(dump.replace("User 0:", "User 20:") + other, PACKAGE, 0),
                "sibling cannot supply the target package installation");
        deny(() -> installedVersion(dump + block, PACKAGE, 0), "duplicate exact-package records");
    }

    private static void checkVersionCache() throws Exception {
        var clock = new AtomicLong();
        var probes = new AtomicInteger();
        VersionProbe probe = () -> new InstalledVersion(probes.incrementAndGet(), "20.4.0");
        clearVersionCacheForTests();
        try {
            InstalledVersion first = cachedVersion(0, PACKAGE, clock::get, probe);
            clock.set(TimeUnit.SECONDS.toNanos(29));
            check(cachedVersion(0, PACKAGE, clock::get, probe).equals(first) && probes.get() == 1,
                    "one installed-version probe serves repeated checks until expiry");
            check(!cachedVersion(10, PACKAGE, clock::get, probe).equals(first)
                    && !cachedVersion(0, "test.example.other", clock::get, probe).equals(first),
                    "users and packages do not share a cached version");
            clock.set(TimeUnit.SECONDS.toNanos(30));
            check(!cachedVersion(0, PACKAGE, clock::get, probe).equals(first) && probes.get() == 4,
                    "an expired version is refreshed at 30 seconds");
            clearVersionCacheForTests();
            deny(() -> cachedVersion(0, PACKAGE, clock::get, () -> { throw unavailable(); }), "failed probe");
            check(cachedVersion(0, PACKAGE, clock::get, probe).name().equals("20.4.0") && probes.get() == 5,
                    "failed probes are retried");
        } finally {
            clearVersionCacheForTests();
        }
    }

    private static void checkActor(List<JSONObject> scenes) throws Exception {
        try (var actor = new Fixture(PACKAGE)) {
            actor.settings = SETTINGS.toString();
            for (int[] point : List.of(new int[]{0, 120, 137}, new int[]{0, 675, 1086},
                    new int[]{1, 640, 35}, new int[]{1, 510, 35})) {
                actor.probeScene = new JSONObject(scenes.get(point[0]).toString()).put("displayId", 7);
                int before = actor.bodies.size();
                actor.model(tap(point[1], point[2]));
                expect(actor.run(args()), "needs_brain", "SURFACE_UNVERIFIED", 0, "rejected_before_input", false);
                check(actor.bodies.size() == before + 1 && actor.inputCount() == 0,
                        "denied coordinate sends no new frame after the decision and injects nothing");
            }

            JSONObject tone = new JSONObject(scenes.get(3).toString()).put("displayId", 7);
            JSONObject editor = new JSONObject(scenes.get(1).toString()).put("displayId", 7);
            JSONObject hiddenInput = new JSONObject(editor.toString());
            int state = indexOf(editor, "editStateUiLayout");
            appendNode(hiddenInput, state, "field", "", rect(20, 760, 700, 820), true);
            nodes(hiddenInput).getJSONObject(nodes(hiddenInput).length() - 1).put("className", "android.widget.EditText");
            JSONObject password = new JSONObject(scenes.get(0).toString()).put("displayId", 7);
            find(password, "marquee_tv_subscribe", null).put("text", "Pro").put("password", true);
            for (JSONObject interrupted : List.of(
                    overlay(tone, "upgradeCard", "Try CapCut Pro", indexOf(tone, "editStateUiLayout")),
                    overlay(editor, "subscription_sheet", "Subscribe", state),
                    overlay(editor, "login_sheet", "Sign in", state),
                    overlay(editor, "payment_form", "Pay now", state),
                    overlay(editor, "confirm_sheet", "Delete project", indexOf(editor, "dockerContainer")),
                    overlay(editor, "share_sheet", "Share to TikTok", state),
                    overlay(tone, "unfamiliarView", "Continue", 0),
                    overlay(editor, "selectionList", "", indexOf(editor, "exportBottomPanelContainer")),
                    overlay(editor, "configOptions", "", indexOf(editor, "dialog_export_config_layout")),
                    hiddenInput, password, extraWindow(editor, 1), extraWindow(tone, 4))) {
                actor.probeScene = interrupted;
                int before = actor.bodies.size();
                long capturesBefore = actor.frames.get();
                expect(actor.run(args()), "needs_brain", "SURFACE_UNVERIFIED", 0, "rejected_before_input", false);
                check(actor.bodies.size() == before && actor.frames.get() == capturesBefore && actor.inputCount() == 0,
                        "unverified initial surface sends no screenshot and injects nothing");
            }
            JSONObject text = new JSONObject(scenes.get(4).toString()).put("displayId", 7);
            text.getJSONArray("windows").put(keyboard());
            actor.probeScene = text;
            actor.reply(exchange -> {
                var changed = new JSONObject(text.toString());
                find(changed, "tv_export_resolution", null).put("text", "4K");
                actor.probeScene = changed;
                actor.color++;
                send(exchange, 200, envelope(TYPE));
            });
            actor.model(DONE);
            expect(actor.run(captionGoal()), "done", "GOAL_VISIBLE", 1, "dispatched", true);
            actor.model(TYPE);
            expect(actor.run(args().put("goal", "Set the caption\nTEXT_JSON=\"different\"")),
                    "needs_brain", "MODEL_INVALID", 0, "rejected_before_input", true);
            check(actor.delivered.equals(List.of("type_text")), "only a byte-exact goal caption is delivered");

            for (JSONObject interrupted : List.of(overlay(editor, "subscription_sheet", "Subscribe", state),
                    extraWindow(editor, 4))) {
                actor.probeScene = editor;
                actor.beforeInput = () -> actor.probeScene = interrupted;
                int before = actor.bodies.size(), inputs = actor.inputCount();
                long captures = actor.frames.get(), probes = actor.surfaceReads.get();
                actor.model(batch(tap(240, 1244), tap(400, 870)));
                expect(actor.run(args()), "needs_brain", "SURFACE_UNVERIFIED", 1, "dispatched", false);
                check(actor.bodies.size() == before + 1 && actor.inputCount() == inputs + 1
                        && actor.frames.get() == captures + 4 && actor.surfaceReads.get() == probes + 7,
                        "an unsafe transition stops the rest of the batch and keeps every retry frame private");
            }

            JSONObject home = new JSONObject(scenes.get(0).toString()).put("displayId", 7);
            JSONObject picker = new JSONObject(scenes.get(2).toString()).put("displayId", 7);
            actor.probeScene = home;
            actor.beforeInput = () -> actor.probeScene = picker;
            actor.afterFencedCapture = () -> actor.color++;
            long captures = actor.frames.get(), probes = actor.surfaceReads.get();
            actor.reply(exchange -> {
                actor.color++;
                send(exchange, 200, envelope(tap(228, 560)));
            });
            actor.model(DONE);
            JSONObject opened = actor.run(args());
            expect(opened, "done", "GOAL_VISIBLE", 1, "dispatched", true);
            check(actor.frames.get() == captures + 2 && actor.surfaceReads.get() == probes + 5
                    && body(opened).getJSONObject("finalFrame").getLong("frameSequence") == actor.frames.get(),
                    "New video works through carousel motion with one pre-input probe and no extra capture");
            actor.afterFencedCapture = null;
            actor.beforeInput = null;
            actor.reply(exchange -> {
                actor.color++;
                send(exchange, 200, envelope(swipe(160, 804, 160, 220)));
            });
            actor.model(DONE);
            expect(actor.run(args()), "done", "GOAL_VISIBLE", 1, "dispatched", true);
            actor.beforeInput = () -> actor.probeScene = home;
            actor.reply(exchange -> {
                actor.color++;
                send(exchange, 200, envelope(BACK));
            });
            actor.model(DONE);
            expect(actor.run(args()), "done", "GOAL_VISIBLE", 1, "dispatched", true);
            check(actor.delivered.equals(List.of("type_text", "tap 240,1244", "tap 240,1244", "tap 228,560", "swipe", "back")),
                    "real page rules authorize the four action types through the actor");
        }
    }

    private static void checkBatches(List<JSONObject> scenes) throws Exception {
        try (var actor = new Fixture(PACKAGE)) {
            actor.settings = SETTINGS.toString();
            var picker = new JSONObject(scenes.get(2).toString()).put("displayId", 7);
            find(picker, "sb_media_select_done", "Add").put("enabled", true).put("text", "Add (1)");
            var editor = new JSONObject(scenes.get(1).toString()).put("displayId", 7);
            actor.probeScene = picker;
            actor.beforeInput = () -> { if (actor.delivered.size() == 6) actor.probeScene = editor; };
            actor.model(batch(tap(155, 170), tap(380, 180), tap(620, 190), tap(155, 400), tap(380, 410),
                    tap(640, 1220)), DONE);
            var result = expect(actor.run(args()), "done", "GOAL_VISIBLE", 6, "dispatched", true);
            check(actor.frames.get() == 2 && actor.surfaceReads.get() == 10 && actor.bodies.size() == 2
                    && result.getJSONArray("trace").getString(0).endsWith("→ batched")
                    && result.getJSONArray("trace").getString(5).equals("6 tap 640,1220 → fresh_frame"),
                    "six picker steps use one model plan and one final observation");
        }
        try (var actor = new Fixture(PACKAGE)) {
            actor.settings = SETTINGS.toString();
            var text = new JSONObject(scenes.get(4).toString()).put("displayId", 7);
            var focused = new JSONObject(text.toString());
            find(focused, "etTextContent", null).put("focused", true).put("text", "Previously visible");
            focused.getJSONArray("windows").put(keyboard());
            actor.probeScene = text;
            actor.beforeInput = () -> {
                if (actor.delivered.size() == 1) actor.probeScene = focused;
            };
            actor.model(batch(tap(300, 420), TYPE, tap(671, 420)), DONE);
            expect(actor.run(captionGoal()), "done", "GOAL_VISIBLE", 3, "dispatched", true);
            check(actor.delivered.equals(List.of("tap 300,420", "type_text", "tap 671,420"))
                    && actor.frames.get() == 2 && actor.bodies.size() == 2,
                    "text is entered against the refreshed editor signature and all three actions share one observation");
        }
        try (var actor = new Fixture(PACKAGE)) {
            actor.settings = SETTINGS.toString();
            actor.probeScene = new JSONObject(scenes.get(1).toString()).put("displayId", 7);
            actor.model(batch(tap(240, 1244), tap(640, 35), tap(400, 870)), DONE);
            var result = expect(actor.run(args()), "done", "GOAL_VISIBLE", 1, "dispatched", true);
            check(actor.delivered.equals(List.of("tap 240,1244")) && actor.frames.get() == 2
                    && result.getJSONArray("trace").getString(0).endsWith("→ fresh_frame"),
                    "Export and later actions stop at the safe batch prefix");
        }
    }

    public static void main(String[] args) throws Exception {
        JSONObject raw;
        try (var input = new GZIPInputStream(Files.newInputStream(FIXTURES.resolve("capcut-v20.4.0-pixel9.json.gz")))) {
            raw = new JSONObject(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
        check(raw.getString("device").equals("Pixel 9") && raw.getString("version").equals("20.4.0")
                && raw.getString("package").equals(PACKAGE) && raw.getInt("displayId") == DISPLAY, "real survey provenance");
        var profiles = PhoneSubgoalModel.Config.read(SETTINGS.toString()).profiles();
        checkLiveHome(profiles);
        check(PhoneSubgoalModel.Config.read(null).profiles().isEmpty() && profiles.size() == 5, "all five profiles are private opt-ins");
        checkPackageDump(profiles);
        var pages = raw.getJSONObject("pages");
        var scenes = new ArrayList<JSONObject>();
        for (int i = 0; i < PAGES.size(); i++) {
            var scene = replay(pages.getJSONObject(PAGES.get(i)), DISPLAY);
            var snapshot = inspect(scene, profiles);
            check(snapshot.page().equals(NAMES.getString(i) + "/" + MODES.get(i)), "exact profile on " + PAGES.get(i));
            scenes.add(scene);
        }
        find(scenes.get(2), "tv_creation_new", "New video");
        find(scenes.get(3), "mPreview", null);
        find(scenes.get(4), "mPreview", null);
        deny(() -> inspect(scenes.get(2), profiles.subList(0, 1)), "disabled picker never falls back to covered home");
        for (int i : new int[]{3, 4}) {
            deny(() -> inspect(scenes.get(i), profiles.subList(1, 2)), "disabled modal never falls back to covered editor");
        }
        var shortId = new JSONObject(scenes.get(4).toString());
        find(shortId, "etTextContent", null).put("resourceId", "id/etTextContent");
        deny(() -> inspect(shortId, profiles), "short id cannot prove a fully qualified editing control");
        checkActions(scenes, profiles);
        checkShiftedHeader(scenes, profiles);
        checkCarouselAndKeyboard(scenes, profiles);
        checkSceneStability(scenes, profiles);
        checkRedactedDiagnostic(scenes.get(1), profiles);
        checkVersionCache();
        var selectedCaption = new JSONObject(pages.getJSONObject("tts").toString());
        closeCapturedPanel(selectedCaption.getJSONArray("windows").getJSONObject(0).getJSONObject("root"));
        Snapshot editingCaption = inspect(replay(selectedCaption, DISPLAY), profiles);
        check(editingCaption.page().equals("capcut_editor_v20/editor"), "closed panel exposes the real text toolbar");
        allow(editingCaption, tap(500, 1190));

        TaskBroker.ROOT = Files.createTempDirectory("capcut-subgoal-").toFile();
        try {
            checkDynamicLayouts(scenes, profiles);
            checkActor(scenes);
            checkBatches(scenes);
        } finally {
            SkillUninstall.deleteTree(TaskBroker.ROOT.toPath());
        }
        System.out.println("CapCutSurfaceProfileTest: 5 surveyed pages and 1 production probe, " + ObservedActionTest.checks + " host checks passed");
    }
}
