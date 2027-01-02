// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import org.agentos.design.*;
import org.json.JSONException;
import org.json.JSONObject;
import org.taku.tryon.ui.Ui;

/** Only dialog-local input lives here. The controller remains the owner of settings and secrets. */
final class TryOnDialogs {
    private static final String ACTION_TAKU_AI_SETTINGS = "org.agentos.action.AI_SETTINGS";
    private static final String ASSISTANT_PACKAGE = "org.agentos.assistant";
    private final Activity activity;
    private final Ui ui;
    private final Runnable refresh;
    private Dialog current;

    TryOnDialogs(Activity activity, Ui ui, Runnable refresh) {
        this.activity = activity;
        this.ui = ui;
        this.refresh = refresh;
    }

    void dismiss() {
        if (current != null) current.dismiss();
        current = null;
    }

    private void show(Dialog dialog) {
        dismiss();
        current = dialog;
        dialog.show();
    }

    private void feedback(boolean ok, String message) {
        TakuToast.show(activity.getWindow().getDecorView(), ok ? TakuToastTone.SUCCESS : TakuToastTone.ERROR, message);
    }

    void openTakuSignIn() {
        Intent intent = new Intent(ACTION_TAKU_AI_SETTINGS).setPackage(ASSISTANT_PACKAGE);
        try {
            activity.startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            feedback(false, "Open Taku Settings to sign in to your Taku account.");
        }
    }

    void connectChoice(String mode) {
        connectChoice(mode, false);
    }

    void connectChoice(String mode, boolean forOutfitGeneration) {
        RealtimeCallConfiguration config = TryOnController.configuration(activity, mode);
        TakuBottomSheet sheet = new TakuBottomSheet(activity);
        TakuListGroup choices = new TakuListGroup(activity);
        if (forOutfitGeneration || config.supportsTakuAccount()) {
            choices.addRow(ui.item("Sign in to Taku account", TakuListRowType.EXTERNAL, () -> {
                sheet.dismiss();
                openTakuSignIn();
            }));
        }
        String keyProvider = forOutfitGeneration ? "lucy" : config.providerId();
        boolean hasSaved = forOutfitGeneration ? new org.taku.tryon.data.FalKeyStore(activity).hasKey() : config.hasOwnKey(activity);
        String ownLabel = forOutfitGeneration
                ? "Use my own fal API key"
                : "Use my own " + config.displayName() + " API key";
        choices.addRow(ui.item(ownLabel, TakuListRowType.NAV, () -> {
            sheet.dismiss();
            key(keyProvider, hasSaved);
        }));
        sheet.setContent("Connect try-on", choices, "Cancel");
        show(sheet);
    }

    void chooseSource(String mode) {
        RealtimeCallConfiguration config = TryOnController.configuration(activity, mode);
        if (!config.supportsTakuAccount()) {
            feedback(false, config.displayName() + " uses your own API key.");
            return;
        }
        boolean signedIn = TryOnDevkitClient.isSignedIn(activity);
        String selected = config.sourceId();
        TakuBottomSheet sheet = new TakuBottomSheet(activity);
        TakuListGroup choices = new TakuListGroup(activity);
        TakuListRow takuRow = ui.item(signedIn ? "Taku account (Signed in)" : "Taku account (Not signed in)",
                TakuListRowType.SELECT, () -> {
                    sheet.dismiss();
                    if (!"taku".equals(selected)) {
                        Bundle change = new Bundle();
                        change.putString("mode", mode);
                        change.putString("source", "taku");
                        Bundle result = TryOnController.configure(activity, change);
                        if (!result.getBoolean("ok")) feedback(false, TryOnFeedback.message(result.getString("code")));
                        refresh.run();
                    }
                    if (!signedIn) openTakuSignIn();
                });
        takuRow.setChecked("taku".equals(selected));
        choices.addRow(takuRow);

        TakuListRow byokRow = ui.item("My own API key", TakuListRowType.SELECT, () -> {
            sheet.dismiss();
            if (!"byok".equals(selected)) {
                Bundle change = new Bundle();
                change.putString("mode", mode);
                change.putString("source", "byok");
                Bundle result = TryOnController.configure(activity, change);
                if (!result.getBoolean("ok")) feedback(false, TryOnFeedback.message(result.getString("code")));
                refresh.run();
            }
            if (!config.hasOwnKey(activity)) {
                key(config.providerId(), false);
            }
        });
        byokRow.setChecked("byok".equals(selected));
        choices.addRow(byokRow);

        if (!signedIn) {
            choices.addRow(ui.item("Sign in to Taku account", TakuListRowType.EXTERNAL, () -> {
                sheet.dismiss();
                openTakuSignIn();
            }));
        }
        sheet.setContent("Connection", choices, "Cancel");
        show(sheet);
    }

