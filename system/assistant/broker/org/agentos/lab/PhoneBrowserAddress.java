package org.agentos.lab;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.UiAutomation;
import android.os.HandlerThread;
import android.os.Looper;
import android.system.Os;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Reads the native Chrome toolbar on a held execution display. */
public final class PhoneBrowserAddress {
    static final String CHROME = "com.android.chrome";
    private static final String URL_BAR = CHROME + ":id/url_bar";
    private static final String SUCCESS = "TAKU_WEB_ADDRESS:";
    private static final String FAILURE = "TAKU_WEB_ADDRESS_ERROR:";

    static String read(int display, String origin) throws Exception {
        if (display <= 0) throw new IOException("URL_REQUIRES_BACKGROUND_SCREEN");
        ProcessBuilder builder = new ProcessBuilder("/system/bin/app_process", "/system/bin",
                PhoneBrowserAddress.class.getName(), Integer.toString(display), origin);
        builder.environment().put("CLASSPATH", System.getProperty("java.class.path"));
        builder.redirectError(new File("/dev/null"));
        Process helper = builder.start();
        try {
            if (!helper.waitFor(10, TimeUnit.SECONDS)) throw new IOException("BROWSER_ADDRESS_TIMEOUT");
            String result;
            try (InputStream output = helper.getInputStream()) {
                result = new String(output.readNBytes(16800), StandardCharsets.UTF_8).stripTrailing();
            }
            if (helper.exitValue() == 0 && result.startsWith(SUCCESS))
                return readAddress(result.substring(SUCCESS.length()), false, -1, -1, expectedOrigin(origin));
            if (result.startsWith(FAILURE) && result.substring(FAILURE.length()).matches("[A-Z_]+"))
                throw new IOException(result.substring(FAILURE.length()));
            throw new IOException("BROWSER_ADDRESS_UNAVAILABLE");
        } finally {
            if (helper.isAlive()) {
                helper.destroyForcibly();
                boolean interrupted = Thread.interrupted();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                try {
                    while (helper.isAlive() && System.nanoTime() < deadline) {
                        try { helper.waitFor(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS); }
                        catch (InterruptedException cancelled) { interrupted = true; }
                    }
                } finally {
                    if (interrupted) Thread.currentThread().interrupt();
                }
                if (helper.isAlive()) throw new IOException("BROWSER_ADDRESS_HELPER_EXIT_UNVERIFIED");
            }
        }
    }

    public static void main(String[] args) {
        int exit = 1;
        try {
            if (args.length != 2) throw new IOException("INVALID_EXPECTED_ORIGIN");
            int display = Integer.parseInt(args[0]);
            if (display <= 0) throw new IOException("URL_REQUIRES_BACKGROUND_SCREEN");
            URI origin = expectedOrigin(args[1]);
            if (android.os.Process.myUid() == 0) Os.setuid(2000);
            Looper.prepareMainLooper();
            System.out.println(SUCCESS + observeToolbar(display, origin));
            exit = 0;
        } catch (Exception error) {
            String code = error.getMessage();
            System.out.println(FAILURE + (code != null && code.matches("[A-Z_]+") ? code : "BROWSER_ADDRESS_UNAVAILABLE"));
        }
        System.exit(exit);
    }

    private static String observeToolbar(int display, URI origin) throws Exception {
        HandlerThread callbacks = new HandlerThread("phone-browser-address");
        callbacks.start();
        UiAutomation automation = null;
        try {
            Class<?> binder = Class.forName("android.app.IUiAutomationConnection");
            Object connection = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance();
            var constructor = UiAutomation.class.getDeclaredConstructor(Looper.class, binder);
            constructor.setAccessible(true);
            automation = constructor.newInstance(callbacks.getLooper(), connection);
            UiAutomation.class.getMethod("connect", int.class).invoke(automation, 1);
            AccessibilityServiceInfo service = automation.getServiceInfo();
            service.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
            automation.setServiceInfo(service);
            // Fresh accessibility clients may need a frame to publish their windows.
            try { automation.waitForIdle(100, 1500); }
            catch (java.util.concurrent.TimeoutException ignored) { }
            List<AccessibilityWindowInfo> windows = automation.getWindowsOnAllDisplays().get(display);
            if (windows == null) throw new IOException("BROWSER_ADDRESS_NOT_VISIBLE");
            try {
                AccessibilityWindowInfo top = null;
                for (AccessibilityWindowInfo window : windows) {
                    if (window.getDisplayId() == display && window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION
                            && (top == null || window.getLayer() > top.getLayer())) top = window;
                }
                if (top == null || top.isInPictureInPictureMode()) throw new IOException("BROWSER_ADDRESS_NOT_VISIBLE");
                for (AccessibilityWindowInfo window : windows) {
                    if (window.getDisplayId() == display && window.getType() == AccessibilityWindowInfo.TYPE_SYSTEM
                            && window.getLayer() > top.getLayer() && (window.isActive() || window.isFocused()))
                        throw new IOException("BROWSER_ADDRESS_NOT_VISIBLE");
                }
                return addressFromWindow(top, origin);
            } finally {
                for (AccessibilityWindowInfo window : windows) window.recycle();
            }
        } finally {
            if (automation != null) try { UiAutomation.class.getMethod("disconnect").invoke(automation); }
            catch (Exception ignored) { }
            callbacks.quitSafely();
        }
    }

