package org.agentos.lab;

import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.agentos.lab.PhoneSubgoalModel.Kind;
import static org.agentos.lab.PhoneSubgoalSurface.*;

final class CapCutSurfaceProfiles {
    static final String PACKAGE = "com.lemon.lvoverseas";
    private static final String VERSION = "20.4.0";
    private static final String TITLE = "CapCut";
    private static final Bounds HOME_CARD = new Bounds(24, 456, 440, 636);
    private static final Bounds VIDEO_TAB = new Bounds(0, 75, 360, 147);
    private static final Bounds MEDIA_GRID = new Bounds(0, 147, 720, 1141);
    private static final Bounds PICKER_ADD = new Bounds(591, 1206, 696, 1248);
    private static final Bounds EDITOR_WORKSPACE = new Bounds(0, 771, 720, 1280);
    private static final Bounds EDITOR_TOP = new Bounds(0, 0, 720, 68);
    private static final Bounds TONE_PANEL = new Bounds(0, 760, 720, 1280);
    private static final Bounds HOME_HEADER = new Bounds(0, 99, 720, 165);
    private static final Target BACK = new Target(Kind.BACK, null, null);

    private static final Selector TEXT_FIELD = new Selector(id("etTextContent"), null, null, null, null,
            id("cl_panel_text"), true);
    private static final Selector TEXT_OK = control("btnOk", null, "cl_panel_text");
    private static final Selector ADD = control("sb_media_select_done", null, "grid_root");
    private static final Selector EXPORT = control("tvExport", "Export", "topBarContainer");
    private static final Selector TONE_CONFIRM = control("iv_tone_confirm_in_tab_line", null, "cl_panel_tone_select_outer");

    private static final SurfaceProfile TEXT = profile("text_input",
            List.of(TEXT_FIELD, TEXT_OK),
            List.of(new Target(Kind.TYPE_TEXT, TEXT_FIELD, null),
                    new Target(Kind.TAP, TEXT_FIELD, null), new Target(Kind.TAP, TEXT_OK, null), BACK), List.of());
    private static final SurfaceProfile TTS = profile("tts_panel", List.of(TONE_CONFIRM),
            List.of(area(Kind.TAP, TONE_PANEL), area(Kind.SWIPE, TONE_PANEL), BACK), List.of(EDITOR_TOP));
    private static final SurfaceProfile PICKER = profile("picker", List.of(ADD),
            List.of(area(Kind.TAP, MEDIA_GRID), area(Kind.SWIPE, MEDIA_GRID), area(Kind.TAP, VIDEO_TAB),
                    new Target(Kind.TAP, ADD, PICKER_ADD, true), BACK), List.of());
    private static final SurfaceProfile EDITOR = profile("editor",
            List.of(control("mPreview", null, "previewerContainer"), EXPORT),
            List.of(area(Kind.TAP, EDITOR_WORKSPACE), area(Kind.SWIPE, EDITOR_WORKSPACE), BACK), List.of(EDITOR_TOP));
    private static final SurfaceProfile HOME = profile("home",
            List.of(control("tv_creation_new", "New video", "creation_view")),
            List.of(area(Kind.TAP, HOME_CARD)), List.of());

    // Covered nodes may still be visible to accessibility. Settings order cannot change precedence.
    private static final List<SurfaceProfile> PRIORITY = List.of(TEXT, TTS, PICKER, EDITOR, HOME);
    private static final Map<String, SurfaceProfile> REGISTRY = PRIORITY.stream()
            .collect(Collectors.toUnmodifiableMap(SurfaceProfile::name, profile -> profile));
    private static final Map<SurfaceProfile, List<Selector>> ALTERNATIVES = Map.of(
            TTS, List.of(control("tab", null, "cl_panel_tone_select_outer"),
                    control("marque_tone_clone_name", null, "cl_panel_tone_select_outer"),
                    control("tv_apply_to_all", null, "cl_panel_tone_select_outer")),
            PICKER, List.of(galleryTab("Videos"), galleryTab("Photos"),
                    control("iv_local_multi_media_duration", null, "grid_root")),
            EDITOR, List.of(control("ttvTitle", null, "dockerContainer"),
                    control("ivPlay", null, "playControlContainer")));

    private static final Pattern RISK = withAdditionalRisks(
            "\\b(?:delete|deletion|export|ai uhd|upgrade|unlock|vip|popup|pop up|dialog|floating|float window|"
            + "bottom sheet|web view|webview)\\b|删除|刪除|導出|导出");

