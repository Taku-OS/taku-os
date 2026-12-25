// SPDX-License-Identifier: Apache-2.0
package com.android.phone;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.BroadcastOptions;
import android.app.Dialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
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
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Skin the existing dialer only. TeleService owns all digits, calls and dialogs. Every entry point
 * catches its own failures, Errors included: a broken presentation leaves the native screen and
 * never crashes the phone process.
 */
final class TakuEmergencyStyle {
    private static final String TAG = "TakuEmergency";
    private static final String WIZARD = "org.agentos.setupwizard";
    private static final ComponentName WELCOME = new ComponentName(WIZARD, WIZARD + ".SetupWizardActivity");
    /** Dialer's in-call layer. It accepts this announcement only from the phone UID. */
    private static final ComponentName IN_CALL = new ComponentName(
            "com.android.dialer", "com.android.incallui.TakuSetupEmergencyReceiver");
    private static final String ANNOUNCE = "org.agentos.setupwizard.action.EMERGENCY_CALL_PLACED";
    private static final String EXTRA_DIGITS = "org.agentos.setupwizard.extra.DIGITS";
    private static final int INK = TakuLayerColors.EMERGENCY_INK;
    private static final int SECONDARY = TakuLayerColors.EMERGENCY_SECONDARY;
    private static final int SURFACE = TakuLayerColors.SURFACE;

    private static boolean setupIncomplete(Context context) {
        return Settings.Secure.getInt(context.getContentResolver(), "user_setup_complete", 0) == 0;
    }

    /** The platform-signed Taku wizard started this dialer, and setup hasn't finished. */
    private static boolean setupCaller(Activity host) {
        return WELCOME.equals(host.getCallingActivity()) && host.getIntent().getData() == null
                && "com.android.phone.EmergencyDialer.DIAL".equals(host.getIntent().getAction())
                && host.getPackageManager().checkSignatures("android", WIZARD)
                    == PackageManager.SIGNATURE_MATCH
                && setupIncomplete(host);
    }

    /** Window shapes the restyled keypad is laid out for. Font scale and TalkBack are supported. */
    private static boolean fromSetup(Activity host) {
        Configuration config = host.getResources().getConfiguration();
        return config.orientation == Configuration.ORIENTATION_PORTRAIT
                && config.screenWidthDp >= 300 && config.screenWidthDp < 600
                && !host.isInMultiWindowMode() && setupCaller(host);
    }

    private static void fallback(String what, Throwable failure) {
        // Class names only: no digits, numbers or user data in the log.
        Log.w(TAG, what + "; native UI kept: " + failure.getClass().getSimpleName());
    }

    /**
     * Before setup has finished, emergency information can only belong to a new, empty user, and
     * the Emergency Info app or a contact picker would be a way out of setup. Detach both entries.
     * EmergencyDialer keeps its references, so its touch forwarding still works.
     */
    static void hideInformation(Activity host, View... entries) {
        try {
            if (!setupIncomplete(host)) return;
            for (View entry : entries) {
                if (entry != null && entry.getParent() instanceof ViewGroup) {
                    ((ViewGroup) entry.getParent()).removeView(entry);
                }
            }
        } catch (RuntimeException | Error failure) {
            fallback("Emergency information entry", failure);
        }
    }

    /** Second line of defence for the information entry: TalkBack can activate it directly. */
    static boolean allowsInformation(Activity host) {
        try {
            return !setupIncomplete(host);
        } catch (RuntimeException | Error failure) {
            // Fail closed: the entry is optional and must never lead out of setup.
            fallback("Emergency information check", failure);
            return false;
        }
    }

    /**
     * Tell Dialer's in-call screen that this call came from Taku Setup. Runs after Telecom has
     * accepted the call, so it can't delay or block it. The receiver verifies the phone UID.
     */
    static void announce(Activity host, String number) {
        try {
            if (number == null || !setupCaller(host)) return;
            StringBuilder digits = new StringBuilder();
            for (int i = 0; i < number.length(); i++) {
                char c = number.charAt(i);
                if ((c >= '0' && c <= '9') || c == '*' || c == '#' || c == '+') digits.append(c);
            }
            Intent intent = new Intent(ANNOUNCE).setComponent(IN_CALL)
                    .putExtra(EXTRA_DIGITS, digits.toString())
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND | Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            BroadcastOptions options = BroadcastOptions.makeBasic();
            options.setShareIdentityEnabled(true);
            host.sendBroadcast(intent, null, options.toBundle());
        } catch (RuntimeException | Error failure) {
            fallback("In-call announcement", failure);
        }
    }