    private static String addressFromWindow(AccessibilityWindowInfo window, URI origin) throws IOException {
        AccessibilityNodeInfo root = window.getRoot();
        if (root == null) throw new IOException("BROWSER_ADDRESS_NOT_VISIBLE");
        try {
            if (!CHROME.contentEquals(value(root.getPackageName()))) throw new IOException("BROWSER_NOT_ON_TOP");
            List<AccessibilityNodeInfo> matches = root.findAccessibilityNodeInfosByViewId(URL_BAR);
            try {
                AccessibilityNodeInfo bar = null;
                for (AccessibilityNodeInfo node : matches) {
                    if (!node.isVisibleToUser() || !URL_BAR.equals(node.getViewIdResourceName())
                            || !CHROME.contentEquals(value(node.getPackageName()))) continue;
                    if (bar != null) throw new IOException("BROWSER_ADDRESS_AMBIGUOUS");
                    bar = node;
                }
                if (bar == null || !bar.refresh() || !bar.isVisibleToUser() || bar.isPassword())
                    throw new IOException("BROWSER_ADDRESS_NOT_VISIBLE");
                return readAddress(value(bar.getText()).toString(), bar.isFocused(),
                        bar.getTextSelectionStart(), bar.getTextSelectionEnd(), origin);
            } finally {
                for (AccessibilityNodeInfo node : matches) node.recycle();
            }
        } finally {
            root.recycle();
        }
    }

    private static CharSequence value(CharSequence text) { return text == null ? "" : text; }

    static URI expectedOrigin(String text) throws IOException {
        URI uri = addressUri(text, 300, "INVALID_EXPECTED_ORIGIN");
        if (!"https".equalsIgnoreCase(uri.getScheme()) || !validAuthority(uri)
                || (!uri.getRawPath().isEmpty() && !"/".equals(uri.getRawPath()))
                || uri.getRawQuery() != null || uri.getRawFragment() != null) throw new IOException("INVALID_EXPECTED_ORIGIN");
        return uri;
    }

    static String readAddress(String text, boolean focused, int start, int end, URI origin) throws IOException {
        if (text.isEmpty()) throw new IOException("BROWSER_ADDRESS_NOT_VISIBLE");
        // Chrome selects the full current URL on focus. An active editing caret can contain a draft.
        if (focused && (Math.min(start, end) != 0 || Math.max(start, end) != text.length()))
            throw new IOException("BROWSER_ADDRESS_EDITING");
        if (text.indexOf('\u2026') >= 0) throw new IOException("BROWSER_ADDRESS_ELIDED");
        URI uri = addressUri(text, 4096, "BROWSER_ADDRESS_INVALID");
        if (uri.getScheme() == null) throw new IOException("BROWSER_ADDRESS_ELIDED");
        if (!"https".equalsIgnoreCase(uri.getScheme()) || !validAuthority(uri)
                || !origin.getHost().equalsIgnoreCase(uri.getHost()) || port(origin) != port(uri))
            throw new IOException("BROWSER_ADDRESS_WRONG_ORIGIN");
        return uri.toASCIIString();
    }

    private static URI addressUri(String text, int max, String code) throws IOException {
        if (text.length() > max || text.chars().anyMatch(Character::isISOControl)) throw new IOException(code);
        try { return new URI(text); }
        catch (URISyntaxException invalid) { throw new IOException(code); }
    }

    private static boolean validAuthority(URI uri) {
        return uri.getHost() != null && uri.getRawUserInfo() == null && uri.getPort() != 0 && uri.getPort() <= 65535;
    }

    private static int port(URI uri) { return uri.getPort() == -1 ? 443 : uri.getPort(); }
}