    private static final Set<String> EDITOR_SLOTS = Set.of("extraContainer", "exportBottomPanelContainer",
            "panelFragmentContainer", "dialog_export_config_layout", "topBarContainer", "previewerContainer",
            "playControlContainer", "trackContainer", "dockerContainer");

    private static final Map<String, Set<String>> EDITOR_SHELL = Map.of(
            "base_container", Set.of("editParentRoot"),
            "editParentRoot", Set.of("management_container", "videoAgentClickMask", "editStateUiLayout", "videoAgentFloatBallV2"),
            "editStateUiLayout", EDITOR_SLOTS,
            "management_container", Set.of(), "videoAgentClickMask", Set.of(), "extraContainer", Set.of(),
            "exportBottomPanelContainer", Set.of(), "dialog_export_config_layout", Set.of());

    private static final Map<String, Set<String>> HOME_SHELL = Map.of(
            "main_root_slide", Set.of("main_content"),
            "main_content", Set.of("template_container", "layout_user_drawer"),
            "layout_user_drawer", Set.of("fragment_container"),
            "template_container", Set.of());

    private static final Map<String, Set<String>> PICKER_SHELL = Map.of(
            "rootView", Set.of("fl_gallery_container"),
            "fl_gallery_container", Set.of("grid_root"),
            "grid_root", Set.of("gallery_header_view", "gallery_list_pager2", "gallery_bottom_extra_container"));

    private record Chrome(String type, String text, boolean clickable) {
        boolean matches(Node node) {
            return node.className().equals("android." + type) && node.text().equals(text)
                    && node.clickable() == clickable && !node.scrollable();
        }
    }

    private static final Map<String, Chrome> SUBSCRIPTION = Map.of(
            "fl_subscribe_with_text_container", new Chrome("widget.FrameLayout", "", true),
            "ic_subscribe_bg_container", new Chrome("widget.FrameLayout", "", false),
            "ic_subscribe_bg", new Chrome("widget.ImageView", "", false),
            "ic_subscribe", new Chrome("widget.ImageView", "", false),
            "marquee_tv_subscribe", new Chrome("widget.TextView", "Try Standard 7 days for ¥0", false));

    private static final Map<String, Chrome> EXPORT_CONTROLS = Map.of(
            "cl_go_to_export_config", new Chrome("view.ViewGroup", "", true),
            "tv_export_resolution", new Chrome("widget.TextView", "AI UHD", false),
            "tvExport", new Chrome("widget.Button", "Export", true));

    static Map<String, SurfaceProfile> registry() { return REGISTRY; }

    static SurfaceProfile frontPage(String title, List<Node> nodes) throws IOException {
        if (!TITLE.equals(title)) throw unavailable();
        for (SurfaceProfile profile : PRIORITY) {
            PageRule page = profile.pages().get(0);
            if (!page.anchors().stream().allMatch(anchor -> nodes.stream().filter(node -> matches(node, anchor)).count() == 1))
                continue;
            List<Selector> alternatives = ALTERNATIVES.get(profile);
            if (alternatives == null || alternatives.stream().anyMatch(anchor -> nodes.stream().anyMatch(node -> matches(node, anchor)))) return profile;
        }
        throw unavailable();
    }

    static List<Bounds> exclusions(SurfaceProfile profile, List<Node> nodes) throws IOException {
        boolean editor = profile == EDITOR || profile == TEXT || profile == TTS;
        Node base = one(nodes, "base_container");
        checkWindowLayout(base, nodes, editor);
        Node front = editor ? editorLayout(profile, nodes) : galleryLayout(profile, nodes);
        Bounds covered = front == null ? null : SCREEN.clip(front.bounds());
        Set<Bounds> excluded = new LinkedHashSet<>(profile.pages().get(0).exclusions());
        for (Node node : nodes) {
            if (node.editable() && (profile != TEXT || !TEXT_FIELD.matches(node))) throw unavailable();
            Bounds reserved = reservedControl(node, nodes, editor);
            if (reserved == null) {
                if (node.hasRisk(RISK)) throw unavailable();
                continue;
            }
            // Only known background controls may be covered. Suspicious descendants are still checked individually.
            boolean inCoveredBranch = profile == PICKER && node.ancestor(id("main_root_slide")) != null
                    || profile == TTS && node.ancestor(id("dockerContainer")) != null;
            if (reserved.usable() && !(inCoveredBranch && covered != null && covered.contains(reserved)))
                excluded.add(reserved);
        }
        return List.copyOf(excluded);
    }

