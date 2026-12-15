package org.agentos.lab;

import android.content.ClipData;
import android.content.ClipDescription;
import android.os.PersistableBundle;
import java.lang.reflect.*;
import java.util.Objects;
import java.util.UUID;

/** Run only on a focused disposable Chrome textarea, never an account/generation page.
 * The caller must already have the same clipboard grant as the production broker.
 */
public final class PhoneWebInputAcceptanceProbe {
    public static void main(String[] args) throws Exception {
        int display = Integer.parseInt(args[0]);
        if (display <= 0) throw new IllegalArgumentException("Dedicated display required");
        Class<?> contract = Class.forName("org.agentos.lab.PhoneTextInput$Clipboard");
        Constructor<?> constructor = contract.getDeclaredConstructor(int.class); constructor.setAccessible(true);
        Object clipboard = constructor.newInstance(0);
        Method describe = contract.getDeclaredMethod("descriptionForBorrow"); describe.setAccessible(true);
        Method read = contract.getDeclaredMethod("content"); read.setAccessible(true);
        Method write = contract.getDeclaredMethod("write", ClipData.class); write.setAccessible(true);
        ClipDescription before = (ClipDescription) describe.invoke(clipboard);
        if (before != null && (before.getMimeTypeCount() != 1 || !before.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN)
                || before.getExtras() != null && before.getExtras().getBoolean(ClipDescription.EXTRA_IS_SENSITIVE)))
            throw new IllegalStateException("Existing clipboard protected; leave it unchanged");
        ClipData saved = (ClipData) read.invoke(clipboard);
        if (saved != null && (saved.getItemCount() != 1 || saved.getItemAt(0).getText() == null
                || saved.getItemAt(0).getUri() != null || saved.getItemAt(0).getIntent() != null
                || saved.getItemAt(0).getHtmlText() != null)) throw new IllegalStateException("Existing clipboard protected");
        String label = "taku-web-verification-" + UUID.randomUUID();
        ClipData sentinel = ClipData.newPlainText(label, "Synthetic clipboard sentinel");
        try {
            write.invoke(clipboard, sentinel);
            PhoneTextInput.enterWeb(display, 0, "后台 Chrome 中文 🌱\nUnicode acceptance");
            ClipData restored = (ClipData) read.invoke(clipboard);
            if (restored == null || !label.contentEquals(restored.getDescription().getLabel())
                    || !"Synthetic clipboard sentinel".contentEquals(restored.getItemAt(0).getText()))
                throw new AssertionError("Clipboard not restored after successful paste");
            System.out.println("PASS Unicode paste and clipboard restoration");
            PersistableBundle sensitive = new PersistableBundle();
            sensitive.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            sentinel.getDescription().setExtras(sensitive);
            write.invoke(clipboard, sentinel);
            try { PhoneTextInput.enterWeb(display, 0, "MUST NOT BE INSERTED"); throw new AssertionError("Sensitive clipboard accepted"); }
            catch (java.io.IOException expected) {
                if (!expected.getMessage().contains("WEB_CLIPBOARD_PROTECTED")) throw expected;
            }
            restored = (ClipData) read.invoke(clipboard);
            if (restored == null || !label.contentEquals(restored.getDescription().getLabel())
                    || !restored.getDescription().getExtras().getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
                throw new AssertionError("Protected clipboard changed");
            System.out.println("PASS protected clipboard rejected and unchanged");
            try { PhoneTextInput.enterWeb(0, 0, "MUST NOT BE INSERTED"); throw new AssertionError("Display zero accepted"); }
            catch (java.io.IOException expected) {
                if (!expected.getMessage().contains("INVALID_INPUT")) throw expected;
            }
            System.out.println("PASS display zero rejected");
        } finally {
            ClipDescription current = (ClipDescription) describe.invoke(clipboard);
            if (current != null && Objects.equals(label, Objects.toString(current.getLabel(), ""))) write.invoke(clipboard, saved);
        }
    }
}
