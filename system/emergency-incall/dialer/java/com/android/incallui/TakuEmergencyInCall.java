// SPDX-License-Identifier: Apache-2.0
package com.android.incallui;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.DialogInterface;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.SystemClock;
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
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.android.dialer.R;
import com.android.incallui.call.CallList;
import com.android.incallui.call.DialerCall;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Setup-only presentation of Dialer's in-call screen for the emergency call Taku Setup placed.
 * Colors, fonts and backgrounds only: layout, sizes, controls, audio, focus order and spoken
 * labels stay Dialer's. Any failure undoes the presentation and leaves the native screen. Errors
 * are caught as well (e.g. no memory to decode the sky): the call screen must never crash.
 */
public final class TakuEmergencyInCall {
    private static final String TAG = "TakuEmergencyInCall";
    private static final int INK = TakuLayerColors.EMERGENCY_INK;
    private static final int SECONDARY = TakuLayerColors.EMERGENCY_SECONDARY;
    private static final int[] BUTTONS = {
        R.id.incall_first_button, R.id.incall_second_button, R.id.incall_third_button,
        R.id.incall_fourth_button, R.id.incall_fifth_button, R.id.incall_sixth_button,
    };
    private static final int[] KEYS = {
        R.id.one, R.id.two, R.id.three, R.id.four, R.id.five, R.id.six,
        R.id.seven, R.id.eight, R.id.nine, R.id.star, R.id.zero, R.id.pound,
    };
    private static final int[] SECONDARY_TEXT = {
        R.id.contactgrid_status_text, R.id.contactgrid_bottom_text, R.id.contactgrid_forwardNumber,
        R.id.contactgrid_device_number_text,
    };
    private static final int[] SECONDARY_ICONS = {
        R.id.contactgrid_connection_icon, R.id.contactgrid_workIcon, R.id.contactgrid_hdIcon,
        R.id.contactgrid_forwardIcon, R.id.contactgrid_spamIcon,
    };

    private static final TakuSetupCallMatch MATCH = new TakuSetupCallMatch();
    private static final ArrayList<WeakReference<Painter>> PAINTERS = new ArrayList<>();

    private TakuEmergencyInCall() {}

    private static void fallback(String what, Throwable failure) {
        // Class names only: no numbers or call details in the log.
        Log.w(TAG, what + "; native UI kept: " + failure.getClass().getSimpleName());
    }

    /** From {@link TakuSetupEmergencyReceiver} after it verified the phone UID. */
    static void announced(String digits) {
        MATCH.announce(digits, SystemClock.elapsedRealtime());
        // The in-call screen may already be showing: draw again so it can match now.
        for (Iterator<WeakReference<Painter>> it = PAINTERS.iterator(); it.hasNext(); ) {
            Painter painter = it.next().get();
            if (painter == null) it.remove();
            else painter.wake();
        }
    }

    /** InCallActivity.onCreate, after setContentView. */
    public static void attach(Activity activity) {
        try {
            Painter painter = new Painter(activity);
            activity.getWindow().getDecorView().getViewTreeObserver().addOnPreDrawListener(painter);
            PAINTERS.removeIf(reference -> reference.get() == null);
            PAINTERS.add(new WeakReference<>(painter));
        } catch (RuntimeException | Error failure) {
            fallback("In-call style", failure);
        }
    }

    /** Disconnect dialogs ("Call not sent", no service...) of a restyled screen. */
    public static void dialog(Activity activity, Dialog dialog) {
        try {
            if (!(dialog instanceof AlertDialog)) return;
            for (WeakReference<Painter> reference : PAINTERS) {
                Painter painter = reference.get();
                if (painter != null && painter.mActive && painter.mActivity.get() == activity) {
                    Style style = painter.style(activity);
                    dialog.setOnShowListener(shown -> {
                        try {
                            style.card((AlertDialog) shown);
                        } catch (RuntimeException | Error failure) {
                            fallback("Dialog style", failure);
                        }
                    });
                    return;
                }
            }
        } catch (RuntimeException | Error failure) {
            fallback("Dialog style", failure);
        }
    }

    private static final class Painter implements ViewTreeObserver.OnPreDrawListener {
        final WeakReference<Activity> mActivity;
        private final View mDecor;
        private Style mStyle;
        boolean mActive;
        private boolean mLightBars;

        Painter(Activity activity) {
            mActivity = new WeakReference<>(activity);
            mDecor = activity.getWindow().getDecorView();
        }

