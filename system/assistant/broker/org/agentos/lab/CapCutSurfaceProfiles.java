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
    private static final Bounds VIDEO_TAB = new Bounds(0, 75, 360, 147);
    private static final Bounds MEDIA_GRID = new Bounds(0, 147, 720, 1141);
    private static final Bounds PICKER_ADD = new Bounds(591, 1206, 696, 1248);
    private static final Bounds EDITOR_WORKSPACE = new Bounds(0, 771, 720, 1280);
    private static final Bounds EDITOR_TOP = new Bounds(0, 0, 720, 140);
    private static final Bounds TONE_PANEL = new Bounds(0, 760, 720, 1280);
    private static final Bounds HOME_HEADER = new Bounds(0, 0, 720, 320);
    private static final String HOME_HEADER_ID = "main_activity_header_layout";
    private static final Target BACK = new Target(Kind.BACK, null, null);

    private static final Selector TEXT_FIELD = new Selector(id("etTextContent"), null, null, null, null,
            id("cl_panel_text"), true);
    private static final Selector TEXT_OK = control("btnOk", null, "cl_panel_text");
    private static final Selector ADD = control("sb_media_select_done", null, "grid_root");
    private static final Selector NEW_VIDEO = control("tv_creation_new", "New video", "creation_view");
    private static final Selector EXPORT = control("tvExport", "Export", "topBarContainer");
    private static final Selector TONE_CONFIRM = control("iv_tone_confirm_in_tab_line", null, "cl_panel_tone_select_outer");

    private static final SurfaceProfile TEXT = profile("text_input",
            List.of(TEXT_FIELD, TEXT_OK),
            List.of(new Target(Kind.TYPE_TEXT, TEXT_FIELD, null),
                    new Target(Kind.TAP, TEXT_FIELD, null), new Target(Kind.TAP, TEXT_OK, null), BACK), List.of(EDITOR_TOP));
    private static final SurfaceProfile TTS = profile("tts_panel", List.of(TONE_CONFIRM),
            List.of(area(Kind.TAP, TONE_PANEL), area(Kind.SWIPE, TONE_PANEL), BACK), List.of(EDITOR_TOP));
    private static final SurfaceProfile PICKER = profile("picker", List.of(ADD),
            List.of(area(Kind.TAP, MEDIA_GRID), area(Kind.SWIPE, MEDIA_GRID), area(Kind.TAP, VIDEO_TAB),
                    new Target(Kind.TAP, ADD, PICKER_ADD, true), BACK), List.of());
    private static final SurfaceProfile EDITOR = profile("editor",
            List.of(control("mPreview", null, "previewerContainer"), EXPORT),
            List.of(area(Kind.TAP, EDITOR_WORKSPACE), area(Kind.SWIPE, EDITOR_WORKSPACE), BACK), List.of(EDITOR_TOP));
    private static final SurfaceProfile HOME = profile("home", List.of(NEW_VIDEO), List.of(), List.of(HOME_HEADER));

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

    private static final String MODAL = "\\b(?:popup|pop up|dialog|modal|sheet|float window|floating window|web view|webview)\\b";
    private static final Pattern CHROME_MODAL = Pattern.compile(MODAL + "|\\b(?:paywall|pay wall|permissions?)\\b");
    private static final Pattern RISK = withAdditionalRisks(CHROME_MODAL.pattern()
            + "|\\b(?:delete|deletion|export|ai uhd|upgrade|unlock|vip)\\b|删除|刪除|導出|导出");
    private static final Set<String> EXPORT_CONTROLS = Set.of("cl_go_to_export_config", "tv_export_resolution", "tvExport");
    private static final Set<String> EXPORT_PANELS = Set.of("exportBottomPanelContainer", "dialog_export_config_layout");

    static Map<String, SurfaceProfile> registry() { return REGISTRY; }

    static SurfaceProfile frontPage(String title, List<Node> nodes) throws IOException {
        if (!TITLE.equals(title)) throw PhoneSubgoalSurface.reject("capcut_title");
        for (SurfaceProfile profile : PRIORITY) {
            List<Long> counts = profile.pages().get(0).anchors().stream()
                    .map(anchor -> nodes.stream().filter(node -> matches(node, anchor)).count()).toList();
            if (counts.contains(0L)) continue;
            if (counts.stream().anyMatch(count -> count > 1)) throw reject("ambiguous_anchor", profile);
            List<Selector> alternatives = ALTERNATIVES.get(profile);
            if (alternatives == null || alternatives.stream().anyMatch(anchor -> nodes.stream().anyMatch(node -> matches(node, anchor)))) return profile;
            throw reject("missing_secondary_anchor", profile);
        }
        throw PhoneSubgoalSurface.reject("capcut_no_anchors");
    }

    static List<Target> targets(SurfaceProfile profile, List<Node> nodes) throws IOException {
        if (profile != HOME) return profile.pages().get(0).targets();
        Node label = nodes.stream().filter(node -> matches(node, NEW_VIDEO)).findFirst().orElseThrow();
        Node card = label.ancestor(id("creation_view"));
        Node creation = card.ancestor(id("fragment_container_creation"));
        if (creation == null || creation.ancestor(id("main_root_slide")) == null || !label.enabled() || !card.enabled()
                || !SCREEN.contains(card.bounds()) || !creation.bounds().contains(card.bounds())
                || !card.bounds().contains(label.bounds())) throw reject("home_card_geometry", profile);
        boolean overlapsHeader = nodes.stream().anyMatch(node -> id(HOME_HEADER_ID).equals(node.resourceId())
                && node.ancestor(id("main_root_slide")) != null && node.bounds().usable()
                && node.bounds().intersects(card.bounds()));
        boolean overlapsProjects = nodes.stream().anyMatch(node -> id("fragment_container_docker").equals(node.resourceId())
                && node.bounds().usable() && card.bounds().bottom() > node.bounds().top());
        if (card.bounds().top() < HOME_HEADER.bottom() || overlapsHeader || overlapsProjects)
            throw reject("home_card_overlap", profile);
        // CapCut exposes the card as non-clickable on some builds even though it handles touch.
        Node clickable = label.clickableTarget();
        if (clickable == card || (clickable != null && below(clickable, card))) {
            if (!clickable.enabled() || !card.bounds().contains(clickable.bounds())
                    || !clickable.bounds().contains(label.bounds())) throw reject("home_card_touch_target", profile);
            return List.of(area(Kind.TAP, clickable.bounds()));
        }
        return List.of(area(Kind.TAP, card.bounds()));
    }

    static List<Bounds> exclusions(SurfaceProfile profile, List<Node> nodes) throws IOException {
        boolean editor = profile == EDITOR || profile == TEXT || profile == TTS;
        Node base = one(nodes, "base_container", profile);
        checkWindowLayout(base, nodes, editor, profile);
        Node cover = editor ? editorLayout(profile, nodes, base) : null;
        if (!editor) checkGalleryLayout(profile, nodes, base);
        Set<Bounds> excluded = new LinkedHashSet<>(profile.pages().get(0).exclusions());
        for (Node node : nodes) {
            if ((node.editable() || node.className().endsWith("EditText")) && (profile != TEXT || !TEXT_FIELD.matches(node)))
                throw reject("unexpected_input", profile, node);
            if (!editor && !node.hasRisk(CHROME_MODAL)) {
                if (inChrome(node, HOME_HEADER_ID, "main_root_slide", HOME_HEADER)) {
                    // The picker has its own Videos tab above the media grid.
                    if (profile == PICKER && id(HOME_HEADER_ID).equals(node.resourceId())) {
                        Bounds overGrid = MEDIA_GRID.clip(node.bounds());
                        if (overGrid.usable()) excluded.add(overGrid);
                    }
                    continue;
                }
                if (inCarousel(node)) continue;
            }
            if (editor && reserveEditorControl(node, nodes, cover, excluded, profile)) continue;
            if (node.hasRisk(RISK)) throw rejectRiskyNode(profile.pages().get(0).mode(), node);
        }
        return List.copyOf(excluded);
    }

    private static void checkWindowLayout(Node base, List<Node> nodes, boolean editor, SurfaceProfile profile) throws IOException {
        // A sibling outside the app content chain can cover the whole scene.
        for (Node ancestor = base; ancestor.parent() != null; ancestor = ancestor.parent()) {
            for (Node sibling : nodes) {
                if (sibling.parent() != ancestor.parent() || sibling == ancestor) continue;
                Bounds bounds = sibling.bounds();
                if (!editor || sibling.parent().parent() != null || !id("status_bar_view").equals(sibling.resourceId())
                        || bounds.left() != EDITOR_TOP.left() || bounds.top() != EDITOR_TOP.top()
                        || bounds.right() != EDITOR_TOP.right() || !EDITOR_TOP.contains(bounds) || !emptyChrome(sibling)
                        || hasChildren(nodes, sibling)) throw reject("window_layout_sibling", profile, sibling);
            }
        }
        for (Node node : nodes) if (node != nodes.get(0) && node.parent() == null)
            throw reject("window_multiple_roots", profile, node);
        if (base.ancestor("android:id/content") == null || !SCREEN.equals(base.bounds()))
            throw reject("app_content_bounds", profile, base);
    }

    private static void checkGalleryLayout(SurfaceProfile profile, List<Node> nodes, Node base) throws IOException {
        Node picker = profile == PICKER ? one(nodes, "rootView", profile) : null;
        for (Node child : nodes) {
            if (child.parent() != base || child == picker || id("main_root_slide").equals(child.resourceId())) continue;
            if (!child.resourceId().isEmpty() || !child.className().equals("android.widget.FrameLayout")
                    || !emptyChrome(child) || hasChildren(nodes, child)) throw reject("gallery_root_sibling", profile, child);
        }
        if (picker != null && (picker.parent() != base || !SCREEN.equals(picker.bounds())
                || !anchorsIn(profile, nodes, picker))) throw reject("picker_layout", profile, picker);
    }

    private static Node editorLayout(SurfaceProfile profile, List<Node> nodes, Node base) throws IOException {
        Node root = one(nodes, "editParentRoot", profile);
        Node state = one(nodes, "editStateUiLayout", profile);
        if (root.parent() != base || !below(state, root)) throw reject("editor_layout", profile, root);
        for (Node node : nodes) {
            if (node.parent() == base && node != root) throw reject("editor_root_sibling", profile, node);
        }
        if (profile == EDITOR) {
            if (!anchorsIn(profile, nodes, state)) throw reject("editor_anchors", profile, state);
            return null;
        }
        Node panel = one(nodes, "panelFragmentContainer", profile);
        Node content = one(nodes, "panelContainer", profile);
        if (!below(panel, state) || !below(content, panel)) throw reject("editor_panel_layout", profile, content);
        if (profile == TEXT) {
            if (!anchorsIn(profile, nodes, content)) throw reject("text_panel_anchors", profile, content);
            return null;
        }
        Node tone = one(nodes, "cl_panel_tone_select_outer", profile);
        if (!below(tone, content) || !tone.bounds().contains(TONE_PANEL) || !anchorsIn(profile, nodes, tone))
            throw reject("tone_panel_layout", profile, tone);
        return tone;
    }

    private static boolean reserveEditorControl(Node node, List<Node> nodes, Node cover, Set<Bounds> excluded,
                                                SurfaceProfile profile) throws IOException {
        String local = node.localId();
        boolean capcutId = id(local).equals(node.resourceId());
        if (capcutId && EXPORT_PANELS.contains(local)) {
            if (node.ancestor(id("editStateUiLayout")) == null || !emptyChrome(node) || hasChildren(nodes, node))
                throw reject("export_panel_open", profile, node);
            return true;
        }
        if (capcutId && EXPORT_CONTROLS.contains(local) && inChrome(node, "topBarContainer", "editStateUiLayout", EDITOR_TOP)
                && !node.hasRisk(CHROME_MODAL)) return true;
        if (capcutId && local.equals("videoAgentFloatBallV2") && node.className().equals("android.view.ViewGroup")
                && node.ancestor(id("editParentRoot")) != null && emptyChrome(node)) {
            Bounds bounds = SCREEN.clip(node.bounds());
            if (bounds.usable()) excluded.add(bounds);
            return true;
        }
        if (capcutId && local.equals("delete") && node.text().isEmpty() && node.className().equals("android.widget.ImageButton")
                && node.ancestor(id("select_frame_layout")) != null && node.ancestor(id("previewerContainer")) != null
                && node.contentDesc().isEmpty() && node.hint().isEmpty()) {
            Bounds bounds = SCREEN.clip(node.bounds());
            if (bounds.usable()) excluded.add(bounds);
            return true;
        }
        Node toolbar = node.ancestor(id("dockerContainer"));
        if (toolbar != null && toolbar.ancestor(id("editStateUiLayout")) != null
                && deleteLabel(node.text()) && deleteLabel(node.contentDesc()) && node.hint().isEmpty()
                && ("Delete".equals(node.text()) || "Delete".equals(node.contentDesc()))
                && !node.hasRisk() && !node.hasStructuralRisk(CHROME_MODAL)) {
            Node item = node.clickableTarget();
            if (item == null || !below(item, toolbar) || !toolbar.bounds().contains(item.bounds())
                    || !EDITOR_WORKSPACE.contains(item.bounds()) || !item.bounds().contains(node.bounds()))
                throw reject("delete_tool_geometry", profile, node);
            if (profile != EDITOR && (cover == null || !cover.bounds().contains(item.bounds()))) excluded.add(item.bounds());
            return true;
        }
        if (capcutId && local.equals("vip_group") && node.className().equals("android.view.ViewGroup") && toolbar != null && emptyChrome(node)) {
            List<Node> contents = nodes.stream().filter(child -> child.parent() == node).toList();
            return contents.isEmpty() || contents.size() == 1 && id("divider").equals(contents.get(0).resourceId())
                    && emptyChrome(contents.get(0)) && !hasChildren(nodes, contents.get(0));
        }
        return false;
    }

    private static boolean deleteLabel(String label) { return label.isEmpty() || "Delete".equals(label); }

    private static boolean inCarousel(Node node) {
        String background = id("fragment_container_background");
        Node container = background.equals(node.resourceId()) ? node : node.ancestor(background);
        return container != null && container.ancestor(id("main_root_slide")) != null;
    }

    private static boolean inChrome(Node node, String local, String pageRoot, Bounds bounds) {
        Node chrome = id(local).equals(node.resourceId()) ? node : node.ancestor(id(local));
        return chrome != null && chrome.ancestor(id(pageRoot)) != null && bounds.contains(chrome.bounds())
                && chrome.bounds().contains(node.bounds());
    }

    private static boolean anchorsIn(SurfaceProfile profile, List<Node> nodes, Node container) {
        return profile.pages().get(0).anchors().stream()
                .allMatch(anchor -> nodes.stream().anyMatch(node -> matches(node, anchor) && below(node, container)));
    }

    private static boolean below(Node node, Node ancestor) {
        for (Node parent = node.parent(); parent != null; parent = parent.parent()) if (parent == ancestor) return true;
        return false;
    }

    private static boolean emptyChrome(Node node) {
        return !node.clickable() && !node.editable() && !node.scrollable()
                && node.text().isEmpty() && node.contentDesc().isEmpty() && node.hint().isEmpty();
    }

    private static boolean hasChildren(List<Node> nodes, Node parent) {
        return nodes.stream().anyMatch(node -> node.parent() == parent);
    }

    private static Node one(List<Node> nodes, String local, SurfaceProfile profile) throws IOException {
        List<Node> matches = nodes.stream().filter(node -> id(local).equals(node.resourceId())).toList();
        if (matches.size() != 1)
            throw PhoneSubgoalSurface.reject("expected_unique_container", profile.pages().get(0).mode(), local);
        return matches.get(0);
    }

    private static IOException reject(String code, SurfaceProfile profile) {
        return reject(code, profile, null);
    }

    private static IOException reject(String code, SurfaceProfile profile, Node node) {
        return PhoneSubgoalSurface.reject(code, profile.pages().get(0).mode(),
                node == null ? "-" : Integer.toString(node.index()));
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
