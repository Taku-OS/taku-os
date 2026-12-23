package org.agentos.notebook;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.agentos.design.TakuBottomSheet;
import org.agentos.design.TakuButton;
import org.agentos.design.TakuTextField;

/** The source sheet while its link is being written. Compiled against tests/fakes instead of Android's views. */
public final class NotebookSourceFormTest {
    private final TakuBottomSheet sheet = new TakuBottomSheet();
    private final TakuTextField link = new TakuTextField();
    private final TakuButton save = new TakuButton();
    private final List<String> sent = new ArrayList<>();
    private Consumer<String> result;

    private NotebookSourceFormTest() {
        new NotebookSourceForm(sheet, link, save, (url, done) -> { sent.add(url); result = done; });
    }

    public static void main(String[] args) {
        staysOpenAndUnchangedUntilTheResult();
        refusedLinkIsExplainedAndCanBeCorrected();
        for (Consumer<TakuBottomSheet> exit : exits()) {
            var idle = new NotebookSourceFormTest();
            exit.accept(idle.sheet);
            check(!idle.sheet.isShowing(), "Every exit works before Save");
            var refused = new NotebookSourceFormTest();
            refused.save.tap();
            refused.result.accept("Refused");
            exit.accept(refused.sheet);
            check(!refused.sheet.isShowing(), "Every exit works again after a refused link");
        }
        System.out.println("NotebookSourceFormTest: passed");
    }

    private static List<Consumer<TakuBottomSheet>> exits() {
        return List.of(sheet -> sheet.cancelButton.tap(), TakuBottomSheet::pressBack,
                TakuBottomSheet::tapOutside, TakuBottomSheet::pressEscape);
    }

    private static void staysOpenAndUnchangedUntilTheResult() {
        var form = new NotebookSourceFormTest();
        form.link.editText.type("https://example.com/a");
        form.save.tap();
        form.save.tap();
        form.link.editText.type("https://example.com/b");
        for (Consumer<TakuBottomSheet> exit : exits()) exit.accept(form.sheet);
        check(form.sent.equals(List.of("https://example.com/a")), "One Save sends one link");
        check(form.link.editText.getText().equals("https://example.com/a"), "The field keeps the link that was sent");
        check(form.sheet.isShowing(), "No exit closes the sheet before the result");
        form.result.accept(null);
        check(!form.sheet.isShowing(), "A stored link closes the sheet");
    }

    private static void refusedLinkIsExplainedAndCanBeCorrected() {
        var form = new NotebookSourceFormTest();
        form.link.editText.type("nonsense");
        form.save.tap();
        form.result.accept("Paste a link to the original post.");
        check(form.sheet.isShowing(), "A refused link keeps the sheet open");
        check("Paste a link to the original post.".equals(form.link.error), "The reason is shown at the field");
        check(form.link.editText.focusRequests == 1, "The field is focused for the correction");
        form.link.editText.type("https://example.com/a");
        form.save.tap();
        form.result.accept(null);
        check(form.sent.equals(List.of("nonsense", "https://example.com/a")), "The corrected link is sent");
        check(!form.sheet.isShowing(), "The corrected link closes the sheet");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