        void wake() {
            if (!mActive) mDecor.invalidate();
        }

        Style style(Activity activity) {
            if (mStyle == null) mStyle = new Style(activity);
            return mStyle;
        }

        @Override
        public boolean onPreDraw() {
            Activity activity = mActivity.get();
            if (activity == null) return true;
            try {
                if (!mActive) {
                    // Ordinary calls stop here: nothing was announced in this process.
                    if (!MATCH.pending()) return true;
                    DialerCall call = CallList.getInstance().getFirstCall();
                    if (call == null || !MATCH.matches(call.getId(), call.isEmergencyCall(), call.getNumber(),
                            SystemClock.elapsedRealtime(), () -> Settings.Secure.getInt(
                                activity.getContentResolver(), "user_setup_complete", 0) == 0)) {
                        return true;
                    }
                    // Stays on for this screen, so a second call never sees a half-restored one.
                    mActive = true;
                }
                paint(activity);
            } catch (RuntimeException | Error failure) {
                fallback("In-call style", failure);
                stop();
            }
            return true;
        }

        /** Back to Dialer's own look: its dark gradient and white text are still underneath. */
        private void stop() {
            mActive = false;
            try {
                mDecor.getViewTreeObserver().removeOnPreDrawListener(this);
                lightBars(false);
            } catch (RuntimeException | Error ignored) {
                // Nothing else to undo.
            }
            if (mStyle != null) mStyle.restore();
        }

        private void lightBars(boolean light) {
            Activity activity = mActivity.get();
            if (light == mLightBars || activity == null) return;
            WindowInsetsController controller = activity.getWindow().getInsetsController();
            if (controller == null) return;
            int bars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            controller.setSystemBarsAppearance(light ? bars : 0, bars);
            mLightBars = light;
        }

        private void paint(Activity activity) {
            View container = activity.findViewById(R.id.incall_ui_container);
            // Answer, video and RTT screens are other fragments: they keep Dialer's look.
            if (container == null || !(container.getParent() instanceof ViewGroup)
                    || !container.isShown()) {
                lightBars(false);
                return;
            }
            Style style = style(activity);
            View root = (View) container.getParent();
            // Light background and dark text go together, in one pass, before the next frame.
            style.background(root, style.mBackground);
            lightBars(true);
            style.text(root.findViewById(R.id.contactgrid_contact_name), style.mDisplay, style.mInk);
            style.text(root.findViewById(R.id.contactgrid_bottom_timer), style.mMedium, style.mInk);
            for (int id : SECONDARY_TEXT) style.text(root.findViewById(id), style.mRegular, style.mSecondary);
            for (int id : SECONDARY_ICONS) style.tint(root.findViewById(id), style.mSecondary);
            for (int id : BUTTONS) style.button(root.findViewById(id));
            View end = root.findViewById(R.id.incall_end_call);
            if (end instanceof ImageView) {
                style.fill(end, style.mEnd);
                style.tint(end, style.mOnEnd);
            }
            View pad = root.findViewById(R.id.dialpad_view);
            if (pad != null) style.dialpad(pad);
        }
    }

    /** Shared drawables and colors, made once per screen, with an undo log of every change. */
    private static final class Style {
        private final float mDensity;
        final Typeface mDisplay;
        final Typeface mRegular;
        final Typeface mMedium;
        final Drawable mBackground;
        private final Drawable mPadSurface;
        final ColorStateList mInk = ColorStateList.valueOf(INK);
        final ColorStateList mSecondary = ColorStateList.valueOf(SECONDARY);
        private final ColorStateList mButtonFill = checkable(TakuLayerColors.ACTION_PRIMARY, TakuLayerColors.SURFACE);
        private final ColorStateList mButtonIcon = checkable(TakuLayerColors.ON_ACTION_PRIMARY, INK);
        final ColorStateList mEnd = ColorStateList.valueOf(TakuLayerColors.DESTRUCTIVE);
        final ColorStateList mOnEnd = ColorStateList.valueOf(TakuLayerColors.ON_DESTRUCTIVE);
        private final Set<View> mDone = Collections.newSetFromMap(new WeakHashMap<>());
        /** How to put back what Dialer had, newest first. Only touched views are recorded. */
        private final ArrayList<Runnable> mUndo = new ArrayList<>();

