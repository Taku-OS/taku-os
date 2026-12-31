package org.agentos.assistant;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.stream.Stream;
import org.json.JSONObject;

/** What the gateway's {@code media/<kind>/<id>} answers, as the signed-in Taku account changes. */
public final class CardImagesTest {
    private static final String ADA = "account-ada", BOB = "account-bob", ID = "a".repeat(64), OTHER = "b".repeat(64);
    private static String account = ADA;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void refused(CardImages images, String kind, String id, String message) {
        try {
            images.read(kind, id);
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError(message);
    }

    private static void denied(CardImages images, String id, String message) throws IOException {
        try {
            images.read("cache", id);
        } catch (CardImageOwnership.Denied expected) {
            return;
        }
        throw new AssertionError(message);
    }

    private static byte[] store(Path root, String kind, String id, String format, JSONObject record) throws IOException {
        Path directory = Files.createDirectories(root.resolve(kind));
        byte[] picture = (kind + id + format).getBytes(StandardCharsets.UTF_8);
        Files.write(directory.resolve(id + "." + format), picture);
        if (record != null) Files.writeString(directory.resolve(id + ".json"), record.toString());
        return picture;
    }

    private static JSONObject fetchedFor(String account) {
        return new JSONObject().put("owner", CardImageOwnership.Companion.sha256(account.getBytes(StandardCharsets.UTF_8)));
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("taku-card-images");
        try {
            CardImages images = new CardImages(root.toFile(), new CardImageOwnership(() -> account));
            byte[] cover = store(root, "cache", ID, "png", fetchedFor(ADA));
            check(Arrays.equals(images.read("cache", ID), cover), "a fetched picture is there for its account");
            account = BOB;
            denied(images, ID, "another account does not get it");
            account = "";
            denied(images, ID, "nor does nobody");
            account = ADA;
            check(Arrays.equals(images.read("cache", ID), cover), "it is there again when its account is back");

            for (JSONObject unowned : new JSONObject[] {new JSONObject().put("kind", "cache"), new JSONObject().put("owner", ""), new JSONObject().put("owner", JSONObject.NULL)}) {
                store(root, "cache", OTHER, "jpg", unowned);
                for (String anyone : new String[] {ADA, BOB, ""}) {
                    account = anyone;
                    denied(images, OTHER, "a picture that names no account is given to nobody: " + unowned);
                }
            }

            byte[] crop = store(root, "crop", ID, "jpg", new JSONObject().put("kind", "crop"));
            check(Arrays.equals(images.read("crop", ID), crop), "a crop of the phone's own screen has no account");

            account = ADA;
            Files.writeString(root.resolve("cache/" + OTHER + ".json"), "{");
            refused(images, "cache", OTHER, "a damaged record says nothing of whose it is");
            Files.delete(root.resolve("cache/" + OTHER + ".json"));
            refused(images, "cache", OTHER, "nor does a missing one");
            refused(images, "crop", OTHER, "an unknown picture");
        } finally {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
        System.out.println("CardImagesTest passed");
    }
}