    /** Restyle TeleService's own alert ("not an emergency number") once it is shown. */
    static void dialog(Activity host, Dialog dialog) {
        try {
            if (!(dialog instanceof AlertDialog) || !setupCaller(host)) return;
            TakuEmergencyStyle style = new TakuEmergencyStyle(host);
            dialog.setOnShowListener(shown -> {
                try {
                    style.card((AlertDialog) shown);
                } catch (RuntimeException | Error failure) {
                    fallback("Dialog style", failure);
                }
            });
        } catch (RuntimeException | Error failure) {
            fallback("Dialog style", failure);
        }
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
                    } catch (RuntimeException | Error unsupportedLayout) {
                        // Never block emergency access on an optional presentation.
                        fallback("Dial pad style", unsupportedLayout);
                        return true;
                    }
                }
            });
        } catch (RuntimeException | Error unavailable) {
            // During early boot package or resource lookups may not be available.
            fallback("Dial pad style", unavailable);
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

    /** Pixels for a size that follows the font scale (non-linear on Android 14+), capped to fit. */
    private float sp(float value, float max) {
        return Math.min(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value,
                mHost.getResources().getDisplayMetrics()), max);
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
        LinearLayout pad = panel.requireViewById(R.id.dialpad_view);
        // The information entry is detached during setup. If it is still here, stay native.
        if (panel.findViewById(R.id.emergency_info_button) != null
                || !(pad.getParent() instanceof LinearLayout)) return false;
        LinearLayout column = (LinearLayout) pad.getParent();
        LinearLayout grid = pad.requireViewById(R.id.dialpad);
        LinearLayout field = pad.requireViewById(R.id.digits_container);
        TextView digits = field.requireViewById(R.id.digits);
        ImageView delete = field.requireViewById(R.id.deleteButton);
        ImageView call = panel.requireViewById(R.id.floating_action_button);
        ImageView voicemail = grid.requireViewById(R.id.dialpad_key_voicemail);
        FrameLayout callSlot = panel.requireViewById(R.id.floating_action_button_container);
        if (grid.getChildCount() != 5 || keyIds.length != 12 || field.getParent() != pad
                || grid.getParent() != pad || delete.getParent() != field
                || !(panel instanceof FrameLayout) || callSlot.getParent() != panel
                || call.getParent() != callSlot || callSlot.getHeight() < dp(48)) return false;

        // Keep the native bottom spacer for the floating call action.
        int bottom = grid.getChildAt(4).getHeight();
        int fixed = pad.getHeight() - grid.getHeight() + bottom;
        int row = Math.min(dp(84), (column.getHeight() - fixed - dp(132 + 16)) / 4);
        if (row < dp(60) || grid.getWidth() < dp(296) || bottom < call.getHeight()) return false;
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

        // First in the column, so TalkBack and keyboard focus start at Back and the heading.
        column.addView(header, 0, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(132)));

        // Keep the native weighted number view, its auto-sizing and Wi-Fi calling hint.
        topDivider.setBackgroundColor(Color.TRANSPARENT);
        divider.setBackgroundColor(Color.TRANSPARENT);
        field.setBackground(null);
        digits.setDefaultFocusHighlightEnabled(false);
        LinearLayout.LayoutParams entry = (LinearLayout.LayoutParams) field.getLayoutParams();
        entry.setMargins(dp(16), 0, dp(16), 0);
        field.setLayoutParams(entry);
        digits.setTypeface(mDisplay);
        digits.setTextColor(INK);
        digits.setHintTextColor(SECONDARY);
        call.setBackgroundTintList(ColorStateList.valueOf(TakuLayerColors.EMERGENCY_CALL));
        call.setImageTintList(ColorStateList.valueOf(TakuLayerColors.ON_ACTION_PRIMARY));

        // Same 100 x 72 dp caps and 12 dp gutters as the setup PIN pad at full size.
        int side = Math.max(dp(12), (grid.getWidth() - dp(336)) / 2);
        // DialpadView is always LTR. Align Delete with # and center it vertically on Call.
        // Move the original button so TeleService retains both click listeners and enabled state.
        int cell = (grid.getWidth() - 2 * side) / 3;
        int keyWidth = cell - dp(12);
        int keyHeight = Math.min(dp(72), bottom);
        FrameLayout.LayoutParams action = new FrameLayout.LayoutParams(
                keyWidth, keyHeight, Gravity.BOTTOM | Gravity.RIGHT);
        action.rightMargin = side + (cell - keyWidth) / 2;
        action.bottomMargin = ((FrameLayout.LayoutParams) callSlot.getLayoutParams()).bottomMargin
                + (callSlot.getHeight() - keyHeight) / 2;
        delete.setImageResource(R.drawable.taku_emergency_delete);
        delete.setScaleType(ImageView.ScaleType.CENTER);
        delete.setImageTintList(new ColorStateList(new int[][] {
                {-android.R.attr.state_enabled}, {}}, new int[] {TakuLayerColors.EMERGENCY_DISABLED, INK}));
        delete.setBackground(button(Color.TRANSPARENT, 36, 0));
        delete.setPaddingRelative(0, 0, 0, 0);
        field.removeView(delete);
        panel.addView(delete, action);

        grid.setPadding(side, 0, side, 0);
        grid.getLayoutParams().height = 4 * row + bottom;
        grid.requestLayout();
        voicemail.setImageTintList(ColorStateList.valueOf(SECONDARY));
        // Large fonts grow the key labels up to what a row holds. The spoken digits and letters
        // stay DialpadView's own content descriptions, so TalkBack reads the keys as before.
        float number = sp(26, row * 0.4f);
        float letters = sp(12, row * 0.17f);
        for (int i = 0; i < keyIds.length; i++) {
            View key = grid.requireViewById(keyIds[i]);
            key.setBackground(button(SURFACE, 36, 6));
            TextView digit = numbers[i];
            digit.setTypeface(mDisplay);
            digit.setTextColor(INK);
            digit.setTextSize(TypedValue.COMPLEX_UNIT_PX, number);
            TextView hint = key.findViewById(R.id.dialpad_key_letters);
            if (hint != null) {
                hint.setTypeface(mMedium);
                hint.setTextColor(SECONDARY);
                hint.setTextSize(TypedValue.COMPLEX_UNIT_PX, letters);
            }
            if (keyIds[i] == R.id.star || keyIds[i] == R.id.pound) {
                ((LinearLayout.LayoutParams) digit.getLayoutParams()).bottomMargin = 0;
                digit.setAlpha(1f);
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

    /** The Taku dialog card (01.4 Figma): centered title, body, black primary and grey other pills. */
    private void card(AlertDialog dialog) {
        Window window = dialog.getWindow();
        TextView message = dialog.findViewById(android.R.id.message);
        int titleId = mHost.getResources().getIdentifier("alertTitle", "id", "android");
        TextView title = titleId == 0 ? null : dialog.findViewById(titleId);
        java.util.ArrayList<Button> shown = new java.util.ArrayList<>();
        for (int which : new int[] {DialogInterface.BUTTON_POSITIVE, DialogInterface.BUTTON_NEGATIVE,
                DialogInterface.BUTTON_NEUTRAL}) {
            Button button = dialog.getButton(which);
            if (button != null && button.getVisibility() == View.VISIBLE) shown.add(button);
        }
        // Validate everything first: a half-styled dark dialog would be unreadable.
        if (window == null || message == null || shown.isEmpty()) return;
        for (Button button : shown) {
            if (!(button.getLayoutParams() instanceof LinearLayout.LayoutParams)) return;
        }
        window.setBackgroundDrawable(new InsetDrawable(round(TakuLayerColors.SURFACE, 28), dp(16)));
        if (title != null) {
            title.setGravity(Gravity.CENTER_HORIZONTAL);
            label(title, mMedium, INK, 18);
        }
        label(message, mRegular, TakuLayerColors.LABEL_SECONDARY, 16);
        for (Button button : shown) {
            boolean primary = button == dialog.getButton(DialogInterface.BUTTON_POSITIVE);
            button.setAllCaps(false);
            button.setMinHeight(dp(48));
            button.setStateListAnimator(null);
            button.setBackground(new RippleDrawable(ColorStateList.valueOf(TakuLayerColors.EMERGENCY_RIPPLE),
                    round(primary ? TakuLayerColors.ACTION_PRIMARY : TakuLayerColors.CONTROL, 24), null));
            label(button, mMedium, primary ? TakuLayerColors.ON_ACTION_PRIMARY : INK, 16);
        }
        // A single action is a full-width pill. Several keep the native bar, which may stack them.
        if (shown.size() == 1) {
            LinearLayout.LayoutParams wide = (LinearLayout.LayoutParams) shown.get(0).getLayoutParams();
            wide.width = ViewGroup.LayoutParams.MATCH_PARENT;
            shown.get(0).setLayoutParams(wide);
        }
    }
}