        Style(Activity activity) {
            mDensity = activity.getResources().getDisplayMetrics().density;
            mDisplay = activity.getResources().getFont(R.font.taku_incall_space);
            mRegular = activity.getResources().getFont(R.font.taku_incall_regular);
            mMedium = activity.getResources().getFont(R.font.taku_incall_medium);
            mBackground = new LayerDrawable(new Drawable[] {
                activity.getDrawable(R.drawable.taku_incall_sky), new ColorDrawable(TakuLayerColors.MIST)});
            mPadSurface = new ColorDrawable(TakuLayerColors.SURFACE);
        }

        private static ColorStateList checkable(int checked, int normal) {
            return new ColorStateList(new int[][] {{android.R.attr.state_checked}, {}},
                    new int[] {checked, normal});
        }

        private int dp(int value) {
            return Math.round(value * mDensity);
        }

        void restore() {
            for (int i = mUndo.size() - 1; i >= 0; i--) {
                try {
                    mUndo.get(i).run();
                } catch (RuntimeException | Error ignored) {
                    // Keep restoring the rest.
                }
            }
            mUndo.clear();
            mDone.clear();
        }

        void background(View view, Drawable background) {
            if (view.getBackground() == background) return;
            Drawable old = view.getBackground();
            mUndo.add(() -> view.setBackground(old));
            view.setBackground(background);
        }

        /** Fonts and text colors once per view: Dialer never sets them again. */
        void text(View view, Typeface face, ColorStateList color) {
            if (!(view instanceof TextView) || !mDone.add(view)) return;
            TextView text = (TextView) view;
            Typeface oldFace = text.getTypeface();
            ColorStateList oldColor = text.getTextColors();
            mUndo.add(() -> {
                text.setTypeface(oldFace);
                text.setTextColor(oldColor);
            });
            text.setTypeface(face);
            text.setTextColor(color);
        }

        void tint(View view, ColorStateList color) {
            // Tints survive Dialer swapping the drawables (e.g. the audio route indicator).
            if (!(view instanceof ImageView) || ((ImageView) view).getImageTintList() == color) return;
            ImageView image = (ImageView) view;
            ColorStateList old = image.getImageTintList();
            mUndo.add(() -> image.setImageTintList(old));
            image.setImageTintList(color);
        }

        void fill(View view, ColorStateList color) {
            if (view.getBackgroundTintList() == color) return;
            ColorStateList old = view.getBackgroundTintList();
            mUndo.add(() -> view.setBackgroundTintList(old));
            view.setBackgroundTintList(color);
        }

        /** Mute, speaker, keypad, hold...: a CheckableLabeledButton is an icon over a label. */
        void button(View view) {
            if (!(view instanceof ViewGroup)) return;
            ViewGroup button = (ViewGroup) view;
            if (button.getChildCount() != 2 || !(button.getChildAt(0) instanceof ImageView)
                    || !(button.getChildAt(1) instanceof TextView)) return;
            ImageView icon = (ImageView) button.getChildAt(0);
            fill(icon, mButtonFill);
            tint(icon, mButtonIcon);
            text(button.getChildAt(1), mMedium, mInk);
        }

        void dialpad(View pad) {
            background(pad, mPadSurface);
            text(pad.findViewById(R.id.digits), mDisplay, mInk);
            tint(pad.findViewById(R.id.deleteButton), mInk);
            for (int id : KEYS) {
                View key = pad.findViewById(id);
                if (key == null) continue;
                text(key.findViewById(R.id.dialpad_key_number), mDisplay, mInk);
                text(key.findViewById(R.id.dialpad_key_letters), mMedium, mSecondary);
                text(key.findViewById(R.id.dialpad_key_secondary_letters), mMedium, mSecondary);
                tint(key.findViewById(R.id.dialpad_key_voicemail), mSecondary);
            }
        }

        private GradientDrawable round(int color, int radius) {
            GradientDrawable shape = new GradientDrawable();
            shape.setCornerRadius(dp(radius));
            shape.setColor(color);
            return shape;
        }

        private void label(TextView text, Typeface face, int ink, int sp) {
            text.setTypeface(face);
            text.setTextColor(ink);
            text.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        }

        /** Same Taku dialog card as the setup emergency dialer. */
        void card(AlertDialog dialog) {
            Window window = dialog.getWindow();
            TextView message = dialog.findViewById(android.R.id.message);
            int titleId = dialog.getContext().getResources().getIdentifier("alertTitle", "id", "android");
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
}