    private static void checkWindowLayout(Node base, List<Node> nodes, boolean editor) throws IOException {
        // Decor/content wrappers form a single chain. Any sibling outside that chain must be known chrome.
        for (Node ancestor = base; ancestor.parent() != null; ancestor = ancestor.parent()) {
            for (Node sibling : nodes) {
                if (sibling.parent() != ancestor.parent() || sibling == ancestor) continue;
                if (!editor || sibling.parent().parent() != null || !id("status_bar_view").equals(sibling.resourceId())
                        || !new Bounds(0, 0, 720, 99).equals(sibling.bounds()) || !emptyChrome(sibling)
                        || hasChildren(nodes, sibling)) throw unavailable();
            }
        }
        for (Node node : nodes) if (node != nodes.get(0) && node.parent() == null) throw unavailable();
        if (base.ancestor("android:id/content") == null || !SCREEN.equals(base.bounds())) throw unavailable();
    }

    private static Node galleryLayout(SurfaceProfile profile, List<Node> nodes) throws IOException {
        checkSlots(nodes, HOME_SHELL);
        Node base = one(nodes, "base_container");
        for (Node child : nodes) {
            if (child.parent() != base) continue;
            if (id("main_root_slide").equals(child.resourceId())) continue;
            if (profile == PICKER && id("rootView").equals(child.resourceId())) continue;
            if (!child.resourceId().isEmpty() || !child.className().equals("android.widget.FrameLayout")
                    || !emptyChrome(child) || hasChildren(nodes, child)) throw unavailable();
        }
        if (profile == HOME) {
            Node card = one(nodes, "creation_view");
            if (!card.bounds().equals(HOME_CARD)) throw unavailable();
            return null;
        }
        Node picker = one(nodes, "rootView");
        if (picker.parent() != base || !SCREEN.equals(picker.bounds())) throw unavailable();
        checkSlots(nodes, PICKER_SHELL);
        return picker;
    }

    private static Node editorLayout(SurfaceProfile profile, List<Node> nodes) throws IOException {
        checkSlots(nodes, EDITOR_SHELL);
        Node panel = one(nodes, "panelFragmentContainer");
        if (profile == EDITOR) {
            if (hasChildren(nodes, panel)) throw unavailable();
            return null;
        }
        Node content = one(nodes, "panelContainer");
        checkSlots(nodes, Map.of("panelFragmentContainer", Set.of("panelContainer")));
        if (content.parent() != panel) throw unavailable();
        if (profile == TTS) {
            checkSlots(nodes, Map.of("panelContainer", Set.of("cl_panel_tone_select_outer"),
                    "cl_panel_tone_select_outer", Set.of("cl_panel_tone_select")));
            Node tone = one(nodes, "cl_panel_tone_select_outer");
            if (tone.parent() != content || !tone.bounds().contains(TONE_PANEL)) throw unavailable();
            return tone;
        }
        List<Node> children = children(nodes, content);
        if (children.size() != 1) throw unavailable();
        Node textPanel = children.get(0);
        if (!textPanel.resourceId().isEmpty() || !textPanel.className().equals("android.view.ViewGroup")
                || !textPanel.bounds().equals(content.bounds())
                || nodes.stream().noneMatch(node -> TEXT_FIELD.matches(node) && below(node, textPanel))
                || nodes.stream().noneMatch(node -> TEXT_OK.matches(node) && below(node, textPanel))) throw unavailable();
        return null;
    }