    void choose(String mode, boolean region) {
        RealtimeCallConfiguration config = TryOnController.configuration(activity, mode);
        String[] labels = region ? new String[]{"Global", "China"} : new String[]{"XMax", "Lucy", "Vidu"};
        String[] ids = region ? new String[]{"global", "china"} : new String[]{"xmax", "lucy", "vidu"};
        String selected = region ? config.environment : config.providerId();
        TakuBottomSheet sheet = new TakuBottomSheet(activity);
        TakuListGroup choices = new TakuListGroup(activity);
        for (int i = 0; i < ids.length; i++) {
            String id = ids[i];
            TakuListRow choice = ui.item(labels[i], TakuListRowType.SELECT, () -> {
                sheet.dismiss();
                if (id.equals(selected)) return;
                Bundle change = new Bundle();
                change.putString("mode", mode);
                change.putString(region ? "region" : "provider", id);
                Bundle result = TryOnController.configure(activity, change);
                if (!result.getBoolean("ok")) feedback(false, TryOnFeedback.message(result.getString("code")));
                refresh.run();
            });
            choice.setChecked(id.equals(selected));
            choices.addRow(choice);
        }
        sheet.setContent(region ? "Provider region" : "Model provider", choices, "Cancel");
        show(sheet);
    }

    void key(String provider, boolean saved) {
        String name = switch (provider) {
            case "lucy" -> "Lucy provider key";
            case "xmax" -> "XMax provider key";
            case "vidu" -> "Vidu provider key";
            default -> "fal matting key";
        };
        TakuDialog dialog = new TakuDialog(activity);
        TakuTextField input = new TakuTextField(activity);
        input.setSecure(true);
        input.editText.setHint(saved ? "Enter a replacement key" : "Enter key");
        input.editText.setSaveEnabled(false);
        input.editText.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.editText.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        input.editText.setContentDescription(name);
        LinearLayout body = ui.column();
        ui.add(body, input, 0);
        if (saved) {
            TakuListRow remove = ui.item("Remove saved key", TakuListRowType.DESTRUCTIVE,
                    () -> confirmRemoval(provider, name));
            ui.add(body, remove, 4);
        }
        Runnable save = () -> {
            Bundle result = TryOnController.credential(activity, provider, input.editText.getText().toString(), false);
            if (!result.getBoolean("ok")) {
                input.setError(TryOnFeedback.message(result.getString("code")));
                return;
            }
            dialog.dismiss();
            refresh.run();
            feedback(true, "Key saved");
        };
        dialog.setContent(name, saved ? "A key is saved on this device. Enter a new key to replace it."
                : "Your key is encrypted on this device.", "Cancel", "Save", save, false, body);
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        dialog.setOnDismissListener(d -> input.editText.getText().clear());
        input.editText.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            save.run();
            return true;
        });
        show(dialog);
    }

    private void confirmRemoval(String provider, String name) {
        TakuDialog dialog = new TakuDialog(activity);
        dialog.setContent("Remove " + name + "?", "You’ll need to enter the key again to use this service.",
                "Cancel", "Remove", () -> {
                    Bundle result = TryOnController.credential(activity, provider, null, true);
                    dialog.dismiss();
                    refresh.run();
                    boolean ok = result.getBoolean("ok");
                    feedback(ok, ok ? "Key removed" : TryOnFeedback.message(result.getString("code")));
                }, true);
        show(dialog);
    }

    void diagnostics() {
        String details;
        try {
            details = VideoDiagnosticSummary.text(new JSONObject(TryOnController.diagnostics(activity).getString("json", "{}")));
        } catch (JSONException unavailable) {
            details = "Video diagnostics are unavailable.";
        }
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(ui.text(details, TakuText.BODY_16_24, ui.colors.labelsSecondary));
        TakuDialog dialog = new TakuDialog(activity);
        dialog.setContent("Video diagnostics", null, "Cancel", "Close", dialog::dismiss, false, scroll);
        dialog.cancelButton.setVisibility(View.GONE);
        show(dialog);
    }
}
