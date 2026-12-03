// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/** Optional real meeting context, kept in memory and never included in status/diagnostics. */
final class ZoomMeetingLink {
    final String url, title;
    ZoomMeetingLink(String input, String title) {
        if (title != null && (title.length() > 160 || title.chars().anyMatch(Character::isISOControl)))
            throw new IllegalArgumentException("invalid_meeting_title");
        this.title = title == null ? "" : title.trim();
        if (input == null || input.isEmpty()) { url = null; return; }
        if (input.length() > 2048 || input.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("invalid_meeting_link");
        try {
            URI uri = new URI(input);
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            if (!"https".equals(uri.getScheme()) || !(host.equals("zoom.us") || host.endsWith(".zoom.us"))
                    || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                    || uri.getPort() != -1 && uri.getPort() != 443
                    || uri.getRawPath() == null || !uri.getRawPath().matches("/j/[0-9]{9,11}"))
                throw new IllegalArgumentException("invalid_meeting_link");
            String query = uri.getRawQuery();
            // Standard invitation links may include a passcode. Do not accept arbitrary
            // navigation, callback, redirect or automatic-start parameters from a page.
            if (query != null && !query.matches("pwd=[A-Za-z0-9_%.-]{1,512}"))
                throw new IllegalArgumentException("invalid_meeting_link");
            url = uri.toASCIIString();
        } catch (URISyntaxException malformed) { throw new IllegalArgumentException("invalid_meeting_link"); }
    }
    boolean hasMeeting() { return url != null; }
}
