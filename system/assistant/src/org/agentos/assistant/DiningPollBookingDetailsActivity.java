package org.agentos.assistant;

import android.app.Activity;
import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewGroup.LayoutParams;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.AutoCompleteTextView;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.agentos.design.TakuButton;
import org.agentos.design.TakuButtonHierarchy;
import org.agentos.design.TakuButtonSize;
import org.agentos.design.TakuColor;
import org.agentos.design.TakuColors;
import org.agentos.design.TakuIcon;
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
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;

/** Focusable form shown as the input continuation of the dining island. */
public final class DiningPollBookingDetailsActivity extends Activity {
    private static final String[] EDIT_FIELDS = {"date", "time", "zone", "people"};
    private static volatile DiningPollBookingDetailsActivity active;
    private String watchId, decisionKey, revision;
    private DiningPollSchedule schedule;
    private Bundle restoredEdits;
    private LocalDate date;
    private LocalTime time;
    private TextView dateValue, timeValue;
    private AutoCompleteTextView zone;
    private TakuTextField people;
    private TextView message;
    private TakuButton cancelButton, book;
    private TakuColors colors;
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

        colors = TakuTheme.colors(this);
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarContrastEnforced(false);
        getWindow().setNavigationBarContrastEnforced(false);

        FrameLayout root = new FrameLayout(this);
        root.setOnClickListener(
                view -> {
                    if (!submitting) finish();
                });

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(TakuSpace.RELAXED);
        body.setPadding(pad, pad, pad, pad);
        body.setClickable(true);

