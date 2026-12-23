package org.agentos.notebook;

import android.view.WindowInsets;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.agentos.design.TakuBottomSheet;
import org.agentos.design.TakuButton;
import org.agentos.design.TakuTextField;

/**
 * Saves the link typed into the source sheet. From Save until the result arrives the sheet stays open and
 * unchanged, so a refused link is always explained next to the text that was sent.
 */
final class NotebookSourceForm {
    private final TakuBottomSheet sheet;
    private final TakuTextField link;
    private final TakuButton save;

    /** {@code attach} stores a link, then reports null or the message to show at the field, on the main thread. */
    NotebookSourceForm(TakuBottomSheet sheet, TakuTextField link, TakuButton save,
            BiConsumer<String, Consumer<String>> attach) {
        this.sheet = sheet;
        this.link = link;
        this.save = save;
        save.setOnClickListener(view -> {
            setBusy(true);
            attach.accept(link.editText.getText().toString(), this::finish);
        });
    }

    private void finish(String error) {
        if (error == null) {
            sheet.dismiss();
            return;
        }
        setBusy(false);
        link.setError(error);
        link.editText.requestFocus();
        // Disabling the field closed its keyboard.
        var insets = link.editText.getWindowInsetsController();
        if (insets != null) insets.show(WindowInsets.Type.ime());
    }

    private void setBusy(boolean busy) {
        link.setEnabled(!busy);
        save.setEnabled(!busy);
        sheet.cancelButton.setEnabled(!busy);
        sheet.setCancelable(!busy);
        // Also needed for the Escape key, which closes even a non-cancelable dialog that allows outside taps.
        sheet.setCanceledOnTouchOutside(!busy);
    }
}
