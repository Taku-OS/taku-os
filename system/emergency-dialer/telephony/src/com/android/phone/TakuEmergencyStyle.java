// SPDX-License-Identifier: Apache-2.0
package com.android.phone;

import android.app.Activity;
import android.content.ComponentName;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowInsetsController;
import android.view.accessibility.AccessibilityManager;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Skin the existing dialer only. TeleService owns all digits, calls and emergency information. */
final class TakuEmergencyStyle {
    private static final String WIZARD = "org.agentos.setupwizard";
    private static final ComponentName WELCOME = new ComponentName(WIZARD, WIZARD + ".SetupWizardActivity");
    private static final int INK = TakuLayerColors.EMERGENCY_INK;
    private static final int SECONDARY = TakuLayerColors.EMERGENCY_SECONDARY;
    private static final int SURFACE = TakuLayerColors.SURFACE;

    private static boolean fromSetup(Activity host) {
        if (!WELCOME.equals(host.getCallingActivity()) || host.getIntent().getData() != null
                || !"com.android.phone.EmergencyDialer.DIAL".equals(host.getIntent().getAction())) {
            return false;
        }
        Configuration config = host.getResources().getConfiguration();
        return config.orientation == Configuration.ORIENTATION_PORTRAIT
                && config.screenWidthDp >= 340 && config.screenWidthDp < 600
                && config.fontScale <= 1.2f && !host.isInMultiWindowMode()
                && !host.getSystemService(AccessibilityManager.class).isTouchExplorationEnabled()
                && host.getPackageManager().checkSignatures("android", WIZARD)
                    == PackageManager.SIGNATURE_MATCH
                && Settings.Secure.getInt(host.getContentResolver(),
                    "user_setup_complete", 0) == 0;
    }

