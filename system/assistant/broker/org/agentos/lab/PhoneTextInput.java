package org.agentos.lab;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.AppOpsManager;
import android.app.UiAutomation;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.pm.PackageManager;
import android.os.*;
import android.os.Process;
import android.system.Os;
import android.view.accessibility.*;
import android.util.SparseArray;
import java.io.*;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Display-scoped Unicode input. A bounded helper isolates framework accessibility failures. */
public final class PhoneTextInput {
    // Android permits one UiAutomation connection; screens remain independent while
    // this short input helper (and foreground draft helper) takes the shared lock.
    static final java.util.concurrent.locks.ReentrantLock AUTOMATION_LOCK=new java.util.concurrent.locks.ReentrantLock();
    static void enter(int display, String text) throws Exception {
        enter(display, -1, text);
    }

    static void enterWeb(int display, int user, String text) throws Exception {
        if (user < 0 || text.isEmpty()) throw new IOException("INVALID_WEB_INPUT");
        enter(display, user, text);
    }

    private static void enter(int display, int webUser, String text) throws Exception {
        AUTOMATION_LOCK.lockInterruptibly();
        try {if(Thread.currentThread().isInterrupted())throw new InterruptedException();enterLocked(display,webUser,text);}
        finally {AUTOMATION_LOCK.unlock();}
    }
    private static void enterLocked(int display, int webUser, String text) throws Exception {
        ProcessBuilder builder;
        if (webUser >= 0) {
            // Only the isolated helper domain receives callbacks from untrusted apps.
            builder = new ProcessBuilder("/system_ext/bin/taku-web-input");
        } else {
            builder = new ProcessBuilder("/system/bin/app_process", "/system/bin", PhoneTextInput.class.getName());
            builder.environment().put("CLASSPATH", System.getProperty("java.class.path"));
        }
        java.lang.Process helper = builder.redirectErrorStream(true).start();
        OutputStream input = helper.getOutputStream();
        try {
            input.write(new JSONObject().put("displayId", display).put("webUser", webUser)
                    .put("text", text).toString().getBytes(StandardCharsets.UTF_8));
            if (webUser >= 0) {
                input.write('\n');
                input.flush();
            } else input.close();
            if (!helper.waitFor(15, TimeUnit.SECONDS)) throw new IOException("The Unicode input helper timed out and was terminated");
            String result;
            try (InputStream output = helper.getInputStream()) {
                result = new String(output.readNBytes(4096), StandardCharsets.UTF_8).trim();
            }
            if (helper.exitValue() != 0 || !result.equals("OK")) throw new IOException("The Unicode input helper failed (" + (result.matches("ERROR: [A-Z_]+") ? result.substring(7) : "FRAMEWORK_ERROR") + "). Focus the background screen input field again");
        } finally {
            boolean interrupted=Thread.interrupted();
            try {
                try { input.close(); } catch (IOException ignored) { }
                // EOF cancels the web helper, giving it time to return the borrowed clipboard.
                if (webUser >= 0 && helper.isAlive()) {
                    long cleanupDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (helper.isAlive() && System.nanoTime() < cleanupDeadline) {
                        try { helper.waitFor(Math.max(1, cleanupDeadline - System.nanoTime()), TimeUnit.NANOSECONDS); }
                        catch (InterruptedException cancelled) { interrupted = true; }
                    }
                }
                if(helper.isAlive())helper.destroyForcibly();
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(1);
                while(helper.isAlive()&&System.nanoTime()<deadline)try{helper.waitFor(Math.max(1,deadline-System.nanoTime()),TimeUnit.NANOSECONDS);}catch(InterruptedException ignored){interrupted=true;}
                if(helper.isAlive())throw new IOException("TEXT_HELPER_EXIT_UNVERIFIED");
            }finally{if(interrupted)Thread.currentThread().interrupt();}
        }
    }

    public static void main(String[] args) {
        int exit = 1;
        try {
            // AccessibilityInteractionClient needs a main Looper even when callbacks use a HandlerThread.
            Looper.prepareMainLooper();
            boolean web = args.length == 1 && "web".equals(args[0]);
            byte[] bytes = web ? readWebRequest() : System.in.readNBytes(32769);
            if (bytes.length > 32768) throw new IOException("Input limit");
            JSONObject request = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            int display = request.getInt("displayId");
            int webUser = request.optInt("webUser", -1);
            String text = request.getString("text");
            if (display <= 0 || text.length() > 4000) throw new IOException("INVALID_INPUT");
            if (web != (webUser >= 0)) throw new IOException("INVALID_WEB_INPUT");
            if (web) {
                // Older development brokers run as root. The confined broker already runs as system.
                if (Process.myUid() == Process.ROOT_UID) Os.setuid(Process.SHELL_UID);
                Thread requestThread = Thread.currentThread();
                Thread cancellation = new Thread(() -> {
                    try { System.in.read(); } catch (IOException ignored) { }
                    requestThread.interrupt();
                }, "phone-web-input-cancellation");
                cancellation.setDaemon(true);
                cancellation.start();
            }
            enterWindow(display, webUser, text);
            System.out.println("OK");
            exit = 0;
        } catch (Exception error) {
            System.out.println("ERROR: " + (error.getMessage() != null && error.getMessage().matches("[A-Z_]+") ? error.getMessage() : "FRAMEWORK_ERROR"));
        }
        System.exit(exit);
    }

