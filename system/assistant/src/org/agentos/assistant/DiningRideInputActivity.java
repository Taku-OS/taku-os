package org.agentos.assistant;

import android.app.Activity;
import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup.LayoutParams;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.agentos.design.TakuButton;
import org.agentos.design.TakuButtonHierarchy;
import org.agentos.design.TakuButtonSize;
import org.agentos.design.TakuColors;
import org.agentos.design.TakuIcon;
import org.agentos.design.TakuIconButton;
import org.agentos.design.TakuIcons;
import org.agentos.design.TakuRadius;
import org.agentos.design.TakuShapes;
import org.agentos.design.TakuSize;
import org.agentos.design.TakuSpace;
import org.agentos.design.TakuText;
import org.agentos.design.TakuTextField;
import org.agentos.design.TakuTheme;
import org.json.JSONObject;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Set;

/** Actual local input: no model turn or SDK question exists while the user fills this screen. */
public final class DiningRideInputActivity extends Activity {
    private static volatile DiningRideInputActivity visibleForm;
    private static final DateTimeFormatter LOCAL_ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm");
    private final Handler main = new Handler(Looper.getMainLooper());
    private String watchId, key;
    private ZoneId restaurantZone;
    private TakuTextField pickupField, departureField;
    private TextView destinationView, zoneView, status;
    private TakuButton submit, cancel, choose;
    private boolean loading = true, busy, finished, inputCommitted;
    private Runnable pendingSave;
    private TakuColors colors;

    static boolean isShowing() {
        return visibleForm != null;
    }

    @Override
    protected void onStart() {
        super.onStart();
        visibleForm = this;
        DiningBookingRideIsland.hide(this);
    }

    @Override
    protected void onStop() {
        if (visibleForm == this) visibleForm = null;
        super.onStop();
    }

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        watchId = getIntent().getStringExtra("watchId");
        key = getIntent().getStringExtra("inputKey");
        colors = TakuTheme.colors(this);

        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarContrastEnforced(false);
        getWindow().setNavigationBarContrastEnforced(false);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(colors.backgroundsSecondary);

        int sidePad = dp(TakuSpace.STANDARD);

        // Top app bar
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(sidePad, dp(TakuSpace.REGULAR), sidePad, dp(TakuSpace.REGULAR));

        TakuIconButton backButton = new TakuIconButton(this);
        backButton.setHierarchy(TakuButtonHierarchy.SECONDARY);
        backButton.setSize(TakuButtonSize.DEFAULT);
        backButton.setIcon(TakuIcon.ARROW_LEFT);
        backButton.setContentDescription(getString(R.string.dining_ride_back));
        backButton.setOnClickListener(
                v -> handleExit(DiningRideInputForm.ExitTrigger.HEADER_BACK));
        header.addView(backButton);

