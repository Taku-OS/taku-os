package org.agentos.lab;

import java.io.IOException;
import java.net.URI;

/** Host-side validation of Chrome toolbar text and the explicit HTTPS origin. */
public final class PhoneBrowserAddressTest {
    private static final URI ORIGIN = URI.create("https://example.com");
    private static final String CANVAS = "https://example.com/canvas?spaceId=7&projectId=example";

    private interface Check { void run() throws IOException; }

    private static void rejects(String code, Check action) throws IOException {
        try { action.run(); }
        catch (IOException rejected) {
            if (code.equals(rejected.getMessage())) return;
            throw rejected;
        }
        throw new AssertionError("Expected " + code);
    }

    private static String read(String visible) throws IOException {
        return PhoneBrowserAddress.readAddress(visible, false, -1, -1, ORIGIN);
    }

    private static PhoneBrowserAddress.ToolbarAddress candidate(String visible) throws IOException {
        return PhoneBrowserAddress.readAddress(visible, false, -1, -1, ORIGIN, true);
    }

    public static void main(String[] args) throws Exception {
        if (!PhoneBrowserAddress.expectedOrigin("https://example.com/").getHost().equals("example.com"))
            throw new AssertionError("HTTPS origin with root path");
        if (!read(CANVAS).equals(CANVAS) || !PhoneBrowserAddress.readAddress(CANVAS, true, 0, CANVAS.length(), ORIGIN).equals(CANVAS))
            throw new AssertionError("Complete visible URL, including all query values");
        if (!read("https://example.com:443/canvas").endsWith("/canvas")) throw new AssertionError("Equivalent default port");
        rejects("INVALID_EXPECTED_ORIGIN", () -> PhoneBrowserAddress.expectedOrigin("http://example.com"));
        rejects("INVALID_EXPECTED_ORIGIN", () -> PhoneBrowserAddress.expectedOrigin("https://example.com/canvas"));
        rejects("INVALID_EXPECTED_ORIGIN", () -> PhoneBrowserAddress.expectedOrigin("https://user@example.com"));
        rejects("INVALID_EXPECTED_ORIGIN", () -> PhoneBrowserAddress.expectedOrigin("https://example.com/?other"));
        rejects("INVALID_EXPECTED_ORIGIN", () -> PhoneBrowserAddress.expectedOrigin("https://example.com/#other"));
        rejects("BROWSER_ADDRESS_NOT_VISIBLE", () -> read(""));
        rejects("BROWSER_ADDRESS_EDITING", () -> PhoneBrowserAddress.readAddress(CANVAS, true, CANVAS.length(), CANVAS.length(), ORIGIN));
        rejects("BROWSER_ADDRESS_ELIDED", () -> read("example.com/canvas?spaceId=7"));
        rejects("BROWSER_ADDRESS_ELIDED", () -> read("https://example.com/canvas?…"));
        rejects("BROWSER_ADDRESS_WRONG_ORIGIN", () -> read("http://example.com/canvas"));
        rejects("BROWSER_ADDRESS_WRONG_ORIGIN", () -> read("https://www.example.com/canvas"));
        rejects("BROWSER_ADDRESS_WRONG_ORIGIN", () -> read("https://example.com.evil.test/canvas"));
        rejects("BROWSER_ADDRESS_WRONG_ORIGIN", () -> read("https://user:password@example.com/canvas"));
        rejects("BROWSER_ADDRESS_WRONG_ORIGIN", () -> read("https://example.com:8443/canvas"));
        rejects("BROWSER_ADDRESS_INVALID", () -> read("https://example.com/canvas\n"));
        String elided = CANVAS.substring("https://".length());
        if (!candidate(elided).equals(new PhoneBrowserAddress.ToolbarAddress(CANVAS, true)))
            throw new AssertionError("An opted-in, same-authority steady-state address is only a candidate");
        if (!candidate(CANVAS).equals(new PhoneBrowserAddress.ToolbarAddress(CANVAS, false)))
            throw new AssertionError("The exact visible URL stays exact when opted in");
        URI nonDefaultPort = URI.create("https://example.com:8443");
        if (!PhoneBrowserAddress.readAddress("example.com:8443/canvas", false, -1, -1, nonDefaultPort, true)
                .equals(new PhoneBrowserAddress.ToolbarAddress("https://example.com:8443/canvas", true)))
            throw new AssertionError("Candidate authority includes its visible explicit port");
        rejects("BROWSER_ADDRESS_ELIDED", () -> PhoneBrowserAddress.readAddress(elided, true, 0, elided.length(), ORIGIN, true));
        rejects("BROWSER_ADDRESS_EDITING", () -> PhoneBrowserAddress.readAddress(elided, true, 2, 5, ORIGIN, true));
        rejects("BROWSER_ADDRESS_ELIDED", () -> candidate("www.example.com/canvas"));
        rejects("BROWSER_ADDRESS_ELIDED", () -> candidate("example.com.evil.test/canvas"));
        rejects("BROWSER_ADDRESS_ELIDED", () -> candidate("example.com@evil.test/canvas"));
        rejects("BROWSER_ADDRESS_ELIDED", () -> candidate("//example.com/canvas"));
        rejects("BROWSER_ADDRESS_ELIDED", () -> candidate("/canvas"));
        rejects("BROWSER_ADDRESS_ELIDED", () -> candidate("example.com/canvas?projectId=…"));
        rejects("BROWSER_ADDRESS_ELIDED", () -> candidate("example.com/canvas?projectId=..."));
        rejects("BROWSER_ADDRESS_ELIDED", () -> candidate("example.com/canvas?projectId=\u200b"));
        rejects("BROWSER_ADDRESS_WRONG_ORIGIN", () -> candidate("example.com:8443/canvas"));
        rejects("BROWSER_ADDRESS_WRONG_ORIGIN", () -> candidate("http://example.com/canvas"));
        rejects("BROWSER_ADDRESS_INVALID", () -> candidate("example.com/canvas?projectId=" + "a".repeat(4096)));
        System.out.println("PASS: Chrome toolbar address and HTTPS origin validation");
    }
}
