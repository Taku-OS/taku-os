// SPDX-License-Identifier: Apache-2.0
package org.agentos.environment.arrival;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import org.json.JSONArray;
import org.json.JSONObject;

/** Private screen; the launcher alias accepts no parameters or actions. */
public final class VisitActivity extends Activity {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ZoneId zone = ZoneId.systemDefault();
    private LocalDate date = LocalDate.now(zone);
    private LinearLayout body;
    private int generation;
    private int offset;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        if (state != null) date = LocalDate.ofEpochDay(state.getLong("date",date.toEpochDay()));
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(getColor(R.color.taku_ds_backgrounds_secondary));
        scroll.setOnApplyWindowInsetsListener((v,insets) -> {
            var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(bars.left,bars.top,bars.right,bars.bottom);
            return insets;
        });
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20),dp(14),dp(20),dp(32));
        scroll.addView(body);
        setContentView(scroll);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putLong("date",date.toEpochDay());
    }
    @Override protected void onResume() { super.onResume(); refresh(); }
    @Override protected void onStop() { generation++; body.removeAllViews(); super.onStop(); }
    @Override protected void onDestroy() { worker.shutdown(); super.onDestroy(); }

    private JSONObject call(String action, JSONObject args) throws Exception {
        return ArrivalRuntime.get(this).call(android.os.Process.myUid(),"visits/"+action,args).getJSONObject("result");
    }

    private void refresh() { update(null,null); }
    private static void disableActions(View view) {
        if (view.isClickable()) view.setEnabled(false);
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) disableActions(group.getChildAt(i));
        }
    }

    private void update(String action, JSONObject params) {
        int request = ++generation;
        disableActions(body);
        LocalDate selected = date;
        int page = offset;
        worker.execute(() -> {
            try {
                if (action != null) call(action,params);
                JSONObject status = call("status",new JSONObject());
                long from = start(selected);
                long endOfDay = start(selected.plusDays(1));
                long to = Math.min(System.currentTimeMillis(),endOfDay);
                JSONObject data = status.getBoolean("enabled") && status.getBoolean("available") && from < to
                        ? call("list",new JSONObject().put("from",from).put("to",to).put("limit",50).put("offset",page))
                        : new JSONObject();
                runOnUiThread(() -> {
                    if (request == generation) render(status, data, selected, from, endOfDay);
                });
            } catch (Exception unavailable) {
                runOnUiThread(() -> {
                    if (request != generation) return;
                    body.removeAllViews();
                    button(body,getString(R.string.error),v -> refresh());
                    if (action != null) {
                        Toast.makeText(this,R.string.error,Toast.LENGTH_SHORT).show();
                        refresh();
                    }
                });
            }
        });
    }

    private long start(LocalDate d) { return d.atStartOfDay(zone).toInstant().toEpochMilli(); }
    private int dp(int value) { return Math.round(getResources().getDisplayMetrics().density * value); }

    private LinearLayout card() {
        var panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        var shape = new GradientDrawable();
        shape.setColor(getColor(R.color.taku_ds_backgrounds_primary));
        shape.setCornerRadius(dp(20));
        panel.setBackground(shape);
        panel.setPadding(dp(16),dp(8),dp(16),dp(12));
        var lp = new LinearLayout.LayoutParams(-1,-2);
        lp.topMargin = dp(12);
        body.addView(panel,lp);
        return panel;
    }

    private TextView text(LinearLayout parent, String value, int size) {
        TextView v = new TextView(this);
        v.setText(value);
        v.setTextSize(size);
        v.setPadding(0,dp(5),0,dp(5));
        v.setTextColor(getColor(size >= 16 ? R.color.taku_ds_labels_primary : R.color.taku_ds_labels_tertiary));
        if (size >= 16) v.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        parent.addView(v);
        return v;
    }

    private TextView button(LinearLayout parent, String value, View.OnClickListener action) {
        var v = text(parent,value,16);
        v.setGravity(Gravity.CENTER);
        v.setMinHeight(dp(48));
        int rendered = generation;
        v.setOnClickListener(view -> {
            if (rendered == generation && view.isEnabled()) action.onClick(view);
        });
        v.setBackgroundResource(android.R.drawable.list_selector_background);
        return v;
    }

    private void toggle(LinearLayout group, String key, int title, int detail, boolean value) {
        var toggle = new Switch(this);
        toggle.setText(title);
        toggle.setTextSize(17);
        toggle.setTextColor(getColor(R.color.taku_ds_labels_primary));
        toggle.setMinHeight(dp(48));
        toggle.setChecked(value);
        toggle.setOnCheckedChangeListener((v,checked) -> {
            v.setEnabled(false);
            offset = 0;
            update("configure",new JSONObject(java.util.Map.of(key,checked)));
        });
        group.addView(toggle);
        text(group,getString(detail),14);
    }

    private void showDay(LocalDate d) {
        if (d.isAfter(LocalDate.now(zone))) return;
        date = d; offset = 0; refresh();
    }

    private void confirm(int title, String message, Runnable yes) {
        int rendered = generation;
        new AlertDialog.Builder(this).setTitle(title).setMessage(message)
                .setNegativeButton(android.R.string.cancel,null)
                .setPositiveButton(android.R.string.ok,(dialog,which) -> {
                    if (rendered == generation) yes.run();
                }).show();
    }

    private void render(JSONObject status, JSONObject page, LocalDate selected, long from, long endOfDay) {
        body.removeAllViews();
        text(body,getString(R.string.title),28);
        var controls = card();
        boolean enabled = status.optBoolean("enabled");
        toggle(controls,"enabled",R.string.track,R.string.tracking_info,enabled);
        if (!status.optBoolean("available")) {
            text(controls,getString(R.string.access),14);
            button(controls,getString(R.string.permissions),v -> startActivity(
                    getSystemService(android.location.LocationManager.class).isLocationEnabled()
                    ? new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:"+getPackageName()))
                    : new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)));
        }
        if (enabled && status.optBoolean("available")) {
            if ("waiting".equals(status.optString("signal"))) text(controls,getString(R.string.waiting),14);
            else if (status.optBoolean("approximateSignal")) text(controls,getString(R.string.weak),14);
            toggle(controls,"lookup",R.string.lookup,R.string.lookup_info,status.optBoolean("lookup"));
            int[] options = {1,7,14,30};
            String[] names = new String[options.length];
            for (int i=0;i<options.length;i++) names[i] = getString(R.string.keep,options[i]);
            int days = status.optInt("days");
            button(controls,getString(R.string.keep,days),v -> new AlertDialog.Builder(this)
                    .setItems(names,(dialog,i) -> {
                        Runnable save = () -> update("configure",new JSONObject(java.util.Map.of("days",options[i])));
                        if (options[i] < days) confirm(R.string.title,getString(R.string.shorten),save);
                        else save.run();
                    }).show());
            var strip = new LinearLayout(this);
            body.addView(strip);
            TextView back = button(strip,"‹",v -> showDay(selected.minusDays(1)));
            back.setContentDescription(getString(R.string.prev));
            back.setMinWidth(dp(52));
            String dayLabel = selected.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM));
            TextView day = button(strip,dayLabel,v -> {
                var picker = new DatePickerDialog(this,(pickerView,y,m,d) -> showDay(LocalDate.of(y,m+1,d)),
                        selected.getYear(),selected.getMonthValue()-1,selected.getDayOfMonth());
                picker.getDatePicker().setMaxDate(System.currentTimeMillis());
                picker.show();
            });
            day.setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));
            TextView next = button(strip,"›",v -> showDay(selected.plusDays(1)));
            next.setMinWidth(dp(52));
            next.setContentDescription(getString(R.string.next));
            next.setEnabled(selected.isBefore(LocalDate.now(zone)));
            if (!next.isEnabled()) next.setAlpha(0.3f);
            JSONArray items = page.optJSONArray("items");
            if (items == null || items.length() == 0) text(card(),getString(R.string.empty),15);
            else {
                for (int i=0;i<items.length();i++) visit(items.optJSONObject(i));
                if (!page.isNull("nextOffset")) button(body,getString(R.string.more),v -> {
                    offset = page.optInt("nextOffset"); refresh();
                });
                button(body,getString(R.string.day_delete),v -> confirm(R.string.day_delete,
                        getString(R.string.confirm_day, dayLabel),
                        () -> remove(java.util.Map.of("from",from,"to",endOfDay,"confirm",true))));
            }
        } else if (!enabled) text(body,getString(R.string.paused),15);
        button(body,getString(R.string.clear),v -> confirm(R.string.clear,getString(R.string.confirm),
                () -> remove(java.util.Map.of("all",true,"confirm",true))))
                .setTextColor(getColor(R.color.taku_ds_labels_destructive));
    }

    private void remove(java.util.Map<String,?> args) {
        offset = 0;
        update("delete",new JSONObject(args));
    }

    private String time(long ms) {
        var local = Instant.ofEpochMilli(ms).atZone(zone);
        return local.format(local.toLocalDate().equals(date) ? DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
                : DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT));
    }

    private void visit(JSONObject row) {
        var panel = card();
        String label = switch (row.optString("labelSource")) {
            case "user" -> row.optString("label");
            case "area" -> getString(R.string.near,row.optString("label"));
            default -> getString(R.string.unknown);
        };
        String last = time(row.optLong("lastMs"));
        String status = switch (row.optString("state")) {
            case "active" -> getString(R.string.last,last);
            case "complete" -> last;
            default -> getString(R.string.gap,last);
        };
        text(panel,label,18);
        if (row.optBoolean("approximate")) text(panel,getString(R.string.approximate),14);
        text(panel,time(row.optLong("startMs")) + " – " + status + "  ·  " +
                getString(R.string.duration,row.optLong("durationMs")/60000),14);
        panel.setOnClickListener(v -> new AlertDialog.Builder(this).setTitle(label)
                .setItems(new String[]{getString(R.string.rename),getString(R.string.delete)},(dialog,i) -> {
                    if (i == 0) rename(row);
                    else confirm(R.string.delete,getString(R.string.confirm),
                            () -> remove(java.util.Map.of("id",row.optString("id"),"confirm",true)));
                }).show());
    }

    private void rename(JSONObject row) {
        var field = new EditText(this);
        field.setHint(R.string.hint);
        field.setSingleLine();
        field.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(80)});
        if ("user".equals(row.optString("labelSource"))) field.setText(row.optString("label"));
        new AlertDialog.Builder(this).setTitle(R.string.rename).setView(field)
                .setPositiveButton(android.R.string.ok,(dialog,i) -> update("rename",
                        new JSONObject(java.util.Map.of("placeId",row.optString("placeId"),"label",field.getText().toString()))))
                .setNegativeButton(android.R.string.cancel,null).show();
    }
}