        TextView heading = label(getString(R.string.dining_ride_title), TakuText.TITLE_20, colors.labelsPrimary);
        LinearLayout.LayoutParams headingLp = new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        headingLp.setMarginStart(dp(TakuSpace.REGULAR));
        header.addView(heading, headingLp);
        page.addView(header, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        // Scrollable form cards
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(sidePad, dp(TakuSpace.SMALL), sidePad, dp(TakuSpace.SECTION));
        scroll.addView(content, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        page.addView(scroll, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));

        // Destination summary card
        LinearLayout destinationCard = card();
        destinationCard.addView(
                label(getString(R.string.dining_ride_destination_label), TakuText.CAPTION_12_COMPACT, colors.labelsTertiary));
        destinationView = label(getString(R.string.dining_ride_loading), TakuText.LABEL_16, colors.labelsPrimary);
        LinearLayout.LayoutParams destLp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        destLp.topMargin = dp(TakuSpace.COMPACT);
        destinationCard.addView(destinationView, destLp);

        LinearLayout zoneRow = new LinearLayout(this);
        zoneRow.setOrientation(LinearLayout.HORIZONTAL);
        zoneRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams zoneRowLp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        zoneRowLp.topMargin = dp(TakuSpace.SMALL);
        ImageView zoneIcon = new ImageView(this);
        TakuIcons.apply(zoneIcon, TakuIcon.CLOCK, colors.iconsTertiary, TakuSize.BUTTON_ICON_COMPACT);
        zoneRow.addView(zoneIcon);
        zoneView = label("", TakuText.BODY_14, colors.labelsSecondary);
        LinearLayout.LayoutParams zoneTxtLp = new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        zoneTxtLp.setMarginStart(dp(TakuSpace.COMPACT));
        zoneRow.addView(zoneView, zoneTxtLp);
        zoneRow.setVisibility(View.GONE);
        destinationCard.addView(zoneRow, zoneRowLp);
        content.addView(destinationCard, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        // Ride details form card
        LinearLayout formCard = card();
        LinearLayout.LayoutParams formCardLp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        formCardLp.topMargin = dp(TakuSpace.REGULAR);

        formCard.addView(
                label(getString(R.string.dining_ride_details_label), TakuText.CAPTION_12_COMPACT, colors.labelsTertiary));

        pickupField = new TakuTextField(this);
        pickupField.setLabel(getString(R.string.dining_ride_pickup_label));
        pickupField.editText.setId(View.generateViewId());
        pickupField.editText.setHint(getString(R.string.dining_ride_pickup_hint));
        pickupField.editText.setContentDescription(getString(R.string.dining_ride_pickup_label));
        pickupField.editText.setSingleLine(true);
        pickupField.editText.setInputType(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS);
        LinearLayout.LayoutParams pickupLp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        pickupLp.topMargin = dp(TakuSpace.REGULAR);
        formCard.addView(pickupField, pickupLp);

        departureField = new TakuTextField(this);
        departureField.setLabel(getString(R.string.dining_ride_departure_label));
        departureField.editText.setId(View.generateViewId());
        departureField.editText.setHint(getString(R.string.dining_ride_departure_hint));
        departureField.editText.setContentDescription(getString(R.string.dining_ride_departure_label));
        departureField.editText.setSingleLine(true);
        departureField.editText.setInputType(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        LinearLayout.LayoutParams depLp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        depLp.topMargin = dp(TakuSpace.STANDARD);
        formCard.addView(departureField, depLp);

        choose = new TakuButton(this);
        choose.setHierarchy(TakuButtonHierarchy.SECONDARY);
        choose.setSize(TakuButtonSize.DEFAULT);
        choose.setIcon(TakuIcon.CLOCK);
        choose.setText(getString(R.string.dining_ride_choose_time));
        choose.setOnClickListener(v -> chooseTime());
        LinearLayout.LayoutParams chooseLp = new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        chooseLp.topMargin = dp(TakuSpace.REGULAR);
        formCard.addView(choose, chooseLp);

        content.addView(formCard, formCardLp);

        // Disclaimer / status note
        status = label(getString(R.string.dining_ride_disclaimer), TakuText.BODY_14, colors.labelsSecondary);
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        statusLp.topMargin = dp(TakuSpace.STANDARD);
        statusLp.setMarginStart(dp(TakuSpace.TIGHT));
        statusLp.setMarginEnd(dp(TakuSpace.TIGHT));
        content.addView(status, statusLp);

        // Pinned bottom action bar
        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setPadding(sidePad, dp(TakuSpace.REGULAR), sidePad, dp(TakuSpace.STANDARD));
        footer.setBackgroundColor(colors.backgroundsSecondary);

        cancel = new TakuButton(this);
        cancel.setHierarchy(TakuButtonHierarchy.SECONDARY);
        cancel.setSize(TakuButtonSize.COMFORTABLE);
        cancel.setText(getString(R.string.dining_ride_cancel));
        cancel.setOnClickListener(v -> handleExit(DiningRideInputForm.ExitTrigger.CANCEL_BUTTON));
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        cancelLp.setMarginEnd(dp(TakuSpace.INTERMEDIATE));
        footer.addView(cancel, cancelLp);

        submit = new TakuButton(this);
        submit.setHierarchy(TakuButtonHierarchy.PRIMARY);
        submit.setSize(TakuButtonSize.COMFORTABLE);
        submit.setText(getString(R.string.dining_ride_submit));
        submit.setOnClickListener(v -> submit());
        footer.addView(submit, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1.4f));
        page.addView(footer, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        page.setOnApplyWindowInsetsListener(
                (view, insets) -> {
                    var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    var ime = insets.getInsets(WindowInsets.Type.ime());
                    header.setPadding(sidePad, bars.top + dp(TakuSpace.REGULAR), sidePad, dp(TakuSpace.REGULAR));
                    footer.setPadding(sidePad, dp(TakuSpace.REGULAR), sidePad, Math.max(bars.bottom, ime.bottom) + dp(TakuSpace.STANDARD));
                    return insets;
                });

        page.setFocusableInTouchMode(true);
        page.requestFocus();
        setContentView(page);
        applySystemBarAppearance();

        setBusy(true);
        DiningBookingRide.IO.execute(
                () -> {
                    try {
                        JSONObject form = call("read", new JSONObject());
                        main.post(
                                () -> {
                                    if (isFinishing()) return;
                                    destinationView.setText(form.optString("restaurant"));
                                    TakuTheme.text(destinationView, TakuText.LABEL_16, colors.labelsPrimary);
                                    String zoneText = form.optString("zone");
                                    restaurantZone = DiningRideInputForm.parseZone(zoneText);
                                    if (!zoneText.isBlank()) {
                                        zoneView.setText(getString(R.string.dining_ride_zone_note, zoneText));
                                        TakuTheme.text(zoneView, TakuText.BODY_14, colors.labelsSecondary);
                                        zoneRow.setVisibility(View.VISIBLE);
                                    }
                                    pickupField.editText.setText(form.optString("pickup"));
                                    departureField.editText.setText(form.optString("departureLocal"));
                                    inputCommitted = "submitted".equals(form.optString("status"));
                                    if (!inputCommitted
                                            && state != null
                                            && key != null
                                            && key.equals(state.getString("inputKey"))) {
                                        pickupField.editText.setText(
                                                state.getString(
                                                        "pickup", pickupField.editText.getText().toString()));
                                        departureField.editText.setText(
                                                state.getString(
                                                        "departureLocal",
                                                        departureField.editText.getText().toString()));
                                    }
                                    cancel.setText(
                                            getString(
                                                    inputCommitted
                                                            ? R.string.dining_ride_back
                                                            : R.string.dining_ride_cancel));
                                    loading = false;
                                    setBusy(false);
                                    watchDraft(pickupField.editText);
                                    watchDraft(departureField.editText);
                                });
                    } catch (Exception failure) {
                        main.post(
                                () -> {
                                    setStatus(message(failure), true);
                                    finished = true;
                                    submit.setEnabled(false);
                                    cancel.setEnabled(true);
                                });
                    }
                });
    }

    private void applySystemBarAppearance() {
        WindowInsetsController controller = getWindow().getInsetsController();
        if (controller == null) return;
        int lightMask =
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        controller.setSystemBarsAppearance(TakuTheme.isDark(this) ? 0 : lightMask, lightMask);
    }

    private LinearLayout card() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(TakuSpace.STANDARD);
        container.setPadding(pad, pad, pad, pad);
        container.setBackground(TakuShapes.fill(this, colors.backgroundsPrimary, TakuRadius.CARDS_AND_MENUS));
        return container;
    }

    private int dp(float value) {
        return TakuTheme.dpInt(this, value);
    }

    private TextView label(String value, org.agentos.design.TakuTextStyle style, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        TakuTheme.text(view, style, color);
        return view;
    }

    private void setStatus(String text, boolean isError) {
        status.setText(text);
        TakuTheme.text(status, TakuText.BODY_14, isError ? colors.labelsDestructive : colors.labelsSecondary);
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        if (!java.util.Objects.equals(key, intent.getStringExtra("inputKey"))) {
            setIntent(intent);
            recreate();
        }
    }

    private void watchDraft(EditText field) {
        field.addTextChangedListener(
                new TextWatcher() {
                    public void beforeTextChanged(
                            CharSequence s, int start, int count, int after) {}

                    public void onTextChanged(CharSequence s, int start, int before, int count) {
                        if (loading || busy || finished) return;
                        if (pendingSave != null) main.removeCallbacks(pendingSave);
                        pendingSave = () -> saveDraft();
                        main.postDelayed(pendingSave, 300);
                    }

                    public void afterTextChanged(Editable text) {}
                });
    }

    private JSONObject values() throws Exception {
        return new JSONObject()
                .put("pickup", pickupField.editText.getText().toString())
                .put("departureLocal", departureField.editText.getText().toString());
    }

    private JSONObject call(String action, JSONObject values) throws Exception {
        return DiningBookingRide.call(
                this,
                "dining/poll/ride-input-" + action,
                values.put("id", watchId).put("key", key));
    }

    private void saveDraft() {
        if (loading || finished || busy || inputCommitted) return;
        try {
            JSONObject values = values();
            DiningBookingRide.IO.execute(
                    () -> {
                        try {
                            call("save", values);
                        } catch (Exception ignored) {
                        }
                    });
        } catch (Exception ignored) {
        }
    }

    private void setBusy(boolean value) {
        busy = value;
        pickupField.setEnabled(!value && !inputCommitted);
        departureField.setEnabled(!value && !inputCommitted);
        choose.setEnabled(!value && !inputCommitted);
        submit.setEnabled(!value);
        cancel.setEnabled(!value);
    }

    private void submit() {
        if (busy || finished || loading) return;
        if (pendingSave != null) main.removeCallbacks(pendingSave);
        pickupField.setError(null);
        departureField.setError(null);
        try {
            JSONObject values = values();
            setBusy(true);
            setStatus(getString(R.string.dining_ride_saving), false);
            DiningBookingRide.IO.execute(
                    () -> {
                        try {
                            JSONObject result = call("submit", values);
                            String phase = result.optString("phase");
                            main.post(
                                    () -> {
                                        inputCommitted = true;
                                        cancel.setText(getString(R.string.dining_ride_back));
                                        if (Set.of("queued", "running", "awaiting_review", "ended")
                                                .contains(phase)) {
                                            finished = true;
                                            finish();
                                        } else {
                                            setBusy(false);
                                            setStatus(
                                                    result.optString(
                                                            "error",
                                                            getString(R.string.dining_ride_not_started)),
                                                    true);
                                        }
                                    });
                        } catch (Exception failure) {
                            boolean committed = false;
                            try {
                                committed =
                                        "submitted"
                                                .equals(
                                                        call("read", new JSONObject())
                                                                .optString("status"));
                            } catch (Exception ignored) {
                            }
                            final boolean saved = committed;
                            main.post(
                                    () -> {
                                        inputCommitted = saved;
                                        cancel.setText(
                                                getString(
                                                        saved
                                                                ? R.string.dining_ride_back
                                                                : R.string.dining_ride_cancel));
                                        setBusy(false);
                                        setStatus(message(failure), true);
                                    });
                        }
                    });
        } catch (Exception failure) {
            setBusy(false);
            setStatus(message(failure), true);
        }
    }

    private void cancel() {
        if (finished || inputCommitted) {
            finish();
            return;
        }
        if (busy) return;
        if (pendingSave != null) main.removeCallbacks(pendingSave);
        try {
            JSONObject values = values();
            setBusy(true);
            DiningBookingRide.IO.execute(
                    () -> {
                        try {
                            call("save", values);
                            call("cancel", new JSONObject());
                            main.post(
                                    () -> {
                                        finished = true;
                                        finish();
                                    });
                        } catch (Exception failure) {
                            main.post(
                                    () -> {
                                        setBusy(false);
                                        setStatus(message(failure), true);
                                    });
                        }
                    });
        } catch (Exception failure) {
            setStatus(message(failure), true);
        }
    }

    private void handleExit(DiningRideInputForm.ExitTrigger trigger) {
        switch (DiningRideInputForm.exitAction(trigger, busy, finished, inputCommitted)) {
            case IGNORE -> {}
            case FINISH -> finish();
            case SAVE_AND_FINISH -> {
                if (pendingSave != null) main.removeCallbacks(pendingSave);
                saveDraft();
                finished = true;
                finish();
            }
            case SAVE_AND_CANCEL -> cancel();
        }
    }

    @Override
    public void onBackPressed() {
        handleExit(DiningRideInputForm.ExitTrigger.SYSTEM_BACK);
    }

    @Override
    protected void onPause() {
        saveDraft();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (pendingSave != null) main.removeCallbacks(pendingSave);
        super.onDestroy();
    }

    @Override
    public void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("inputKey", key);
        out.putString("pickup", pickupField.editText.getText().toString());
        out.putString("departureLocal", departureField.editText.getText().toString());
    }

