package org.agentos.lab;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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
        GeneratedFiles files = new GeneratedFiles(base);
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
        denied(() -> files.saveInput(new byte[]{1}), "output through directory symlink");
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
        JSONObject crop = CardMedia.cropSubject(files,files.source("image:1",submitted),new JSONArray("[0.25,0.25,0.5,0.75]"));
        Path reference = Path.of(crop.getString("path"));
        check(reference.getParent().equals(work.resolve("3d/input")), "Output directory");
        BufferedImage saved = ImageIO.read(reference.toFile());
        check(crop.getInt("width") == 1050 && crop.getInt("height") == 700 && saved.getWidth() == 1050
                && saved.getHeight() == 700, "Full-resolution subject");
        check((saved.getRGB(10,10) & 0x00ff00) > 0x00f000, "Requested subject pixels");
        JSONObject large = CardMedia.cropSubject(files,files.source("image:2",submitted),new JSONArray("[0,0,1,1]"));
        check(large.getInt("width") == 2048 && large.getInt("height") == 683, "Longest side capped");
        refused(() -> files.source(reference.toString(),submitted), "PATH_NOT_ALLOWED");

        // The crop reads the file the user submitted: one replaced since then, in place or by a
        // rename over it, is refused even though its path is unchanged.
        Path rewritten = Files.copy(capture, attached.resolveSibling("rewritten"));
        GeneratedFiles.FileRef rewrittenRef = files.source("image:1", files.submitted(List.of(rewritten.toString())));
        Files.write(rewritten, new byte[]{1, 2, 3});
        refused(() -> CardMedia.cropSubject(files,rewrittenRef,new JSONArray("[0,0,1,1]")), "ARTIFACT_CHANGED");
        Path renamed = Files.copy(capture, attached.resolveSibling("renamed"));
        GeneratedFiles.FileRef renamedRef = files.source("image:1", files.submitted(List.of(renamed.toString())));
        Files.move(Files.copy(capture, attached.resolveSibling("other")), renamed, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        refused(() -> CardMedia.cropSubject(files,renamedRef,new JSONArray("[0,0,1,1]")), "ARTIFACT_CHANGED");
        // A file grown since then is a changed file, not a file of the wrong size.
        Path grown = Files.copy(capture, attached.resolveSibling("grown"));
        GeneratedFiles.FileRef grownRef = files.source("image:1", files.submitted(List.of(grown.toString())));
        Files.write(grown, new byte[64], java.nio.file.StandardOpenOption.APPEND);
        refused(() -> CardMedia.cropSubject(files,grownRef,new JSONArray("[0,0,1,1]")), "ARTIFACT_CHANGED");

        System.out.println("GeneratedMediaTest: " + checks + " checks passed (host pixel fixtures)");
    }
}

final class TaskBroker {
    static final File ROOT = new File(System.getProperty("java.io.tmpdir"),"runtime");
    static String read(File file) throws IOException { return Files.readString(file.toPath()); }
    static void write(File file, String value) throws IOException { Files.writeString(file.toPath(),value); }
    static void writeBytes(File file, byte[] value) throws IOException { Files.write(file.toPath(),value); }
}
