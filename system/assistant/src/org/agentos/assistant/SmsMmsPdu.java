package org.agentos.assistant;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import org.agentos.lab.SmsConfirmation;

/** OMA MMS Encapsulation 1.2 m-send-req with a WSP multipart/mixed body (no hidden framework API).
 * Wire grammar: OMA-TS-MMS-ENC and WAP-230-WSP; compatible with AOSP PduParser/PduComposer.
 * https://android.googlesource.com/platform/frameworks/base/+/master/telephony/common/com/google/android/mms/pdu/
 */
final class SmsMmsPdu {
    static final int MAX_IMAGE_BYTES = 1_048_576;
    static final Set<String> IMAGE_TYPES = Set.of("image/jpeg", "image/png", "image/gif", "image/webp");

    static byte[] encode(String address, String body, byte[] imageBytes, String mimeType, String displayName, String transactionId) {
        if (!SmsConfirmation.address(address).equals(address) || !SmsConfirmation.mmsBody(body).equals(body)
                || imageBytes == null || imageBytes.length < 1 || imageBytes.length > MAX_IMAGE_BYTES
                || !IMAGE_TYPES.contains(mimeType) || transactionId == null || !transactionId.matches("[A-Za-z0-9-]{1,64}"))
            throw new IllegalArgumentException("INVALID_MMS_PDU");
        String name = safeFilename(displayName);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x8c); out.write(0x80); // X-Mms-Message-Type: m-send-req, MUST be first.
        out.write(0x98); text(out, transactionId);
        out.write(0x8d); out.write(0x92); // X-Mms-MMS-Version: 1.2.
        out.write(0x89); out.write(1); out.write(0x81); // From: insert-address-token.
        out.write(0x97); // To: UTF-8 Encoded-string-value with PLMN address.
        ByteArrayOutputStream recipient = new ByteArrayOutputStream();
        recipient.write(0xea); text(recipient, address + "/TYPE=PLMN");
        length(out, recipient.size()); bytes(out, recipient.toByteArray());
        out.write(0x8a); out.write(0x80); // Message-Class: personal.
        out.write(0x86); out.write(0x81); // Delivery-Report: no.
        out.write(0x90); out.write(0x81); // Read-Report: no.
        out.write(0x84); out.write(0xa3); // Content-Type: application/vnd.wap.multipart.mixed, last header.
        uintvar(out, body.isEmpty() ? 1 : 2);
        if (!body.isEmpty()) part(out, "text/plain", "caption.txt", body.getBytes(StandardCharsets.UTF_8), true);
        part(out, mimeType, name, imageBytes, false);
        return out.toByteArray();
    }
    private static void part(ByteArrayOutputStream out, String type, String name, byte[] data, boolean utf8) {
        ByteArrayOutputStream contentType = new ByteArrayOutputStream();
        text(contentType, type); // Extension-media text supports WebP without a private token table.
        if (utf8) { contentType.write(0x81); contentType.write(0xea); } // charset=UTF-8 (106).
        contentType.write(0x85); text(contentType, name); // WSP name parameter.
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        length(header, contentType.size()); bytes(header, contentType.toByteArray());
        header.write(0x8e); text(header, name); // Content-Location.
        uintvar(out, header.size()); uintvar(out, data.length);
        bytes(out, header.toByteArray()); bytes(out, data);
    }
    static String safeFilename(String value) {
        if (value == null || value.isBlank() || value.length() > 255 || value.indexOf('/') >= 0 || value.indexOf('\\') >= 0
                || value.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                        || Character.getType(c) == Character.LINE_SEPARATOR || Character.getType(c) == Character.PARAGRAPH_SEPARATOR))
            throw new IllegalArgumentException("INVALID_MEDIA");
        return value;
    }
    private static void text(ByteArrayOutputStream out, String value) {
        byte[] data = value.getBytes(StandardCharsets.UTF_8);
        if (data.length > 0 && (data[0] & 255) >= 128) out.write(127);
        bytes(out, data); out.write(0);
    }
    private static void bytes(ByteArrayOutputStream out, byte[] data) { out.write(data, 0, data.length); }
    private static void length(ByteArrayOutputStream out, int size) {
        if (size <= 30) out.write(size); else { out.write(31); uintvar(out, size); }
    }
    private static void uintvar(ByteArrayOutputStream out, int number) {
        int shift = 0;
        while ((number >>> shift) > 127) shift += 7;
        for (; shift > 0; shift -= 7) out.write(((number >>> shift) & 127) | 128);
        out.write(number & 127);
    }
    private SmsMmsPdu() {}
}
