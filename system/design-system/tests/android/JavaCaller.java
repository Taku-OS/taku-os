// SPDX-License-Identifier: Apache-2.0
import android.content.Context;
import android.view.View;
import android.widget.TextView;
import java.util.Arrays;
import org.agentos.design.TakuBottomSheet;
import org.agentos.design.TakuButton;
import org.agentos.design.TakuButtonHierarchy;
import org.agentos.design.TakuButtonSize;
import org.agentos.design.TakuColor;
import org.agentos.design.TakuColors;
import org.agentos.design.TakuDialog;
import org.agentos.design.TakuFloatingControl;
import org.agentos.design.TakuGlassDrawable;
import org.agentos.design.TakuGlassPreset;
import org.agentos.design.TakuGlassView;
import org.agentos.design.TakuHeader;
import org.agentos.design.TakuIcon;
import org.agentos.design.TakuIconButton;
import org.agentos.design.TakuListGroup;
import org.agentos.design.TakuListRow;
import org.agentos.design.TakuListRowType;
import org.agentos.design.TakuMenuAction;
import org.agentos.design.TakuMenuItem;
import org.agentos.design.TakuOpacity;
import org.agentos.design.TakuPopupMenu;
import org.agentos.design.TakuShownMenu;
import org.agentos.design.TakuRadius;
import org.agentos.design.TakuSearchField;
import org.agentos.design.TakuShape;
import org.agentos.design.TakuShapes;
import org.agentos.design.TakuShadow;
import org.agentos.design.TakuSpace;
import org.agentos.design.TakuStatusIndicator;
import org.agentos.design.TakuStatusTone;
import org.agentos.design.TakuText;
import org.agentos.design.TakuTextField;
import org.agentos.design.TakuTheme;
import org.agentos.design.TakuToast;
import org.agentos.design.TakuToastTone;
import org.agentos.design.TakuToggle;
import org.agentos.design.glass.GlassOptics;
import org.agentos.design.glass.LiquidGlass;
import org.agentos.design.glass.SmoothCorners;
import org.agentos.design.glass.WindowBackdrop;

/** Compile-time proof that Java reaches the whole library without Kotlin-only constructs. */
final class JavaCaller {
    private JavaCaller() {}

    static void tokens(Context context, TextView label) {
        TakuColors colors = TakuTheme.colors(label);
        TakuTheme.text(label, TakuText.LABEL_16, colors.labelsPrimary);
        label.setPadding(TakuTheme.dpInt(context, TakuSpace.STANDARD), 0, TakuTheme.dpInt(context, TakuSpace.STANDARD), 0);
        label.setAlpha(TakuOpacity.PRESSED);
        float corner = TakuTheme.dp(context, TakuRadius.CARDS_AND_MENUS);
        TakuTheme.setAppearance(label, corner > 0 ? TakuTheme.Appearance.DARK : TakuTheme.Appearance.SYSTEM);
        label.setBackgroundColor(TakuColors.LIGHT.backgroundsPrimary);
        label.setElevation(TakuShadow.MD.get(0).y);
    }

    static View settings(Context context) {
        TakuListGroup group = new TakuListGroup(context);
        group.setTitle("Settings");
        TakuListRow voice = new TakuListRow(context);
        voice.setLabel("Voice");
        voice.setValue("Luna");
        group.addRow(voice);
        TakuListRow sync = new TakuListRow(context);
        sync.setType(TakuListRowType.TOGGLE);
        sync.setLabel("Sync");
        sync.setChecked(true);
        sync.toggle.setOnCheckedChangeListener((toggle, checked) -> toggle.setEnabled(checked));
        group.addRow(sync);
        TakuStatusIndicator status = new TakuStatusIndicator(context);
        status.setTone(TakuStatusTone.ACTIVE);
        status.setText("Connected");
        group.addRow(status);
        return group;
    }

    static void controls(Context context, View anchor) {
        TakuButton button = new TakuButton(context);
        button.setText("Continue");
        button.setHierarchy(TakuButtonHierarchy.ATTENTION);
        button.setSize(TakuButtonSize.COMFORTABLE);
        button.setIcon(TakuIcon.ARROW_RIGHT);
        TakuIconButton close = new TakuIconButton(context);
        close.setIcon(TakuIcon.CLOSE);
        TakuFloatingControl mic = new TakuFloatingControl(context);
        mic.setSolid(true);
        TakuToggle toggle = new TakuToggle(context);
        toggle.setChecked(true, false);
        TakuTextField field = new TakuTextField(context);
        field.setLabel("Name");
        field.setSecure(true);
        field.setError("Required");
        TakuSearchField search = new TakuSearchField(context);
        search.editText.setHint("Search plugins");
        TakuMenuItem item = new TakuMenuItem(context);
        item.setIcon(TakuIcon.PANELS);
        item.setText("Panels");
        TakuHeader header = new TakuHeader(context);
        header.setTitle("New side task");
        header.setAction(false, TakuIcon.BURGER, "Menu", v -> { });
        TakuShownMenu menu = TakuPopupMenu.show(anchor, Arrays.asList(
                new TakuMenuAction("Rename", TakuIcon.EDIT, false, () -> { }),
                new TakuMenuAction("Share", TakuIcon.SHARE, false, () -> { }),
                new TakuMenuAction("Delete", TakuIcon.TRASH, true, () -> { })));
        if (menu.isShowing()) menu.dismiss();
        TakuToast.show(anchor, TakuToastTone.SUCCESS, "Connection refreshed");
        TakuDialog dialog = new TakuDialog(context);
        dialog.setContent("Delete chat?", "This cannot be undone.", "Cancel", "Delete", () -> dialog.setBusy(true), true, null, "Deleting...");
        dialog.show();
        TakuBottomSheet sheet = new TakuBottomSheet(context, true);
        sheet.setContent("Add to your message", item, "Cancel");
    }

    static void glass(Context context, View host) {
        TakuColors colors = TakuTheme.colors(host);
        TakuGlassView card = new TakuGlassView(context);
        card.setPreset(TakuGlassPreset.COMPACT_SURFACES);
        card.setSurface(colors.inputsComposerBackground);
        card.setRadiusDp(TakuRadius.MULTILINE_COMPOSER);
        host.setBackground(new TakuGlassDrawable(host, TakuGlassPreset.CLEAR,
                TakuColor.over(colors.overlaysPopupSurface, colors.fillsControlBackground), colors, TakuRadius.FULL));
        host.setBackground(TakuShapes.fill(context, colors.fillsTagBackground, TakuRadius.CARDS_AND_MENUS));
        LiquidGlass own = new LiquidGlass(host);
        own.setOptics(new GlassOptics(4f, 0.96f, 32f, 0.55f, -45f, 0.8f));
        own.setRadius(24f);
        own.setSmoothing(TakuShape.CORNER_SMOOTHING);
        own.setBackdropRoot(card);
        SmoothCorners.Corner corner = SmoothCorners.corner(240f, 168f, 24f, TakuShape.CORNER_SMOOTHING);
        host.setTranslationZ(corner.extent);
        WindowBackdrop.behind(host, TakuGlassPreset.POPUP_MENU.getFrost());
    }
}