    private static byte[] readWebRequest() throws IOException {
        var request = new ByteArrayOutputStream();
        while (request.size() <= 32768) {
            int next = System.in.read();
            if (next == '\n') return request.toByteArray();
            if (next < 0) break;
            request.write(next);
        }
        throw new IOException("INVALID_WEB_INPUT");
    }

    private static void enterWindow(int display, int webUser, String text) throws Exception {
        HandlerThread callbacks = new HandlerThread("phone-unicode-input");
        callbacks.start();
        UiAutomation automation = null;
        try {
            Class<?> binder = Class.forName("android.app.IUiAutomationConnection");
            Object connection = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance();
            java.lang.reflect.Constructor<UiAutomation> constructor = UiAutomation.class.getDeclaredConstructor(Looper.class, binder);
            constructor.setAccessible(true);
            automation = constructor.newInstance(callbacks.getLooper(), connection);
            UiAutomation.class.getMethod("connect", int.class).invoke(automation, 1);
            AccessibilityServiceInfo service = automation.getServiceInfo();
            service.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
            automation.setServiceInfo(service);
            // Let newly connected application accessibility clients publish their windows.
            try { automation.waitForIdle(100, 1500); } catch (java.util.concurrent.TimeoutException ignored) {}
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            String failure = "NO_BACKGROUND_WINDOW";
            while (System.nanoTime() < deadline) {
                try { UiAutomation.class.getMethod("clearCache").invoke(automation); } catch (Exception ignored) {}
                SparseArray<List<AccessibilityWindowInfo>> windows = automation.getWindowsOnAllDisplays();
                List<AccessibilityWindowInfo> owned = windows.get(display);
                if (owned != null) {
                    AccessibilityNodeInfo node;
                    try { node = find(display, owned, webUser >= 0); }
                    catch (IOException error) {
                        if (!"BACKGROUND_WINDOW_UNAVAILABLE".equals(error.getMessage())) throw error;
                        failure = error.getMessage();
                        Thread.sleep(150);
                        continue;
                    }
                    if (node == null) { failure = webUser >= 0 ? "NO_FOCUSED_WEB_EDITOR" : "NO_BACKGROUND_INPUT"; Thread.sleep(150); continue; }
                    if (webUser >= 0) {
                        pasteWebText(node, webUser, text);
                        return;
                    }
                    Bundle values = new Bundle();
                    values.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
                    // ACTION_SET_TEXT does not require changing input focus or the foreground display.
                    if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, values))
                        throw new IOException("TEXT_ACTION_REJECTED");
                    long readbackDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                    do {
                        if (node.refresh() && text.contentEquals(node.getText() == null ? "" : node.getText())) return;
                        Thread.sleep(50);
                    } while (System.nanoTime() < readbackDeadline);
                    throw new IOException("TEXT_READBACK_MISMATCH");
                }
                Thread.sleep(150);
            }
            throw new IOException(failure);
        } finally {
            if (automation != null) try { UiAutomation.class.getMethod("disconnect").invoke(automation); } catch (Exception ignored) {}
            callbacks.quitSafely();
        }
    }

    private static AccessibilityNodeInfo find(int display, List<AccessibilityWindowInfo> windows, boolean web) throws IOException {
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        Set<AccessibilityNodeInfo> seen = new HashSet<>();
        for (AccessibilityWindowInfo window : windows) {
            if (window.getDisplayId() != display || window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
            AccessibilityNodeInfo root = window.getRoot();
            // Do not guess a unique editor when another application window cannot be inspected.
            // A denied or unavailable callback may leave even the focused root null.
            // Skipping unknown roots or pasting globally would break display isolation.
            if (root == null) throw new IOException("BACKGROUND_WINDOW_UNAVAILABLE");
            queue.add(root);
        }
        // The field with input focus is the target: ask each window for it before walking the whole
        // tree, which on a large native screen (a search page with long result lists, screens kept
        // behind it) passes any fixed node cap. One focus per window keeps the ambiguity rule.
        AccessibilityNodeInfo focusedField = null;
        int focusedFields = 0;
        for (AccessibilityNodeInfo root : queue) {
            AccessibilityNodeInfo focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (focus != null && focus.isFocused() && usable(focus, web)) { focusedField = focus; focusedFields++; }
        }
        if (focusedFields == 1) return focusedField;
        if (focusedFields > 1) throw new IOException("AMBIGUOUS_BACKGROUND_INPUT");
        AccessibilityNodeInfo singleEditable = null, focused = null;
        int editableCount = 0, focusedCount = 0;
        while (!queue.isEmpty()) {
            AccessibilityNodeInfo node = queue.removeFirst();
            if (!seen.add(node)) continue;
            if (seen.size() > MAX_NODES) throw new IOException("BACKGROUND_INPUT_TREE_LIMIT");
            if (usable(node, web)) {
                if (node.isFocused()) { focused = node; focusedCount++; }
                singleEditable = node; editableCount++;
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) queue.add(child);
            }
        }
        if (focusedCount == 1) return focused;
        if (focusedCount > 1 || editableCount > 1) throw new IOException("AMBIGUOUS_BACKGROUND_INPUT");
        return !web && editableCount == 1 ? singleEditable : null;
    }

    /** At most this many nodes are walked to find an unfocused field; a focused one is found without walking. */
    static final int MAX_NODES = 2000;

    private static boolean usable(AccessibilityNodeInfo node, boolean web) {
        return node.isEditable() && node.isVisibleToUser() && node.isEnabled()
                && (!web || node.isFocused() && !node.isPassword() && isWebEditor(node));
    }

    private static boolean isWebEditor(AccessibilityNodeInfo node) {
        for (int depth = 0; node != null && depth < 64; depth++, node = node.getParent()) {
            if ("android.webkit.WebView".contentEquals(node.getClassName() == null ? "" : node.getClassName())) return true;
        }
        return false;
    }

    private static void pasteWebText(AccessibilityNodeInfo node, int user, String text) throws Exception {
        // Android can mirror clipboard writes into associated profiles. Do not borrow it there.
        var users = Class.forName("android.os.IUserManager");
        int[] profiles = (int[]) users.getMethod("getProfileIds", int.class, boolean.class)
                .invoke(systemService("user", users), user, false);
        if (profiles.length != 1 || profiles[0] != user) throw new IOException("WEB_CLIPBOARD_SHARED_PROFILE");
        Clipboard clipboard = new Clipboard(user);
        ClipDescription before = clipboard.descriptionForBorrow();
        ClipData saved = null;
        if (before != null) {
            if (before.getMimeTypeCount() != 1 || !before.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN)
                    || before.getExtras() != null && before.getExtras().getBoolean(ClipDescription.EXTRA_IS_SENSITIVE)) {
                throw new IOException("WEB_CLIPBOARD_PROTECTED");
            }
            saved = clipboard.content();
            if (saved == null || saved.getItemCount() != 1 || !sameClip(before, saved.getDescription())) {
                throw new IOException("WEB_CLIPBOARD_CHANGED");
            }
            ClipData.Item item = saved.getItemAt(0);
            if (item.getText() == null || item.getHtmlText() != null || item.getUri() != null || item.getIntent() != null) {
                throw new IOException("WEB_CLIPBOARD_PROTECTED");
            }
        }
        String label = "Taku web input " + UUID.randomUUID();
        ClipData temporary = ClipData.newPlainText(label, text);
        PersistableBundle extras = new PersistableBundle();
        extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
        temporary.getDescription().setExtras(extras);
        if (!sameClip(before, clipboard.descriptionForBorrow())) throw new IOException("WEB_CLIPBOARD_CHANGED");
        if (Thread.currentThread().isInterrupted()) throw new IOException("WEB_INPUT_CANCELLED");
        try {
            clipboard.write(temporary);
            if (!node.refresh() || !node.isFocused() || !node.isEditable() || node.isPassword()) {
                throw new IOException("NO_FOCUSED_WEB_EDITOR");
            }
            if (Thread.currentThread().isInterrupted()) throw new IOException("WEB_INPUT_CANCELLED");
            String previous = Objects.toString(node.getText(), "");
            if (!ownsClipboard(label, clipboard.description())) throw new IOException("WEB_CLIPBOARD_CHANGED");
            if (!node.performAction(AccessibilityNodeInfo.ACTION_PASTE)) throw new IOException("WEB_PASTE_REJECTED");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            do {
                String after = node.refresh() ? Objects.toString(node.getText(), "") : "";
                if (!after.equals(previous) && after.contains(text)) return;
                Thread.sleep(50);
            } while (System.nanoTime() < deadline);
            throw new IOException("WEB_PASTE_READBACK_MISMATCH");
        } finally {
            if (ownsClipboard(label, clipboard.description())) clipboard.write(saved);
        }
    }

    private static boolean ownsClipboard(String label, ClipDescription description) {
        return description != null && label.equals(Objects.toString(description.getLabel(), ""));
    }

    private static boolean sameClip(ClipDescription first, ClipDescription second) {
        if (first == null || second == null) return first == second;
        return first.getTimestamp() == second.getTimestamp() && Objects.equals(
                Objects.toString(first.getLabel(), null), Objects.toString(second.getLabel(), null));
    }

    private static Object systemService(String name, Class<?> contract) throws ReflectiveOperationException {
        var serviceManager = Class.forName("android.os.ServiceManager");
        var binder = serviceManager.getMethod("getService", String.class).invoke(null, name);
        return Class.forName(contract.getName() + "$Stub").getMethod("asInterface", IBinder.class).invoke(null, binder);
    }

    private static final class Clipboard {
        private static final Class<?>[] CALLER_TYPES = {String.class, String.class, int.class, int.class};
        private static final String BACKGROUND_PERMISSION = "android.permission.READ_CLIPBOARD_IN_BACKGROUND";
        private final String callingPackage;
        private final int user;
        private final Object[] caller;
        private final Object remote;
        private final Method describe;
        private final Method read;
        private final Method set;
        private final Method clear;

        Clipboard(int user) throws Exception {
            this.user = user;
            callingPackage = switch (Process.myUid()) {
                // "android" does not request READ_CLIPBOARD_IN_BACKGROUND. Attribute
                // this system-UID helper to our signed assistant, which does; retain
                // all permission/app-op/unlock and clipboard restoration checks below.
                case Process.SYSTEM_UID -> "org.agentos.assistant";
                case Process.SHELL_UID -> "com.android.shell";
                default -> throw new IOException("WEB_CLIPBOARD_CALLER_UNSUPPORTED");
            };
            caller = new Object[]{callingPackage, null, user, 0};
            var contract = Class.forName("android.content.IClipboard");
            remote = systemService("clipboard", contract);
            describe = contract.getMethod("getPrimaryClipDescription", CALLER_TYPES);
            read = contract.getMethod("getPrimaryClip", CALLER_TYPES);
            set = contract.getMethod("setPrimaryClip", ClipData.class, String.class, String.class, int.class, int.class);
            clear = contract.getMethod("clearPrimaryClip", CALLER_TYPES);
        }

        // ClipboardService returns null both for an empty clipboard and for a denied read. Verify the
        // background permission, read app-op and unlock state before borrowing an apparently empty one.
        ClipDescription descriptionForBorrow() throws Exception {
            requireReadable();
            ClipDescription description = description();
            if (description == null) requireReadable();
            return description;
        }

        private void requireReadable() throws IOException {
            try {
                var packages = Class.forName("android.content.pm.IPackageManager");
                Object packageService = systemService("package", packages);
                int permission = (int) packages.getMethod("checkPermission", String.class, String.class, int.class)
                        .invoke(packageService, BACKGROUND_PERMISSION, callingPackage, user);
                if (permission != PackageManager.PERMISSION_GRANTED) throw new IOException("WEB_CLIPBOARD_UNAVAILABLE");
                int uid = (int) packages.getMethod("getPackageUid", String.class, long.class, int.class)
                        .invoke(packageService, callingPackage, 0L, user);
                if (uid < 0) throw new IOException("WEB_CLIPBOARD_UNAVAILABLE");
                var appOps = Class.forName("com.android.internal.app.IAppOpsService");
                int readOp = AppOpsManager.class.getField("OP_READ_CLIPBOARD").getInt(null);
                int mode = (int) appOps.getMethod("checkOperation", int.class, int.class, String.class)
                        .invoke(systemService("appops", appOps), readOp, uid, callingPackage);
                var trust = Class.forName("android.app.trust.ITrustManager");
                boolean locked = (boolean) trust.getMethod("isDeviceLocked", int.class, int.class)
                        .invoke(systemService("trust", trust), user, 0);
                if (mode != AppOpsManager.MODE_ALLOWED || locked) throw new IOException("WEB_CLIPBOARD_UNAVAILABLE");
            } catch (ReflectiveOperationException | SecurityException unavailable) {
                throw new IOException("WEB_CLIPBOARD_UNAVAILABLE", unavailable);
            }
        }

        ClipDescription description() throws Exception { return (ClipDescription) describe.invoke(remote, caller); }
        ClipData content() throws Exception { return (ClipData) read.invoke(remote, caller); }
        void write(ClipData clip) throws Exception {
            if (clip == null) clear.invoke(remote, caller);
            else set.invoke(remote, clip, caller[0], caller[1], caller[2], caller[3]);
        }
    }
}
