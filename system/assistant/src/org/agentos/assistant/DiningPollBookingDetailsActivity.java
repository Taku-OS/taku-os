package org.agentos.assistant;

import android.app.Activity;
import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup.LayoutParams;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.AutoCompleteTextView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.time.format.TextStyle;

/** Focusable confirmation card shown as a continuation of the dining island. */
public final class DiningPollBookingDetailsActivity extends Activity {
    private static final String[] EDIT_FIELDS = {"date", "time", "zone", "people"};
    // The white surface roles from the candidate island's TakuTheme.
    private static final int ISLAND_CHIP = 0x14FFFFFF;
    private static final int ISLAND_MUTED = 0xA3FFFFFF;
    private static volatile DiningPollBookingDetailsActivity active;
    private String watchId, decisionKey, revision;
    private DiningPollSchedule schedule;
    private Bundle restoredEdits;
    private LocalDate date;
    private LocalTime time;
    private Button dateButton, timeButton, book;
    private AutoCompleteTextView zone;
    private EditText people;
    private TextView message;
    private boolean submitting;

    static boolean preserves(String id, String key) {
        DiningPollBookingDetailsActivity current = active;
        return current != null && id.equals(current.watchId) && key.equals(current.decisionKey);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        watchId = getIntent().getStringExtra("watchId");
        decisionKey = getIntent().getStringExtra("decisionKey");
        revision = getIntent().getStringExtra("decisionRevision");
        if (watchId == null || decisionKey == null || revision == null) {
            finish();
            return;
        }
        restoredEdits = state;

        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarContrastEnforced(false);
        getWindow().setNavigationBarContrastEnforced(false);
        FrameLayout root = new FrameLayout(this);
        root.setOnClickListener(
                view -> {
                    if (!submitting) finish();
                });
        LinearLayout body = column();
        int pad = dim(R.dimen.taku_space_16);
        body.setPadding(pad, pad, pad, pad);
        body.setClickable(true);
        ScrollView scroll = new ScrollView(this);
        // Match TopIslandFrame's opaque Content/900 over Main/Canvas.
        int canvas = getColor(R.color.taku_canvas);
        int remaining = 255 - Color.alpha(getColor(R.color.taku_content_900));
        int panel =
                Color.rgb(
                        Color.red(canvas) * remaining / 255,
                        Color.green(canvas) * remaining / 255,
                        Color.blue(canvas) * remaining / 255);
        scroll.setBackground(rounded(panel, dim(R.dimen.taku_space_40)));
        scroll.setClipToOutline(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(body);
        int screenWidth = getWindowManager().getCurrentWindowMetrics().getBounds().width();
        int margin = dim(R.dimen.taku_space_8);
        int width =
                Math.min(
                        Math.round(420 * getResources().getDisplayMetrics().density),
                        screenWidth - 2 * margin);
        root.addView(
                scroll,
                new FrameLayout.LayoutParams(
                        width, LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        root.setOnApplyWindowInsetsListener(
                (view, insets) -> {
                    var bars =
                            insets.getInsets(
                                    WindowInsets.Type.systemBars()
                                            | WindowInsets.Type.displayCutout());
                    var ime = insets.getInsets(WindowInsets.Type.ime());
                    root.setPadding(
                            bars.left,
                            margin,
                            bars.right,
                            Math.max(bars.bottom, ime.bottom) + margin);
                    // The island surface extends behind the status area. Keep its contents
                    // below the real status icons and camera cutout even while scrolling.
                    scroll.setPadding(0, Math.max(0, bars.top - pad), 0, 0);
                    return insets;
                });

        TextView title = text("Booking details", ChatDesign.Role.CONTEXT, Color.WHITE);
        title.setAccessibilityHeading(true);
        body.addView(title);
        LinearLayout card = column();
        card.setBackground(rounded(ISLAND_CHIP, dim(R.dimen.taku_space_20)));
        int gutter = dim(R.dimen.taku_space_12);
        card.setPadding(gutter, gutter, gutter, gutter);
        addRow(body, card, R.dimen.taku_space_12);
        TextView restaurant = text("", ChatDesign.Role.HEADING, Color.WHITE);
        restaurant.setVisibility(View.GONE);
        card.addView(restaurant);
        TextView address = text("", ChatDesign.Role.META, ISLAND_MUTED);
        address.setVisibility(View.GONE);
        addRow(card, address, R.dimen.taku_space_4);
        LinearLayout fields = column();
        fields.setVisibility(View.GONE);
        addRow(card, fields, R.dimen.taku_space_12);
        message = text("Loading booking details…", ChatDesign.Role.META, ISLAND_MUTED);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        addRow(card, message, R.dimen.taku_space_8);
        LinearLayout actions = new LinearLayout(this);
        addRow(card, actions, R.dimen.taku_space_12);
        Button cancel =
                button(
                        "Cancel",
                        false,
                        () -> {
                            if (!submitting) finish();
                        });
        actions.addView(cancel, new LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1));
        book = button("Confirm booking", true, this::submit);
        var confirmLayout = new LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1);
        confirmLayout.setMarginStart(dim(R.dimen.taku_space_8));
        actions.addView(book, confirmLayout);
        book.setEnabled(false);
        body.setFocusableInTouchMode(true);
        body.requestFocus();
        setContentView(root);

        DiningPollBooking.execute(
                () -> {
                    try {
                        DiningPollBooking.BookingDetails details =
                                DiningPollBooking.bookingDetailsTarget(
                                        this, watchId, decisionKey, revision);
                        runOnUiThread(
                                () -> {
                                    if (isFinishing() || isDestroyed()) return;
                                    schedule = details.schedule();
                                    restaurant.setText(details.restaurant());
                                    ChatDesign.text(restaurant, ChatDesign.Role.HEADING);
                                    restaurant.setVisibility(View.VISIBLE);
                                    address.setText(details.address());
                                    ChatDesign.text(address, ChatDesign.Role.META);
                                    address.setVisibility(View.VISIBLE);
                                    showSchedule(fields);
                                    fields.setVisibility(View.VISIBLE);
                                    restoredEdits = null;
                                    showMessage("");
                                    book.setEnabled(true);
                                });
                    } catch (Exception expired) {
                        runOnUiThread(
                                () -> {
                                    if (!isFinishing() && !isDestroyed())
                                        showMessage("This booking prompt has expired.");
                                });
                    }
                });
    }

    private void showSchedule(LinearLayout fields) {
        date = schedule.date();
        time = schedule.time();
        var missing = DiningPollBookingForm.missing(schedule);
        for (DiningPollBookingForm.Field field : DiningPollBookingForm.Field.values()) {
            if (!missing.contains(field)) {
                showKnownField(fields, field);
                continue;
            }
            switch (field) {
                case DATE -> {
                    dateButton = picker("Choose date", this::chooseDate);
                    addField(fields, field.label, dateButton);
                    if (restoredEdits != null && restoredEdits.containsKey(field.key))
                        selectDate(LocalDate.parse(restoredEdits.getString(field.key)));
                }
                case TIME -> {
                    timeButton = picker("Choose time", this::chooseTime);
                    addField(fields, field.label, timeButton);
                    if (restoredEdits != null && restoredEdits.containsKey(field.key))
                        selectTime(LocalTime.parse(restoredEdits.getString(field.key)));
                }
                case ZONE -> showZoneField(fields);
                case PEOPLE -> {
                    people = new EditText(this);
                    people.setInputType(InputType.TYPE_CLASS_NUMBER);
                    people.setSingleLine(true);
                    styleInput(people, "Number of guests");
                    if (restoredEdits != null)
                        people.setText(restoredEdits.getString(field.key, ""));
                    addField(fields, field.label, people);
                }
            }
        }
    }

    private void showKnownField(LinearLayout fields, DiningPollBookingForm.Field field) {
        var locale = getResources().getConfiguration().getLocales().get(0);
        String value = switch (field) {
            case DATE -> DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
                    .withLocale(locale).format(date);
            case TIME -> time.toString();
            case ZONE -> schedule.zone().getDisplayName(TextStyle.FULL, locale);
            case PEOPLE -> Integer.toString(schedule.people());
        };
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(text(field.label, ChatDesign.Role.META, ISLAND_MUTED),
                new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        TextView known = text(value, ChatDesign.Role.LABEL, Color.WHITE);
        known.setGravity(Gravity.END);
        var valueLayout = new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1);
        valueLayout.setMarginStart(dim(R.dimen.taku_space_8));
        row.addView(known, valueLayout);
        addRow(fields, row, R.dimen.taku_space_4);
    }

    private void showZoneField(LinearLayout body) {
        zone = new AutoCompleteTextView(this);
        zone.setSingleLine(true);
        styleInput(zone, "Search for a city or time zone");
        zone.setThreshold(1);
        String[] zones =
                ZoneId.getAvailableZoneIds().stream()
                        .map(
                                id -> {
                                    int separator = id.lastIndexOf('/');
                                    return separator < 0
                                            ? id
                                            : id.substring(separator + 1).replace('_', ' ')
                                                    + " · "
                                                    + id;
                                })
                        .sorted()
                        .toArray(String[]::new);
        zone.setAdapter(
                new ArrayAdapter<>(this, android.R.layout.simple_dropdown_item_1line, zones));
        zone.setOnItemClickListener(
                (parent, view, position, id) -> {
                    String label = (String) parent.getItemAtPosition(position);
                    int separator = label.lastIndexOf(" · ");
                    zone.setText(separator < 0 ? label : label.substring(separator + 3), false);
                });
        if (restoredEdits != null) zone.setText(restoredEdits.getString("zone", ""), false);
        addField(body, DiningPollBookingForm.Field.ZONE.label, zone);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (watchId == null || decisionKey == null) return;
        active = this;
        DiningPollIsland.hide(this, decisionKey);
    }

    @Override
    protected void onStop() {
        if (!submitting && active == this) active = null;
        super.onStop();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        if (restoredEdits != null) {
            for (String key : EDIT_FIELDS) {
                if (restoredEdits.containsKey(key))
                    state.putString(key, restoredEdits.getString(key));
            }
            return;
        }
        if (dateButton != null && date != null) state.putString("date", date.toString());
        if (timeButton != null && time != null) state.putString("time", time.toString());
        if (zone != null) state.putString("zone", zone.getText().toString());
        if (people != null) state.putString("people", people.getText().toString());
    }

    private int dim(int resource) {
        return getResources().getDimensionPixelSize(resource);
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private void addRow(LinearLayout parent, View child, int topSpacing) {
        var layout = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        layout.topMargin = dim(topSpacing);
        parent.addView(child, layout);
    }

    private GradientDrawable rounded(int color, int radius) {
        var surface = new GradientDrawable();
        surface.setColor(color);
        surface.setCornerRadius(radius);
        return surface;
    }

    private TextView text(String value, ChatDesign.Role role, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextColor(color);
        ChatDesign.text(view, role);
        return view;
    }

    private void showMessage(String value) {
        message.setText(value);
        message.setVisibility(value.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private Button button(String title, boolean primary, Runnable click) {
        Button button = new Button(this);
        button.setText(title);
        button.setAllCaps(false);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dim(R.dimen.taku_button_height));
        button.setStateListAnimator(null);
        button.setBackgroundTintList(null);
        int radius = dim(R.dimen.taku_radius_full);
        int fill = primary ? getColor(R.color.taku_surface) : ISLAND_CHIP;
        int ink = primary ? getColor(R.color.taku_ink) : Color.WHITE;
        int[] disabled = {-android.R.attr.state_enabled};
        int[] enabled = {};
        var plate = new StateListDrawable();
        plate.addState(disabled, rounded(ISLAND_CHIP, radius));
        plate.addState(enabled, rounded(fill, radius));
        int ripple = primary ? getColor(R.color.taku_content_200) : 0x24FFFFFF;
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple), plate, null));
        button.setTextColor(new ColorStateList(new int[][] {disabled, enabled},
                new int[] {ISLAND_MUTED, ink}));
        ChatDesign.text(button, ChatDesign.Role.LABEL);
        int pad = dim(R.dimen.taku_space_8);
        button.setPadding(pad, pad, pad, pad);
        button.setOnClickListener(view -> click.run());
        return button;
    }

