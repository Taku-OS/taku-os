package org.taku.widgets;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

/** Transparent host for short native shelf actions. There is no secondary player surface. */
public final class MusicShelfActionsActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private AlertDialog activeDialog;
    private int slot = -1;
    private String selectedId = "";
    private boolean busy;
    private int request;

    @Override public void onCreate(Bundle state) {
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        super.onCreate(state);
        getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        if (state == null) handleIntent(getIntent());
        else {
            // Recreating a dialog must not repeat a share, play, or toggle command.
            slot = state.getInt("slot", -1);
            selectedId = state.getString("recordId", "");
            if (Intent.ACTION_SEND.equals(getIntent().getAction())) handleIntent(getIntent());
            else runUi(this::showEntryMenu);
        }
    }

    @Override public void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        closeDialog();
        busy = false;
        request++;
        handleIntent(intent);
    }

    @Override public void onSaveInstanceState(Bundle state) {
        state.putInt("slot", slot);
        state.putString("recordId", selectedId);
        super.onSaveInstanceState(state);
    }

    @Override public void onDestroy() {
        closeDialog();
        main.removeCallbacksAndMessages(null);
        worker.shutdown();
        super.onDestroy();
    }

    private void handleIntent(Intent intent) {
        runUi(() -> {
            slot = intent.getIntExtra("slot", -1);
            if (slot < -1 || slot > 8) throw new IllegalArgumentException("INVALID_SLOT");
            selectedId = intent.getStringExtra("recordId");
            if (selectedId == null) selectedId = "";
            if (selectedId.isEmpty() && slot >= 0) {
                JSONObject pinned = slots().optJSONObject(slot);
                if (pinned != null) selectedId = pinned.optString("id");
            }
            if (Intent.ACTION_SEND.equals(intent.getAction())) {
                MusicSource.Track track = MusicSource.sharedTrack(intent.getStringExtra(Intent.EXTRA_TEXT));
                if (track == null) throw new IllegalArgumentException("TRACK_LINK_REQUIRED");
                show(dialog().setTitle("上架 " + track.source.label + " 歌曲")
                        .setMessage(track.uri())
                        .setPositiveButton("上架", (dialog, which) -> runUi(() -> {
                            if (pinnedSlot(track.uri()) >= 0) addLink(-1, track.uri(), "");
                            else chooseSlot(-1, null, (target, expected) -> addLink(target, track.uri(), expected));
                        })).setNegativeButton("取消", null));
                return;
            }
            String action = intent.getStringExtra("action");
            if ("play".equals(action) || "toggle".equals(action) || "open".equals(action)) {
                if (slot >= 0 && selectedId.isEmpty()) throw new IllegalArgumentException("RECORD_NOT_FOUND");
                MusicShelfStore.playback(this, selectedId, action);
                finish();
            } else showEntryMenu();
        });
    }

    private void showEntryMenu() {
        if (selectedId.isEmpty()) { showAddOptions(slot, false, slot >= 0 ? "" : null); return; }
        JSONObject record = MusicShelfStore.get(this, selectedId);
        int pinned = pinnedSlot(record.optString("id"));
        if (pinned < 0) throw new IllegalStateException("SHELF_CHANGED");
        slot = pinned;
        String id = record.optString("id");
        MusicSource source = MusicSource.forPackage(record.optString("sourcePackage"));
        List<String> options = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        if (source != null) {
            options.add("在 " + source.label + " 中打开播放");
            actions.add(() -> { MusicShelfStore.playback(this, id, "open"); finish(); });
        }
        options.add("换歌");
        actions.add(() -> showAddOptions(pinned, true, id));
        options.add("下架");
        actions.add(() -> { MusicShelfStore.remove(this, pinned, id); finish(); });
        show(dialog().setTitle(record.optString("title", "唱片"))
                .setItems(options.toArray(new String[0]), (dialog, which) -> runUi(actions.get(which)))
                .setNegativeButton("取消", null));
    }

    private void showAddOptions(int preferred, boolean replace, String expectedId) {
        JSONObject snapshot = MusicShelfStore.read(this);
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        JSONArray currents = snapshot.optJSONArray("currents");
        for (int i = 0; currents != null && i < currents.length(); i++) {
            JSONObject current = currents.optJSONObject(i);
            String id = current.optString("id");
            labels.add(MusicShelfStore.source(current).label + " 当前歌曲 · " + current.optString("title"));
            actions.add(() -> chooseSlot(preferred, expectedId,
                    (target, expected) -> pinned(MusicShelfStore.pin(this, target, id, expected))));
        }
        JSONArray queue = snapshot.optJSONArray("queue");
        if (queue != null && !unpinned(queue).isEmpty()) {
            labels.add("从当前队列选择");
            actions.add(() -> showRecords("当前队列", queue, preferred, expectedId));
        }
        JSONArray history = new JSONArray();
        JSONArray known = snapshot.optJSONArray("known");
        if (known != null) for (int i = 0; i < known.length(); i++) {
            JSONObject record = known.optJSONObject(i);
            if (record != null && record.optBoolean("everPinned")) history.put(record);
        }
        if (!unpinned(history).isEmpty()) {
            labels.add("重新上架");
            actions.add(() -> showRecords("重新上架", history, preferred, expectedId));
        }
        // An external share intent cannot carry this dialog's replacement target back to us.
        // Keep that route in Add; an explicit swap uses current/queue/history or a pasted link.
        if (!replace) {
            labels.add("从音乐 App 分享歌曲");
            actions.add(this::showShareGuide);
        }
        labels.add("粘贴歌曲链接");
        actions.add(() -> promptLink(preferred, expectedId));
        show(dialog().setTitle(replace ? "换歌" : "上架")
            .setItems(labels.toArray(new String[0]), (dialog, which) -> runUi(actions.get(which)))
            .setNegativeButton("取消", null));
    }

    private void showShareGuide() {
        MusicSource[] sources = MusicSource.values();
        String[] labels = new String[sources.length];
        for (int i = 0; i < sources.length; i++) labels[i] = sources[i].label;
        show(dialog().setTitle("选择 App，分享单曲到 Now playing")
                .setItems(labels, (dialog, which) -> runUi(() -> {
                    MusicShelfStore.openApp(this, sources[which]);
                    finish();
                })).setNegativeButton("取消", null));
    }

    private void showRecords(String title, JSONArray records, int preferred, String expectedId) {
        List<JSONObject> choices = unpinned(records);
        if (choices.isEmpty()) { toast("这里的歌曲都已上架"); finish(); return; }
        String[] labels = new String[choices.size()];
        for (int i = 0; i < labels.length; i++) {
            JSONObject record = choices.get(i);
            MusicSource source = MusicSource.forPackage(record.optString("sourcePackage"));
            labels[i] = (source == null ? "" : source.label + " · ") + record.optString("title", "歌曲")
                + (record.optString("artist").isEmpty() ? "" : " · " + record.optString("artist"));
        }
        show(dialog().setTitle(title).setItems(labels, (dialog, which) -> runUi(() -> {
            String id = choices.get(which).optString("id");
            chooseSlot(preferred, expectedId, (target, expected) -> pinned(MusicShelfStore.pin(this, target, id, expected)));
        })).setNegativeButton("取消", null));
    }

    private void promptLink(int preferred, String expectedId) {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setHint("Spotify 或 YouTube 单曲链接");
        int padding = Math.round(20 * getResources().getDisplayMetrics().density);
        input.setPadding(padding, padding / 2, padding, padding / 2);
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        ClipData data = clipboard == null ? null : clipboard.getPrimaryClip();
        if (data != null && data.getItemCount() > 0) {
            CharSequence text = data.getItemAt(0).coerceToText(this);
            if (text != null && MusicSource.sharedTrack(text.toString()) != null) input.setText(text);
        }
        show(dialog().setTitle("歌曲链接").setView(input)
            .setPositiveButton("上架", (dialog, which) -> runUi(() ->
                chooseSlot(preferred, expectedId, (target, expected) -> addLink(target, input.getText().toString(), expected))))
            .setNegativeButton("取消", null));
    }

    private interface SlotAction { void run(int target, String expectedId); }

    private void chooseSlot(int preferred, String expectedId, SlotAction action) {
        if (preferred >= 0 && preferred < 9 && expectedId != null) {
            // Keep the expectation captured by the displayed menu, even if the slot changed meanwhile.
            runUi(() -> action.run(preferred, expectedId)); return;
        }
        JSONArray records = slots();
        if (preferred >= 0 && preferred < 9 && records.optJSONObject(preferred) == null) {
            runUi(() -> action.run(preferred, "")); return;
        }
        for (int i = 0; i < 9; i++) if (records.optJSONObject(i) == null) {
            final int at = i;
            runUi(() -> action.run(at, "")); return;
        }
        String[] labels = new String[9];
        String[] expectedIds = new String[9];
        for (int i = 0; i < 9; i++) {
            JSONObject record = records.optJSONObject(i);
            labels[i] = (i + 1) + " · " + (record == null ? "空位" : record.optString("title", "歌曲"));
            expectedIds[i] = record == null ? "" : record.optString("id");
        }
        show(dialog().setTitle("选择替换位置")
            .setItems(labels, (dialog, which) -> runUi(() -> action.run(which, expectedIds[which])))
            .setNegativeButton("取消", null));
    }

    private JSONArray slots() {
        return MusicShelfStore.slots(this);
    }

    private int pinnedSlot(String id) {
        if (id == null || id.isEmpty()) return -1;
        JSONArray records = slots();
        for (int i = 0; i < records.length(); i++) {
            JSONObject record = records.optJSONObject(i);
            if (record != null && id.equals(record.optString("id"))) return i;
        }
        return -1;
    }

    private List<JSONObject> unpinned(JSONArray records) {
        List<JSONObject> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (records == null) return result;
        JSONArray pinned = slots();
        Set<String> pinnedIds = new HashSet<>();
        for (int i = 0; i < pinned.length(); i++) {
            JSONObject record = pinned.optJSONObject(i);
            if (record != null) pinnedIds.add(record.optString("id"));
        }
        for (int i = 0; i < records.length(); i++) {
            JSONObject record = records.optJSONObject(i);
            if (record == null) continue;
            String id = record.optString("id");
            if (!id.isEmpty() && seen.add(id) && !pinnedIds.contains(id)) result.add(record);
        }
        return result;
    }

    private void addLink(int target, String link, String expectedId) {
        busy = true;
        final int generation = request;
        worker.execute(() -> {
            try {
                JSONObject record = MusicShelfStore.addLink(this, target, link, expectedId);
                main.post(() -> {
                    if (isFinishing() || isDestroyed() || generation != request) return;
                    busy = false;
                    pinned(record);
                });
            } catch (RuntimeException error) {
                main.post(() -> {
                    if (!isFinishing() && !isDestroyed() && generation == request) showError(error);
                });
            }
        });
    }

    private void pinned(JSONObject record) {
        slot = record.optInt("slot", slot);
        selectedId = record.optString("id");
        toast("already-pinned".equals(record.optString("status")) ? "这首歌已在架上" : "已上架");
        finish();
    }

    private AlertDialog.Builder dialog() {
        return new AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert);
    }

    private void show(AlertDialog.Builder builder) {
        AlertDialog previous = activeDialog;
        AlertDialog next = builder.create();
        activeDialog = next;
        next.setOnCancelListener(dialog -> finish());
        next.setOnDismissListener(dialog -> {
            if (activeDialog == next && !busy && !isFinishing()) finish();
        });
        if (previous != null) previous.dismiss();
        next.show();
    }

    private void closeDialog() {
        AlertDialog previous = activeDialog;
        activeDialog = null;
        if (previous != null) previous.dismiss();
    }

    private void runUi(Runnable action) {
        try { action.run(); }
        catch (RuntimeException error) { showError(error); }
    }

    private void toast(String text) { Toast.makeText(this, text, Toast.LENGTH_SHORT).show(); }

    private void showError(RuntimeException error) {
        String message = error.getMessage();
        if (message == null || message.isBlank()) message = "音乐来源暂不可用";
        else if (message.contains("NO_MEDIA_SESSION")) message = "请先在 Spotify 或 YouTube Music 播放一首歌";
        else if (message.contains("TRACK_LINK_REQUIRED")) message = "请使用 Spotify 或 YouTube 的单曲链接";
        else if (message.contains("UNSUPPORTED_SOURCE")) message = "这首歌的来源暂不支持";
        else if (message.contains("SHELF_CHANGED")) message = "唱片架已更新，请重新选择";
        else if (message.contains("SHELF_FULL")) message = "唱片架已满，请先下架一首";
        else if (message.contains("RECORD_NOT_FOUND")) message = "这首歌暂不可用，请重新上架";
        else if (message.contains("INVALID_SLOT")) message = "唱片位置无效，请重试";
        else if (message.contains("STATE_READ_FAILED")) message = "唱片架暂不可用，请重试";
        else if (message.contains("STATE_WRITE_FAILED") || message.contains("ART_WRITE_FAILED")) message = "保存失败，请重试";
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        finish();
    }
}