    private int pickerTheme() {
        return TakuTheme.isDark(this)
                ? android.R.style.Theme_DeviceDefault_Dialog_Alert
                : android.R.style.Theme_DeviceDefault_Light_Dialog_Alert;
    }

    private void chooseTime() {
        LocalDateTime value =
                DiningRideInputForm.pickerSeed(
                        departureField.editText.getText().toString(),
                        restaurantZone,
                        Instant.now());
        final int hour = value.getHour(), minute = value.getMinute();
        new DatePickerDialog(
                        this,
                        pickerTheme(),
                        (picker, year, month, day) ->
                                new TimePickerDialog(
                                                this,
                                                pickerTheme(),
                                                (clock, h, m) -> {
                                                    departureField.setError(null);
                                                    departureField.editText.setText(
                                                            LocalDateTime.of(
                                                                            year, month + 1, day, h,
                                                                            m)
                                                                    .format(LOCAL_ISO));
                                                },
                                                hour,
                                                minute,
                                                android.text.format.DateFormat.is24HourFormat(this))
                                        .show(),
                        value.getYear(),
                        value.getMonthValue() - 1,
                        value.getDayOfMonth())
                .show();
    }

    private String message(Exception error) {
        return switch (String.valueOf(error.getMessage())) {
            case "DINING_RIDE_PICKUP_REQUIRED" -> getString(R.string.dining_ride_err_pickup);
            case "DINING_RIDE_TIME_INVALID", "DINING_RIDE_TIME_AMBIGUOUS" ->
                    getString(R.string.dining_ride_err_time);
            case "DINING_PHONE_BUSY", "THREAD_BUSY", "THREAD_QUEUED" ->
                    getString(R.string.dining_ride_err_busy);
            case "REQUEST_EXPIRED", "DINING_CALENDAR_EVENT_CHANGED" ->
                    getString(R.string.dining_ride_err_expired);
            default -> getString(R.string.dining_ride_err_generic);
        };
    }
}
