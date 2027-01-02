// SPDX-License-Identifier: Apache-2.0
import android.content.Context;
import android.view.View;
import android.widget.TextView;
import java.util.Arrays;
import java.util.Collections;
import org.agentos.design.TakuAvatar;
import org.agentos.design.TakuAvatarSize;
import org.agentos.design.TakuBottomSheet;
import org.agentos.design.TakuButton;
import org.agentos.design.TakuButtonHierarchy;
import org.agentos.design.TakuButtonSize;
import org.agentos.design.TakuCheckBox;
import org.agentos.design.TakuColor;
import org.agentos.design.TakuColors;
import org.agentos.design.TakuContentCard;
import org.agentos.design.TakuDialog;
import org.agentos.design.TakuDrawer;
import org.agentos.design.TakuDrawerItem;
import org.agentos.design.TakuEmptyState;
import org.agentos.design.TakuFilter;
import org.agentos.design.TakuFilterBar;
import org.agentos.design.TakuFilterChip;
import org.agentos.design.TakuFloatingControl;
import org.agentos.design.TakuFloatingSize;
import org.agentos.design.TakuFloatingStyle;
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
import org.agentos.design.TakuRadioButton;
import org.agentos.design.TakuRadius;
import org.agentos.design.TakuSearchField;
import org.agentos.design.TakuSegmentedControl;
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
import org.agentos.design.TakuToastAction;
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

    static void variants(Context context, View anchor) {
        TakuHeader header = new TakuHeader(context);
        header.setSecondaryAction(TakuIcon.SEARCH, "Search", v -> { });
        header.trailingSecondary.setEnabled(true);
        header.setActionBadge(true, true);
        header.setSecondaryActionBadge(false);
        TakuFloatingControl add = new TakuFloatingControl(context);
        add.setStyle(TakuFloatingStyle.PRIMARY);
        add.setSize(TakuFloatingSize.LARGE);
        TakuTextField note = new TakuTextField(context);
        note.setMultiline(true);
        TakuToastAction undo = new TakuToastAction("Undo", () -> note.editText.setText(null));
        TakuToast.show(anchor, TakuToastTone.SUCCESS, "Moved to Places", undo);
        TakuToast.show(anchor, TakuToastTone.SUCCESS, "Moved to Places", undo, 8000);
        TakuDialog dialog = new TakuDialog(context);
        dialog.setCustomContent("Edit collection", note, "Cancel", "Save", dialog::dismiss);
        dialog.setCustomContent("Edit collection", note, "Cancel", "Save", () -> dialog.setBusy(true), false, "Saving...");
    }

    static View library(Context context) {
        TakuSegmentedControl views = new TakuSegmentedControl(context);
        views.setSegments(Arrays.asList("Timeline", "Collections"));
        views.setOnSelectListener((control, index) -> control.select(index));
        TakuFilterBar filters = new TakuFilterBar(context);
        filters.setMultiple(true);
        filters.setFilters(Arrays.asList(new TakuFilter("All"), new TakuFilter("Notes", TakuIcon.NOTE)), Collections.singleton(0));
        filters.setOnFilterChangeListener((bar, selected) -> bar.setEnabled(!selected.isEmpty()));
        TakuFilterChip chip = new TakuFilterChip(context);
        chip.setOnCheckedChangeListener((changed, checked) -> changed.setEnabled(checked));
        TakuCheckBox pick = new TakuCheckBox(context);
        pick.setOnCheckedChangeListener((mark, checked) -> mark.setEnabled(checked));
        TakuRadioButton only = new TakuRadioButton(context);
        only.setChecked(true, false);
        TakuAvatar person = new TakuAvatar(context);
        person.setSize(TakuAvatarSize.LARGE);
        person.setName("Alex");
        TakuContentCard card = new TakuContentCard(context);
        for (View child : new View[] {views, filters, chip, pick, only, person}) card.addView(child);
        TakuEmptyState empty = new TakuEmptyState(context);
        empty.setIcon(TakuIcon.FOLDER);
        empty.setTitle("Nothing here yet");
        empty.setMessage("Saves land here.");
        empty.setAction("Write a note", v -> { });
        card.addView(empty);
        return card;
    }

    static void drawer(Context context) {
        TakuDrawer drawer = new TakuDrawer(context);
        drawer.setTitle("Memory");
        drawer.setItems(Arrays.asList(
                new TakuDrawerItem("Timeline", TakuIcon.CLOCK, () -> { }),
                new TakuDrawerItem("Settings", TakuIcon.SETTINGS, true, () -> { })), 0);
        drawer.setFooter("Stored only on this phone");
        drawer.closeButton.setContentDescription("Close menu");
        drawer.show();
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