    private Button picker(String title, Runnable choose) {
        Button picker = button(title, false, choose);
        picker.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        picker.setCompoundDrawablesRelativeWithIntrinsicBounds(
                null, null, ChatDesign.icon(this, R.drawable.ic_taku_chevron_down, ISLAND_MUTED), null);
        return picker;
    }

    private void styleInput(EditText input, String hint) {
        input.setHint(hint);
        input.setTextColor(Color.WHITE);
        input.setHintTextColor(ISLAND_MUTED);
        ChatDesign.text(input, ChatDesign.Role.BODY);
        int radius = dim(R.dimen.taku_radius_xl);
        GradientDrawable focused = rounded(ISLAND_CHIP, radius);
        focused.setStroke(dim(R.dimen.taku_space_1), ISLAND_MUTED);
        var plate = new StateListDrawable();
        plate.addState(new int[] {android.R.attr.state_focused}, focused);
        plate.addState(new int[0], rounded(ISLAND_CHIP, radius));
        input.setBackgroundTintList(null);
        input.setBackground(plate);
        int pad = dim(R.dimen.taku_space_12);
        input.setPadding(pad, 0, pad, 0);
        input.setMinHeight(dim(R.dimen.taku_button_height));
    }

    private void addField(LinearLayout body, String label, View control) {
        control.setId(View.generateViewId());
        TextView caption = text(label, ChatDesign.Role.META, ISLAND_MUTED);
        caption.setLabelFor(control.getId());
        addRow(body, caption, R.dimen.taku_space_8);
        addRow(body, control, R.dimen.taku_space_4);
    }

