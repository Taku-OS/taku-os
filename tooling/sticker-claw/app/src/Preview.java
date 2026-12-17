package ai.taku.lab.claw;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;

import static ai.taku.lab.claw.Works.hash;

/** Display the original, already verified payload with the APK's own English UI. */
final class Preview {
    interface Assets { InputStream open(String name) throws IOException; }

    private static String read(Assets assets, String name) throws IOException {
        try (InputStream input = assets.open(name)) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static InputStream open(File file, Assets assets, String hook) throws IOException {
        FileInputStream input = new FileInputStream(file);
        try {
            long size = input.getChannel().size();
            JSONArray formats = new JSONArray(read(assets, "preview-formats.json"));
            for (int i = 0; i < formats.length(); i++) {
                JSONObject format = formats.getJSONObject(i), tail = format.getJSONObject("tail");
                int start = format.getInt("headSize");
                long end = size - tail.getInt("size");
                if (end <= start) continue;
                input.getChannel().position(0);
                String digest = hash(input.readNBytes(start));
                JSONArray heads = format.getJSONArray("heads");
                int count = 0;
                for (int j = 0; j < heads.length(); j++)
                    if (digest.equals(heads.getString(j))) count = j + 1;
                if (count == 0) continue;
                input.getChannel().position(end);
                if (!tail.getString("hash").equals(hash(input.readNBytes(tail.getInt("size")))))
                    throw new IOException("Unexpected game footer");
                input.getChannel().position(start);
                String header = read(assets, "preview-head.html")
                        .replace("@@COUNT@@", Integer.toString(count))
                        .replace("<head>", "<head>" + hook);
                // Never duplicate the embedded GLBs in the Java heap or rewrite the saved HTML.
                InputStream payload = new InputStream() {
                    long left = end - start;
                    @Override public int read(byte[] b, int offset, int length) throws IOException {
                        if (length == 0) return 0;
                        if (left == 0) return -1;
                        int n = input.read(b, offset, (int)Math.min(length, left));
                        if (n < 0) throw new EOFException();
                        left -= n;
                        return n;
                    }
                    @Override public int read() throws IOException {
                        if (left == 0) return -1;
                        int value = input.read();
                        if (value < 0) throw new EOFException();
                        left--;
                        return value;
                    }
                    @Override public void close() throws IOException { input.close(); }
                };
                return new SequenceInputStream(Collections.enumeration(List.of(
                        new ByteArrayInputStream(header.getBytes(StandardCharsets.UTF_8)),
                        payload, assets.open("preview-tail.html"))));
            }
            throw new IOException("Unknown game template");
        } catch (JSONException e) {
            input.close();
            throw new IOException("Invalid preview formats", e);
        } catch (IOException | RuntimeException e) {
            input.close();
            throw e;
        }
    }
}
