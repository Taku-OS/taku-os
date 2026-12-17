package org.agentos.lab;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import javax.imageio.ImageIO;
import org.json.JSONArray;
import org.json.JSONObject;

public final class GeneratedMediaTest {
    private static int checks;
    public static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }
    public interface Action { void run() throws Exception; }
    public static void denied(Action action, String reason) throws Exception {
        try { action.run(); throw new AssertionError("Accepted " + reason); }
        catch (IOException | SecurityException expected) { checks++; }
    }
    public static void refused(Action action, String code) throws Exception {
        try { action.run(); throw new AssertionError("Accepted instead of " + code); }
        catch (IOException expected) { check(code.equals(expected.getMessage()), code + " instead of " + expected.getMessage()); }
    }

    public static void main(String[] args) throws Exception {
        Path base = Path.of(args[0]).toRealPath();
        Files.createDirectories(base.resolve("private"));
        GeneratedFiles files = new GeneratedFiles(base, 32, 64L << 20);
        BooleanSupplier turn = () -> true;
        Path work = Files.createDirectories(base.resolve("work"));
        Path capture = Files.createDirectories(base.resolve("runtime/tasks/123")).resolve("context.png");
        Path attached = Files.createDirectories(base.resolve("runtime/composer-attachments")).resolve("3c47");
        Path temp = Files.createDirectories(base.resolve("tmp")).resolve("subject.png");
        BufferedImage image = new BufferedImage(4200, 1400, BufferedImage.TYPE_INT_RGB);
        var brush = image.createGraphics();
        brush.setColor(Color.GREEN);
        brush.fillRect(1050, 350, 1050, 700);
        brush.dispose();
        ImageIO.write(image, "png", capture.toFile());
        Files.copy(capture, attached);
        Files.copy(capture, temp);
        List<GeneratedFiles.Submitted> submitted = files.submitted(List.of(capture.toString(), attached.toString()));
        List<GeneratedFiles.Submitted> none = files.submitted(List.of());
        check(files.source("image:2", submitted).path().equals(attached), "Extensionless attachment");
        check(files.source(attached.toString(), submitted).path().equals(attached), "Exact submitted path");
        denied(() -> files.source("image:3", submitted), "absent attachment");
        denied(() -> files.source(work + "/../tmp/subject.png", submitted), "traversal");
        denied(() -> files.source(base + "/work-other/item.png", submitted), "sibling prefix");
        Path link = Files.createSymbolicLink(attached.resolveSibling("linked"), capture);
        denied(() -> files.source(link.toString(), files.submitted(List.of(link.toString()))), "submitted symlink");

        Files.createSymbolicLink(work.resolve("3d"), temp.getParent());
        denied(() -> files.saveInput(new byte[]{1}, turn), "output through directory symlink");
        Files.delete(work.resolve("3d"));

        // A turn without pictures crops nothing, whatever files earlier turns left behind.
        for (String earlier : List.of("image:1", capture.toString(), attached.toString(), temp.toString()))
            refused(() -> files.source(earlier, none), "IMAGE_NOT_ATTACHED");
        Path earlierCapture = Files.copy(capture, Files.createDirectories(base.resolve("runtime/tasks/99")).resolve("context.png"));
        Path earlierCrop = Files.copy(capture, Files.createDirectories(work.resolve("3d/input")).resolve("earlier.jpg"));
        Path earlierAttachment = Files.copy(capture, attached.resolveSibling("earlier"));
        for (Path earlier : List.of(earlierCapture, earlierCrop, temp, earlierAttachment))
            refused(() -> files.source(earlier.toString(), files.submitted(List.of(capture.toString()))), "PATH_NOT_ALLOWED");
        // A library photo reaches a crop only by the user attaching it to this turn.
        refused(() -> files.source("photo:42", none), "IMAGE_NOT_ATTACHED");
        refused(() -> files.source("photo:42", submitted), "PATH_NOT_ALLOWED");

        for (String box : List.of("[0,0,1]", "[0,0,1,1,1]", "[-0.1,0,1,1]", "[0,0,1.01,1]",
                "[0,0,1,1.001]", "[0,0,0.01,1]", "[0,0,1,0]", "[0.8,0,0.3,1]", "[0,0,\"1\",1]"))
            denied(() -> CardMediaPolicy.subjectRect(new JSONArray(box), 1080, 2400), box);
        JSONObject crop = CardMedia.cropSubject(files,files.source("image:1",submitted),new JSONArray("[0.25,0.25,0.5,0.75]"),turn);
        Path reference = Path.of(crop.getString("path"));
        check(reference.getParent().equals(work.resolve("3d/input")), "Output directory");
        BufferedImage saved = ImageIO.read(reference.toFile());
        check(crop.getInt("width") == 1050 && crop.getInt("height") == 700 && saved.getWidth() == 1050
                && saved.getHeight() == 700, "Full-resolution subject");
        check((saved.getRGB(10,10) & 0x00ff00) > 0x00f000, "Requested subject pixels");
        JSONObject large = CardMedia.cropSubject(files,files.source("image:2",submitted),new JSONArray("[0,0,1,1]"),turn);
        check(large.getInt("width") == 2048 && large.getInt("height") == 683, "Longest side capped");
        refused(() -> files.source(reference.toString(),submitted), "PATH_NOT_ALLOWED");

        // The crop reads the file the user submitted: one replaced since then, in place or by a
        // rename over it, is refused even though its path is unchanged.
        Path rewritten = Files.copy(capture, attached.resolveSibling("rewritten"));
        GeneratedFiles.FileRef rewrittenRef = files.source("image:1", files.submitted(List.of(rewritten.toString())));
        Files.write(rewritten, new byte[]{1, 2, 3});
        refused(() -> CardMedia.cropSubject(files,rewrittenRef,new JSONArray("[0,0,1,1]"),turn), "ARTIFACT_CHANGED");
        Path renamed = Files.copy(capture, attached.resolveSibling("renamed"));
        GeneratedFiles.FileRef renamedRef = files.source("image:1", files.submitted(List.of(renamed.toString())));
        Files.move(Files.copy(capture, attached.resolveSibling("other")), renamed, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        refused(() -> CardMedia.cropSubject(files,renamedRef,new JSONArray("[0,0,1,1]"),turn), "ARTIFACT_CHANGED");
        // A file grown since then is a changed file, not a file of the wrong size.
        Path grown = Files.copy(capture, attached.resolveSibling("grown"));
        GeneratedFiles.FileRef grownRef = files.source("image:1", files.submitted(List.of(grown.toString())));
        Files.write(grown, new byte[64], java.nio.file.StandardOpenOption.APPEND);
        refused(() -> CardMedia.cropSubject(files,grownRef,new JSONArray("[0,0,1,1]"),turn), "ARTIFACT_CHANGED");

        cropBudget(Files.createDirectories(base.resolve("budget")));
        refusalKeepsIdleCrops(Files.createDirectories(base.resolve("refusal")));
        concurrentBudget(Files.createDirectories(base.resolve("count")), 4, 1L << 20, 10);
        concurrentBudget(Files.createDirectories(base.resolve("bytes")), 100, 1000, 300);
        System.out.println("GeneratedMediaTest: " + checks + " checks passed (host pixel fixtures)");
    }

    private static byte[] crop(int seed, int size) {
        byte[] bytes = new byte[size];
        java.util.Arrays.fill(bytes, (byte) seed);
        return bytes;
    }
    private static List<Path> crops(Path input) throws IOException {
        try (var entries = Files.list(input)) {
            return entries.filter(entry -> !entry.getFileName().toString().equals("staged.jpg")).sorted().toList();
        }
    }

    // Three crops of 100 bytes fill a budget of 3 files and 300 bytes.
    private static void cropBudget(Path base) throws Exception {
        Files.createDirectories(base.resolve("private"));
        Path input = Files.createDirectories(base.resolve("work/3d/input"));
        Path staged = Files.write(input.resolve("staged.jpg"), crop(9, 400));
        GeneratedFiles files = new GeneratedFiles(base, 3, 300);
        AtomicBoolean a = new AtomicBoolean(true), b = new AtomicBoolean(true), c = new AtomicBoolean(true);
        refused(() -> files.saveInput(crop(1, 100), () -> false), "TURN_NOT_ACTIVE");
        Path one = files.saveInput(crop(1, 100), a::get), two = files.saveInput(crop(2, 100), a::get);
        Path three = files.saveInput(crop(3, 100), a::get);
        // A retry at the limit is the same file: no budget, no eviction.
        check(files.saveInput(crop(1, 100), a::get).equals(one), "Retry returns the same crop");
        check(crops(input).equals(List.of(one, two, three).stream().sorted().toList()), "Retry at the limit deletes nothing");
        refused(() -> files.saveInput(crop(4, 100), c::get), "CROP_STORAGE_FULL");
        // Another turn saving the same picture shares the file; it outlives the first holder.
        check(files.saveInput(crop(1, 100), b::get).equals(one), "Second holder shares the crop");
        a.set(false);
        Path four = files.saveInput(crop(4, 100), c::get);
        check(!Files.exists(two) && Files.exists(one) && Files.exists(three), "Only the least recently used unheld crop is evicted");
        Path five = files.saveInput(crop(5, 100), c::get);
        check(!Files.exists(three) && Files.exists(one), "A crop still held by its second turn stays");
        refused(() -> files.saveInput(crop(6, 100), c::get), "CROP_STORAGE_FULL");
        check(crops(input).size() == 3 && Files.exists(staged), "Full of held crops: nothing deleted");
        b.set(false);
        Path six = files.saveInput(crop(6, 100), c::get);
        check(!Files.exists(one) && Files.exists(four) && Files.exists(five) && Files.exists(six), "Last holder ended: evictable");

        // A broker restart reads the ledger: ownership and budget survive, holders do not.
        Files.write(four, crop(7, 50));
        c.set(false);
        GeneratedFiles restarted = new GeneratedFiles(base, 3, 300);
        AtomicBoolean d = new AtomicBoolean(true), e = new AtomicBoolean(true);
        restarted.hold(List.of(five.toString(), staged.toString(), "relative/path"), d::get);
        Path seven = restarted.saveInput(crop(8, 100), e::get);
        check(Files.exists(four) && Files.exists(five) && Files.exists(six) && Files.exists(seven),
                "A replaced crop is no longer counted, so a slot is free");
        Path eight = restarted.saveInput(crop(10, 100), e::get);
        check(!Files.exists(six) && Files.exists(five) && Files.exists(four), "Restored budget evicts the unheld crop, not the replaced file");
        refused(() -> restarted.saveInput(crop(11, 100), e::get), "CROP_STORAGE_FULL");
        check(Files.exists(five) && Files.exists(seven) && Files.exists(eight) && Files.exists(staged),
                "A crop a later turn uploads stays held for that turn");
        check(Files.readAllBytes(four).length == 50, "The replaced file is untouched");
        d.set(false);
        restarted.saveInput(crop(11, 100), e::get);
        check(!Files.exists(five), "The later turn's hold ends with it");
    }

    // Evicting every idle crop would still not make room, so none is deleted for a refused crop.
    private static void refusalKeepsIdleCrops(Path base) throws Exception {
        Files.createDirectories(base.resolve("private"));
        GeneratedFiles files = new GeneratedFiles(base, 3, 300);
        AtomicBoolean ended = new AtomicBoolean(true);
        Path idle = files.saveInput(crop(1, 50), ended::get);
        ended.set(false);
        Path held = files.saveInput(crop(2, 240), () -> true);
        refused(() -> files.saveInput(crop(3, 70), () -> true), "CROP_STORAGE_FULL");
        check(Files.exists(idle) && Files.exists(held) && crops(base.resolve("work/3d/input")).size() == 2,
                "A refused crop deletes nothing");
        Path fits = files.saveInput(crop(4, 60), () -> true);
        check(!Files.exists(idle) && Files.exists(held) && Files.exists(fits), "A crop that fits after eviction evicts");
    }

    // Many turns save distinct crops at once against one limit: exactly the limit succeeds.
    private static void concurrentBudget(Path base, int count, long bytes, int size) throws Exception {
        Files.createDirectories(base.resolve("private"));
        GeneratedFiles files = new GeneratedFiles(base, count, bytes);
        int writers = 16, fit = (int) Math.min(count, bytes / size);
        CountDownLatch start = new CountDownLatch(1);
        ConcurrentLinkedQueue<String> outcomes = new ConcurrentLinkedQueue<>();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < writers; i++) {
            byte[] jpeg = crop(i + 1, size);
            Thread thread = new Thread(() -> {
                try { start.await(); files.saveInput(jpeg, () -> true); outcomes.add("saved"); }
                catch (Exception failure) { outcomes.add(String.valueOf(failure.getMessage())); }
            });
            thread.start();
            threads.add(thread);
        }
        start.countDown();
        for (Thread thread : threads) thread.join();
        List<Path> saved = crops(base.resolve("work/3d/input"));
        long total = 0;
        for (Path file : saved) total += Files.size(file);
        check(outcomes.stream().filter("saved"::equals).count() == fit && saved.size() == fit, "Saved exactly " + fit + ": " + outcomes);
        check(outcomes.stream().filter(outcome -> !outcome.equals("saved")).allMatch("CROP_STORAGE_FULL"::equals), "Refusals: " + outcomes);
        check(saved.size() <= count && total <= bytes, "Within both limits");
    }
}

final class TaskBroker {
    static final File ROOT = new File(System.getProperty("java.io.tmpdir"),"runtime");
    static String read(File file) throws IOException { return Files.readString(file.toPath()); }
    static void write(File file, String value) throws IOException { Files.writeString(file.toPath(),value); }
    static void writeBytes(File file, byte[] value) throws IOException { Files.write(file.toPath(),value); }
}