    static void apply(Activity host, int[] keyIds) {
        try {
            if (!fromSetup(host)) return;
            ViewGroup panel = host.requireViewById(R.id.emergency_dialer);
            TakuEmergencyStyle style = new TakuEmergencyStyle(host);
            // Use the real available height after TeleService has handled system bars and the IME.
            panel.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                @Override public boolean onPreDraw() {
                    panel.getViewTreeObserver().removeOnPreDrawListener(this);
                    try {
                        return !style.decorate(panel, keyIds);
                    } catch (RuntimeException unsupportedLayout) {
                        // Never block emergency access on an optional presentation.
                        return true;
                    }
                }
            });
        } catch (RuntimeException unavailable) {
            // During early boot package or resource lookups may not be available.
        }
    }

    private final Activity mHost;
    private final float mDensity;
    private final Typeface mDisplay;
    private final Typeface mRegular;
    private final Typeface mMedium;

    private TakuEmergencyStyle(Activity host) {
        mHost = host;
        mDensity = host.getResources().getDisplayMetrics().density;
        mDisplay = host.getResources().getFont(R.font.taku_emergency_space);
        mRegular = host.getResources().getFont(R.font.taku_emergency_regular);
        mMedium = host.getResources().getFont(R.font.taku_emergency_medium);
    }

    private int dp(int value) {
        return Math.round(value * mDensity);
    }

    private GradientDrawable round(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(radius));
        shape.setColor(color);
        return shape;
    }

    private Drawable button(int color, int radius, int inset) {
        Drawable face = new InsetDrawable(round(color, radius), dp(inset));
        return new RippleDrawable(ColorStateList.valueOf(TakuLayerColors.EMERGENCY_RIPPLE), face, null);
    }

    private static void label(TextView text, Typeface face, int ink, int sp) {
        text.setTypeface(face);
        text.setTextColor(ink);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
    }

    private boolean decorate(ViewGroup panel, int[] keyIds) {
        View info = panel.requireViewById(R.id.emergency_info_button);
        LinearLayout column = (LinearLayout) info.getParent();
        LinearLayout pad = panel.requireViewById(R.id.dialpad_view);
        LinearLayout grid = pad.requireViewById(R.id.dialpad);
        View field = pad.requireViewById(R.id.digits_container);
        TextView digits = field.requireViewById(R.id.digits);
        ImageView delete = field.requireViewById(R.id.deleteButton);
        ImageView call = panel.requireViewById(R.id.floating_action_button);
        View normal = info.requireViewById(R.id.emergency_info_view);
        View confirm = info.requireViewById(R.id.emergency_info_confirm_view);
        TextView name = normal.requireViewById(R.id.emergency_info_name);
        TextView hint = normal.requireViewById(R.id.emergency_info_hint);
        TextView again = confirm.requireViewById(R.id.confirmed_emergency_info);
        ImageView voicemail = grid.requireViewById(R.id.dialpad_key_voicemail);
        if (grid.getChildCount() != 5 || keyIds.length != 12 || field.getParent() != pad
                || grid.getParent() != pad || pad.getParent() != column) return false;

        // Keep the native bottom spacer for the floating call action. Reserve the card's space
        // even when the emergency information provider hasn't become visible yet.
        int bottom = grid.getChildAt(4).getHeight();
        int fixed = pad.getHeight() - grid.getHeight() + bottom;
        int row = Math.min(dp(84), (column.getHeight() - fixed - dp(256)) / 4);
        if (row < dp(64) || grid.getWidth() < dp(340) || bottom < call.getHeight()) return false;
        View topDivider = pad.requireViewById(R.id.dialpad_digits_top_separator);
        View divider = pad.getChildAt(pad.indexOfChild(field) + 1);
        if (divider == null || divider.getClass() != View.class) return false;
        TextView[] numbers = new TextView[keyIds.length];
        for (int i = 0; i < keyIds.length; i++) {
            View key = grid.requireViewById(keyIds[i]);
            numbers[i] = key.requireViewById(R.id.dialpad_key_number);
        }

        View content = mHost.requireViewById(android.R.id.content);
        Drawable sky = mHost.getDrawable(R.drawable.taku_emergency_sky);
        View header = header();
        content.setForceDarkAllowed(false);
        content.setBackground(new LayerDrawable(new Drawable[] {sky, new ColorDrawable(TakuLayerColors.MIST)}));
        WindowInsetsController controller = mHost.getWindow().getInsetsController();
        if (controller != null) {
            int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            controller.setSystemBarsAppearance(light, light);
        }

        column.addView(header, 0, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(132)));
        LinearLayout.LayoutParams card = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(80));
        card.setMargins(dp(16), dp(24), dp(16), 0);
        info.setLayoutParams(card);
        normal.setBackground(button(SURFACE, 24, 0));
        confirm.setBackground(button(TakuLayerColors.EMERGENCY_CONFIRM, 24, 0));
        label(name, mMedium, INK, 18);
        label(hint, mRegular, SECONDARY, 14);
        label(again, mMedium, INK, 16);

        // Only the two separator backgrounds change. Leave the native resizing and WFC hint intact.
        topDivider.setBackgroundColor(Color.TRANSPARENT);
        divider.setBackgroundColor(Color.TRANSPARENT);
        field.setBackground(round(SURFACE, 24));
        LinearLayout.LayoutParams entry = (LinearLayout.LayoutParams) field.getLayoutParams();
        entry.setMargins(dp(16), 0, dp(16), 0);
        field.setLayoutParams(entry);
        digits.setTypeface(mDisplay);
        digits.setTextColor(INK);
        digits.setHintTextColor(SECONDARY);
        delete.setImageTintList(new ColorStateList(new int[][] {
                {-android.R.attr.state_enabled}, {}}, new int[] {TakuLayerColors.EMERGENCY_DISABLED, INK}));
        call.setBackgroundTintList(ColorStateList.valueOf(TakuLayerColors.EMERGENCY_CALL));
        call.setImageTintList(ColorStateList.valueOf(TakuLayerColors.ON_ACTION_PRIMARY));

        // Same 100 x 72 dp caps and 12 dp gutters as the setup PIN pad at full size.
        int side = Math.max(dp(18), (grid.getWidth() - dp(336)) / 2);
        grid.setPadding(side, 0, side, 0);
        grid.getLayoutParams().height = 4 * row + bottom;
        grid.requestLayout();
        voicemail.setImageTintList(ColorStateList.valueOf(SECONDARY));
        for (int i = 0; i < keyIds.length; i++) {
            View key = grid.requireViewById(keyIds[i]);
            key.setBackground(button(SURFACE, 36, 6));
            TextView number = numbers[i];
            label(number, mDisplay, INK, 26);
            TextView letters = key.findViewById(R.id.dialpad_key_letters);
            if (letters != null) label(letters, mMedium, SECONDARY, 12);
            if (keyIds[i] == R.id.star || keyIds[i] == R.id.pound) {
                ((LinearLayout.LayoutParams) number.getLayoutParams()).bottomMargin = 0;
                number.setAlpha(1f);
            }
        }
        return true;
    }

    @SuppressWarnings("deprecation") // Delegate to EmergencyDialer's own back handling.
    private View header() {
        LinearLayout header = new LinearLayout(mHost);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(14), dp(16), dp(14), 0);
        ImageButton back = new ImageButton(mHost, null, 0);
        back.setImageResource(R.drawable.taku_emergency_back);
        back.getDrawable().setAutoMirrored(true);
        back.setImageTintList(ColorStateList.valueOf(INK));
        back.setBackground(button(SURFACE, 24, 2));
        back.setContentDescription(mHost.getText(R.string.description_dialpad_back));
        back.setOnClickListener(v -> mHost.onBackPressed());
        header.addView(back, dp(48), dp(48));
        TextView title = new TextView(mHost);
        title.setText(R.string.sim_label_emergency_calls);
        title.setAccessibilityHeading(true);
        title.setIncludeFontPadding(false);
        title.setMaxLines(1);
        title.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        title.setPadding(dp(10), 0, dp(10), 0);
        title.setLetterSpacing(-0.04f);
        label(title, mDisplay, INK, 32);
        title.setAutoSizeTextTypeUniformWithConfiguration(18, 32, 1, TypedValue.COMPLEX_UNIT_SP);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        params.topMargin = dp(24);
        header.addView(title, params);
        return header;
    }
}
