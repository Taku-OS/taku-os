// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

public final class ZoomMeetingLinkTest {
    private static int checks;
    private static void check(boolean value) { checks++; if (!value) throw new AssertionError("meeting link check " + checks); }
    private static void reject(String value) {
        try { new ZoomMeetingLink(value, "Interview"); throw new AssertionError("accepted invalid meeting destination"); }
        catch (IllegalArgumentException expected) { checks++; }
    }
    public static void main(String[] arguments) {
        check(!new ZoomMeetingLink(null, null).hasMeeting());
        check(!new ZoomMeetingLink("", "Interview").hasMeeting());
        ZoomMeetingLink meeting = new ZoomMeetingLink("https://us02web.zoom.us/j/12345678901?pwd=abc.DEF-01_2%3D", " Design interview ");
        check(meeting.hasMeeting()); check(meeting.title.equals("Design interview"));
        check(meeting.url.equals("https://us02web.zoom.us/j/12345678901?pwd=abc.DEF-01_2%3D"));
        check(new ZoomMeetingLink("https://zoom.us/j/123456789", null).hasMeeting());
        check(new ZoomMeetingLink("https://US02WEB.ZOOM.US:443/j/1234567890", "Interview").hasMeeting());
        for (String link : new String[]{
                "zoommtg://zoom.us/join?confno=123456789", "http://zoom.us/j/123456789",
                "https://evilzoom.us/j/123456789", "https://zoom.us.evil.example/j/123456789",
                "https://zoom.us@evil.example/j/123456789", "https://user@zoom.us/j/123456789",
                "https://zoom.us:444/j/123456789", "https://zoom.us/j/123456789#join",
                "https://zoom.us/j/123", "https://zoom.us/j/123456789012", "https://zoom.us/s/123456789",
                "https://zoom.us/j/123456789?redirect=https://evil.example", "https://zoom.us/j/123456789?pwd=a&action=join",
                "https://zoom.us/j/123456789?", "https://zoom.us/j/123456789?pwd=",
                "https://zoom.us/j/%31%32%33%34%35%36%37%38%39", "https://zoom.us/j/123456789\n",
                "https://zoom.us/j/123456789/", "https://zoom.us/j/123456789?pwd=a+b"}) reject(link);
        try { new ZoomMeetingLink(null, "bad\nmeeting"); throw new AssertionError("control title accepted"); }
        catch (IllegalArgumentException expected) { checks++; }
        try { new ZoomMeetingLink(null, "x".repeat(161)); throw new AssertionError("oversized title accepted"); }
        catch (IllegalArgumentException expected) { checks++; }
        System.out.println("Zoom meeting destination: " + checks + " checks passed; no navigation/network/model");
    }
}