        ScrollView scroll = new ScrollView(this);
        int cardFill =
                TakuTheme.isDark(this)
                        ? TakuColor.over(colors.overlaysPopupSurface, colors.backgroundsSecondary)
                        : colors.backgroundsPrimary;
        scroll.setBackground(
                TakuShapes.fill(this, cardFill, TakuRadius.CARDS_AND_MENUS, colors.separatorsDefault, 1f));
        scroll.setClipToOutline(true);
        scroll.setElevation(TakuTheme.dp(this, 12f));
        scroll.addView(body);

        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        int margin = dp(TakuSpace.STANDARD);
        int width = Math.min(dp(TakuSize.SHEET_WIDTH), screenWidth - 2 * margin);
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
                            0, bars.top + margin, 0, Math.max(bars.bottom, ime.bottom) + margin);
                    return insets;
                });

        TextView eyebrow = label(getString(R.string.dining_booking_eyebrow), TakuText.CAPTION_12_COMPACT, colors.labelsTertiary);
        body.addView(eyebrow);

        TextView restaurant = label(getString(R.string.dining_booking_title), TakuText.TITLE_20, colors.labelsPrimary);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        titleLp.topMargin = dp(TakuSpace.TIGHT);
        body.addView(restaurant, titleLp);

        TextView addressView = label("", TakuText.BODY_14, colors.labelsSecondary);
        addressView.setVisibility(View.GONE);
        LinearLayout.LayoutParams addrLp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        addrLp.topMargin = dp(TakuSpace.TIGHT);
        body.addView(addressView, addrLp);

        LinearLayout fields = new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams fieldsLp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        fieldsLp.topMargin = dp(TakuSpace.STANDARD);
        body.addView(fields, fieldsLp);

        message = label(getString(R.string.dining_booking_loading), TakuText.BODY_14, colors.labelsSecondary);
        LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        msgLp.topMargin = dp(TakuSpace.REGULAR);
        body.addView(message, msgLp);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        actionsLp.topMargin = dp(TakuSpace.RELAXED);
        body.addView(actions, actionsLp);

        cancelButton = new TakuButton(this);
        cancelButton.setHierarchy(TakuButtonHierarchy.SECONDARY);
        cancelButton.setSize(TakuButtonSize.COMFORTABLE);
        cancelButton.setText(getString(R.string.dining_booking_cancel));
        cancelButton.setOnClickListener(
                view -> {
                    if (!submitting) finish();
                });
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        cancelLp.setMarginEnd(dp(TakuSpace.SMALL));
        actions.addView(cancelButton, cancelLp);

        book = new TakuButton(this);
        book.setHierarchy(TakuButtonHierarchy.PRIMARY);
        book.setSize(TakuButtonSize.COMFORTABLE);
        book.setText(getString(R.string.dining_booking_confirm));
        book.setOnClickListener(view -> submit());
        book.setEnabled(false);
        actions.addView(book, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1.25f));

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
                                    if (schedule.complete()) {
                                        restoredEdits = null;
                                        finish();
                                        return;
                                    }
                                    restaurant.setText(details.restaurant());
                                    TakuTheme.text(restaurant, TakuText.TITLE_20, colors.labelsPrimary);
                                    if (details.address() != null && !details.address().isBlank()) {
                                        addressView.setText(details.address());
                                        TakuTheme.text(addressView, TakuText.BODY_14, colors.labelsSecondary);
                                        addressView.setVisibility(View.VISIBLE);
                                    }
                                    showMissingFields(fields);
                                    restoredEdits = null;
                                    setMessage("", false);
                                    book.setEnabled(true);
                                });
                    } catch (Exception expired) {
                        runOnUiThread(
                                () -> {
                                    if (!isFinishing() && !isDestroyed()) {
                                        setMessage(getString(R.string.dining_booking_expired), true);
                                    }
                                });
                    }
                });
    }

    private void showMissingFields(LinearLayout fields) {
        date = schedule.date();
        time = schedule.time();
        var confirmed = new ArrayList<String>(4);
        if (date != null) confirmed.add(date.toString());
        if (time != null) confirmed.add(time.toString());
        if (schedule.zone() != null) confirmed.add(schedule.zone().getId());
        if (schedule.people() != null)
            confirmed.add(getString(R.string.dining_booking_party_chip, schedule.people()));
        if (!confirmed.isEmpty()) {
            TextView chip = label(String.join(" · ", confirmed), TakuText.LABEL_12, colors.labelsSecondary);
            chip.setBackground(TakuShapes.fill(this, colors.fillsTagBackground, TakuRadius.FULL));
            chip.setPadding(dp(TakuSpace.REGULAR), dp(TakuSpace.COMPACT), dp(TakuSpace.REGULAR), dp(TakuSpace.COMPACT));
            LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            chipLp.bottomMargin = dp(TakuSpace.REGULAR);
            fields.addView(chip, chipLp);
        }

        int fieldGap = dp(TakuSpace.REGULAR);
        for (DiningPollBookingForm.Field field : DiningPollBookingForm.missing(schedule)) {
            switch (field) {
                case DATE -> {
                    dateValue =
                            addPickerField(
                                    fields,
                                    getString(R.string.dining_booking_field_date),
                                    getString(R.string.dining_booking_choose_date),
                                    TakuIcon.CLOCK,
                                    this::chooseDate,
                                    fieldGap);
                    if (restoredEdits != null && restoredEdits.containsKey(field.key))
                        selectDate(LocalDate.parse(restoredEdits.getString(field.key)));
                }
                case TIME -> {
                    timeValue =
                            addPickerField(
                                    fields,
                                    getString(R.string.dining_booking_field_time),
                                    getString(R.string.dining_booking_choose_time),
                                    TakuIcon.CLOCK,
                                    this::chooseTime,
                                    fieldGap);
                    if (restoredEdits != null && restoredEdits.containsKey(field.key))
                        selectTime(LocalTime.parse(restoredEdits.getString(field.key)));
                }
                case ZONE -> showZoneField(fields, fieldGap);
                case PEOPLE -> {
                    people = new TakuTextField(this);
                    people.setLabel(getString(R.string.dining_booking_field_people));
                    people.editText.setHint(getString(R.string.dining_booking_people_hint));
                    people.editText.setInputType(InputType.TYPE_CLASS_NUMBER);
                    people.editText.setSingleLine(true);
                    if (restoredEdits != null)
                        people.editText.setText(restoredEdits.getString(field.key, ""));
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
                    lp.topMargin = fields.getChildCount() == 0 ? 0 : fieldGap;
                    fields.addView(people, lp);
                }
            }
        }
    }

    private TextView addPickerField(
            LinearLayout parent,
            String fieldLabel,
            String placeholder,
            TakuIcon icon,
            Runnable onClick,
            int topGap) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams wrapLp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        wrapLp.topMargin = parent.getChildCount() == 0 ? 0 : topGap;

        TextView caption = label(fieldLabel, TakuText.CAPTION_12_COMPACT, colors.labelsSecondary);
        LinearLayout.LayoutParams capLp = new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        capLp.bottomMargin = dp(TakuSpace.SMALL);
        wrap.addView(caption, capLp);

        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackground(TakuShapes.fill(this, colors.fillsControlBackground, TakuRadius.FULL));
        int side = dp(TakuSpace.STANDARD);
        pill.setPadding(side, 0, side, 0);
        pill.setClickable(true);
        pill.setFocusable(true);
        pill.setOnClickListener(view -> onClick.run());

        TextView valueView = label(placeholder, TakuText.BODY_16_24, colors.labelsPlaceholder);
        valueView.setSingleLine(true);
        pill.addView(valueView, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));

        ImageView trailing = new ImageView(this);
        TakuIcons.apply(trailing, icon, colors.iconsSecondary, TakuSize.FIELD_ICON);
        pill.addView(trailing, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));

        wrap.addView(pill, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(TakuSize.FIELD_HEIGHT)));
        parent.addView(wrap, wrapLp);
        return valueView;
    }

    private void showZoneField(LinearLayout body, int topGap) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams wrapLp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        wrapLp.topMargin = body.getChildCount() == 0 ? 0 : topGap;

        TextView caption = label(getString(R.string.dining_booking_field_zone), TakuText.CAPTION_12_COMPACT, colors.labelsSecondary);
        LinearLayout.LayoutParams capLp = new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        capLp.bottomMargin = dp(TakuSpace.SMALL);
        wrap.addView(caption, capLp);

        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackground(TakuShapes.fill(this, colors.fillsControlBackground, TakuRadius.FULL));
        int side = dp(TakuSpace.STANDARD);
        pill.setPadding(side, 0, side, 0);

        zone = new AutoCompleteTextView(this);
        zone.setBackground(null);
        zone.setPadding(0, 0, 0, 0);
        zone.setSingleLine(true);
        zone.setHint(getString(R.string.dining_booking_zone_hint));
        TakuTheme.text(zone, TakuText.BODY_16_24, colors.labelsPrimary);
        zone.setHintTextColor(colors.labelsPlaceholder);
        zone.setDropDownBackgroundDrawable(
                TakuShapes.fill(this, colors.backgroundsPrimary, TakuRadius.COMPACT_CARDS, colors.separatorsDefault, 1f));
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
                new ArrayAdapter<>(this, android.R.layout.simple_dropdown_item_1line, zones) {
                    @Override
                    public View getView(int position, View convertView, ViewGroup parent) {
                        TextView item = (TextView) super.getView(position, convertView, parent);
                        TakuTheme.text(item, TakuText.BODY_14, colors.labelsPrimary);
                        return item;
                    }
                });
        zone.setOnItemClickListener(
                (parent, view, position, id) -> {
                    String labelText = (String) parent.getItemAtPosition(position);
                    int separator = labelText.lastIndexOf(" · ");
                    zone.setText(separator < 0 ? labelText : labelText.substring(separator + 3), false);
                });
        if (restoredEdits != null) zone.setText(restoredEdits.getString("zone", ""), false);

        pill.addView(zone, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        wrap.addView(pill, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(TakuSize.FIELD_HEIGHT)));
        body.addView(wrap, wrapLp);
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
        if (dateValue != null && date != null) state.putString("date", date.toString());
        if (timeValue != null && time != null) state.putString("time", time.toString());
        if (zone != null) state.putString("zone", zone.getText().toString());
        if (people != null) state.putString("people", people.editText.getText().toString());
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

    private void setMessage(String text, boolean isError) {
        if (text == null || text.isEmpty()) {
            message.setText("");
            message.setVisibility(View.GONE);
            return;
        }
        message.setText(text);
        TakuTheme.text(message, TakuText.BODY_14, isError ? colors.labelsDestructive : colors.labelsSecondary);
        message.setVisibility(View.VISIBLE);
    }

    private int pickerTheme() {
        return TakuTheme.isDark(this)
                ? android.R.style.Theme_DeviceDefault_Dialog_Alert
                : android.R.style.Theme_DeviceDefault_Light_Dialog_Alert;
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
                        pickerTheme(),
                        (picker, year, month, day) ->
                                selectDate(LocalDate.of(year, month + 1, day)),
                        start.getYear(),
                        start.getMonthValue() - 1,
                        start.getDayOfMonth())
                .show();
    }

    private void selectDate(LocalDate value) {
        date = value;
        dateValue.setText(value.toString());
        TakuTheme.text(dateValue, TakuText.BODY_16_24, colors.labelsPrimary);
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
                        pickerTheme(),
                        (picker, hour, minute) -> selectTime(LocalTime.of(hour, minute)),
                        start.getHour(),
                        start.getMinute(),
                        android.text.format.DateFormat.is24HourFormat(this))
                .show();
    }

    private void selectTime(LocalTime value) {
        time = value;
        timeValue.setText(value.toString());
        TakuTheme.text(timeValue, TakuText.BODY_16_24, colors.labelsPrimary);
    }

    private void submit() {
        if (schedule == null || submitting || !book.isEnabled()) return;
        if (people != null) people.setError(null);
        if (date == null) {
            setMessage(getString(R.string.dining_booking_err_date), true);
            return;
        }
        if (time == null) {
            setMessage(getString(R.string.dining_booking_err_time), true);
            return;
        }
        var values = new JSONObject();
        try {
            if (dateValue != null) values.put("date", date.toString());
            if (timeValue != null) values.put("time", time.toString());
            if (zone != null) {
                String zoneId = zone.getText().toString().trim();
                if (!ZoneId.getAvailableZoneIds().contains(zoneId)) {
                    setMessage(getString(R.string.dining_booking_err_zone), true);
                    return;
                }
                values.put("zone", zoneId);
            }
            if (people != null) {
                int count = Integer.parseInt(people.editText.getText().toString().trim());
                if (count < 1 || count > 99) throw new NumberFormatException();
                values.put("people", count);
            }
            DiningPollBookingForm.complete(schedule, values, Instant.now());
        } catch (NumberFormatException invalid) {
            String err = getString(R.string.dining_booking_err_people);
            if (people != null) people.setError(err);
            else setMessage(err, true);
            return;
        } catch (Exception invalid) {
            setMessage(formError(invalid), true);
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

    private String formError(Exception failure) {
        return switch (failure.getMessage() == null ? "" : failure.getMessage()) {
            case "MEAL_TIME_AMBIGUOUS" -> getString(R.string.dining_booking_err_ambiguous);
            case "MEAL_IN_PAST" -> getString(R.string.dining_booking_err_past);
            case "INVALID_BOOKING_FIELDS" -> getString(R.string.dining_booking_err_fields);
            default -> getString(R.string.dining_booking_err_generic);
        };
    }
}