    private void chooseDate() {
        ZoneId restaurantZone = schedule.zone();
        LocalDate start =
                date != null
                        ? date
                        : LocalDate.now(
                                restaurantZone != null ? restaurantZone : ZoneId.systemDefault());
        new DatePickerDialog(
                        this,
                        (picker, year, month, day) ->
                                selectDate(LocalDate.of(year, month + 1, day)),
                        start.getYear(),
                        start.getMonthValue() - 1,
                        start.getDayOfMonth())
                .show();
    }

    private void selectDate(LocalDate value) {
        date = value;
        dateButton.setText(value.toString());
    }

    private void chooseTime() {
        ZoneId restaurantZone = schedule.zone();
        LocalTime start =
                time != null
                        ? time
                        : LocalTime.now(
                                restaurantZone != null ? restaurantZone : ZoneId.systemDefault());
        new TimePickerDialog(
                        this,
                        (picker, hour, minute) -> selectTime(LocalTime.of(hour, minute)),
                        start.getHour(),
                        start.getMinute(),
                        android.text.format.DateFormat.is24HourFormat(this))
                .show();
    }

    private void selectTime(LocalTime value) {
        time = value;
        timeButton.setText(value.toString());
    }

    private void submit() {
        if (schedule == null || submitting || !book.isEnabled()) return;
        if (date == null) {
            showMessage("Choose a date.");
            return;
        }
        if (time == null) {
            showMessage("Choose a local time.");
            return;
        }
        var values = new JSONObject();
        try {
            if (dateButton != null) values.put("date", date.toString());
            if (timeButton != null) values.put("time", time.toString());
            if (zone != null) {
                String zoneId = zone.getText().toString().trim();
                if (!ZoneId.getAvailableZoneIds().contains(zoneId)) {
                    showMessage("Select the restaurant’s time zone.");
                    return;
                }
                values.put("zone", zoneId);
            }
            if (people != null) {
                int count = Integer.parseInt(people.getText().toString().trim());
                if (count < 1 || count > 99) throw new NumberFormatException();
                values.put("people", count);
            }
            DiningPollBookingForm.complete(schedule, values, Instant.now());
        } catch (NumberFormatException invalid) {
            showMessage("Enter a party size from 1 to 99.");
            return;
        } catch (Exception invalid) {
            showMessage(formError(invalid));
            return;
        }

        submitting = true;
        book.setEnabled(false);
        getSystemService(InputMethodManager.class)
                .hideSoftInputFromWindow(book.getWindowToken(), 0);
        var app = getApplicationContext();
        // The confirmation re-reads the poll in its own WhatsApp window.
        finish();
        DiningPollBooking.execute(
                () -> {
                    try {
                        DiningPollBooking.submitBookingForm(
                                app, watchId, decisionKey, revision, values);
                    } catch (Exception failure) {
                        runOnUiThread(
                                () ->
                                        Toast.makeText(app, formError(failure), Toast.LENGTH_LONG)
                                                .show());
                    } finally {
                        if (active == this) active = null;
                    }
                });
    }

    private static String formError(Exception failure) {
        return switch (failure.getMessage() == null ? "" : failure.getMessage()) {
            case "MEAL_TIME_AMBIGUOUS" ->
                    "Choose a time that occurs once in the restaurant’s time zone.";
            case "MEAL_IN_PAST" -> "Choose a booking time in the future.";
            case "INVALID_BOOKING_FIELDS" -> "Check the missing booking details and try again.";
            default -> "Booking could not start. Check the latest poll prompt.";
        };
    }
}