    private static Bounds reservedControl(Node node, List<Node> nodes, boolean editor) throws IOException {
        String local = node.localId();
        if (!id(local).equals(node.resourceId()) || !node.contentDesc().isEmpty() || !node.hint().isEmpty()
                || node.editable()) return null;
        Chrome subscriptionControl = SUBSCRIPTION.get(local);
        if (!editor && subscriptionControl != null && subscriptionControl.matches(node)
                && node.ancestor(id("main_activity_header_layout")) != null && HOME_HEADER.contains(node.bounds())) {
            Node subscription = local.equals("fl_subscribe_with_text_container") ? node
                    : node.ancestor(id("fl_subscribe_with_text_container"));
            if (subscription == null || !HOME_HEADER.contains(subscription.bounds())) throw unavailable();
            return subscription.bounds();
        }
        if (!editor) return null;
        Chrome exportControl = EXPORT_CONTROLS.get(local);
        if (exportControl != null && exportControl.matches(node) && node.ancestor(id("topBarContainer")) != null
                && EDITOR_TOP.contains(node.bounds())) return EDITOR_TOP;
        if (local.equals("exportBottomPanelContainer") && node.className().equals("android.widget.FrameLayout")
                || local.equals("dialog_export_config_layout") && node.className().equals("android.view.ViewGroup")) {
            if (node.ancestor(id("editStateUiLayout")) != null && emptyChrome(node) && !hasChildren(nodes, node))
                return EDITOR_TOP;
        }
        if (local.equals("videoAgentFloatBallV2") && node.className().equals("android.view.ViewGroup")
                && node.ancestor(id("editParentRoot")) != null && emptyChrome(node)) return SCREEN.clip(node.bounds());
        if (local.equals("delete") && node.text().isEmpty() && node.className().equals("android.widget.ImageButton")
                && node.ancestor(id("select_frame_layout")) != null && node.ancestor(id("previewerContainer")) != null)
            return SCREEN.clip(node.bounds());
        if (local.equals("ttvTitle") && node.className().equals("android.widget.TextView") && "Delete".equals(node.text())
                && node.ancestor(id("dock_spread_view")) != null && node.ancestor(id("dockerContainer")) != null) {
            Node item = node.clickableTarget();
            if (item == null || !EDITOR_WORKSPACE.contains(item.bounds()) || !item.bounds().contains(node.bounds()))
                throw unavailable();
            return item.bounds();
        }
        if (local.equals("vip_group") && node.className().equals("android.view.ViewGroup") && node.ancestor(id("dockerContainer")) != null && emptyChrome(node)) {
            List<Node> contents = children(nodes, node);
            if (contents.isEmpty() || contents.size() == 1 && id("divider").equals(contents.get(0).resourceId())
                    && emptyChrome(contents.get(0)) && !hasChildren(nodes, contents.get(0))) return new Bounds(0, 0, 0, 0);
        }
        return null;
    }

    private static void checkSlots(List<Node> nodes, Map<String, Set<String>> slots) throws IOException {
        for (Node node : nodes) {
            if (node.parent() == null) continue;
            Set<String> allowed = slots.get(node.parent().localId());
            if (allowed != null && (!allowed.contains(node.localId()) || !id(node.localId()).equals(node.resourceId())))
                throw unavailable();
        }
    }

    private static boolean below(Node node, Node ancestor) {
        for (Node parent = node.parent(); parent != null; parent = parent.parent()) if (parent == ancestor) return true;
        return false;
    }

    private static boolean emptyChrome(Node node) {
        return !node.clickable() && !node.editable() && !node.scrollable()
                && node.text().isEmpty() && node.contentDesc().isEmpty() && node.hint().isEmpty();
    }

    private static List<Node> children(List<Node> nodes, Node parent) {
        return nodes.stream().filter(node -> node.parent() == parent).toList();
    }

    private static boolean hasChildren(List<Node> nodes, Node parent) {
        return nodes.stream().anyMatch(node -> node.parent() == parent);
    }

    private static Node one(List<Node> nodes, String local) throws IOException {
        List<Node> matches = nodes.stream().filter(node -> id(local).equals(node.resourceId())).toList();
        if (matches.size() != 1) throw unavailable();
        return matches.get(0);
    }

    private static boolean matches(Node node, Selector selector) {
        return SCREEN.clip(node.bounds()).usable() && selector.matches(node);
    }

    private static SurfaceProfile profile(String mode, List<Selector> anchors, List<Target> targets, List<Bounds> exclusions) {
        return new SurfaceProfile("capcut_" + mode + "_v20", PACKAGE, 0, VERSION,
                List.of(new PageRule(mode, TITLE, anchors, targets, exclusions)));
    }

    private static Target area(Kind kind, Bounds bounds) { return new Target(kind, null, bounds); }

    private static Selector control(String local, String text, String parent) {
        return new Selector(id(local), text, null, null, null, id(parent), false);
    }

    private static Selector galleryTab(String description) {
        return new Selector(null, null, description, null, null, id("select_header_tabLayout"), false);
    }

    private static String id(String local) { return PACKAGE + ":id/" + local; }

    private CapCutSurfaceProfiles() {}
}
