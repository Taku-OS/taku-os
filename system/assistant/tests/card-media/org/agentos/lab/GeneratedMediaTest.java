package org.agentos.lab;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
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
        List<String> submitted = List.of(capture.toString(), attached.toString());
        check(files.submitted("image:2", submitted).path().equals(attached), "Extensionless attachment");
        check(files.submitted(attached.toString(), submitted).path().equals(attached), "Exact submitted path");
        denied(() -> files.submitted("image:3", submitted), "absent attachment");
        denied(() -> files.submitted(work + "/../tmp/subject.png", submitted), "traversal");
        denied(() -> files.submitted(base + "/work-other/item.png", submitted), "sibling prefix");
        Path link = Files.createSymbolicLink(attached.resolveSibling("linked"), capture);
        denied(() -> files.submitted(link.toString(), List.of(link.toString())), "submitted symlink");

        Files.createSymbolicLink(work.resolve("3d"), temp.getParent());
        denied(() -> files.saveInput(new byte[]{1}), "output through directory symlink");
        Files.delete(work.resolve("3d"));

        // A turn without pictures crops nothing, whatever files earlier turns left behind.
        for (String earlier : List.of("image:1", capture.toString(), attached.toString(), temp.toString()))
            refused(() -> files.subjectImage(earlier, List.of(), id -> new byte[]{1}), "IMAGE_NOT_ATTACHED");
        Path earlierCapture = Files.copy(capture, Files.createDirectories(base.resolve("runtime/tasks/99")).resolve("context.png"));
        Path earlierCrop = Files.copy(capture, Files.createDirectories(work.resolve("3d/input")).resolve("earlier.jpg"));
        Path earlierAttachment = Files.copy(capture, attached.resolveSibling("earlier"));
        for (Path earlier : List.of(earlierCapture, earlierCrop, temp, earlierAttachment))
            refused(() -> files.subjectImage(earlier.toString(), List.of(capture.toString()), id -> new byte[]{1}),
                    "PATH_NOT_ALLOWED");
        byte[] png = Files.readAllBytes(capture);
        check(java.util.Arrays.equals(files.subjectImage("photo:42", List.of(), id -> id.equals("42") ? png : null), png),
                "Photo library image by MediaStore id");
        for (String id : List.of("photo:", "photo:0", "photo:-1", "photo:4a", "photo:../42", "photo:12345678901234567890"))
            refused(() -> files.subjectImage(id, submitted, unused -> png), "PHOTO_NOT_FOUND");
        refused(() -> files.subjectImage("photo:42", List.of(), id -> new byte[0]), "INVALID_FILE_SIZE");
        refused(() -> files.subjectImage("photo:42", List.of(), id -> new byte[GeneratedFiles.SOURCE_LIMIT + 1]),
                "INVALID_FILE_SIZE");

        for (String box : List.of("[0,0,1]", "[0,0,1,1,1]", "[-0.1,0,1,1]", "[0,0,1.01,1]",
                "[0,0,1,1.001]", "[0,0,0.01,1]", "[0,0,1,0]", "[0.8,0,0.3,1]", "[0,0,\"1\",1]"))
            denied(() -> CardMediaPolicy.subjectRect(new JSONArray(box), 1080, 2400), box);
        JSONObject crop = CardMedia.cropSubject(files,id -> null,"image:1",submitted,new JSONArray("[0.25,0.25,0.5,0.75]"));
        Path reference = Path.of(crop.getString("path"));
        check(reference.getParent().equals(work.resolve("3d/input")), "Output directory");
        BufferedImage saved = ImageIO.read(reference.toFile());
        check(crop.getInt("width") == 1050 && crop.getInt("height") == 700 && saved.getWidth() == 1050
                && saved.getHeight() == 700, "Full-resolution subject");
        check((saved.getRGB(10,10) & 0x00ff00) > 0x00f000, "Requested subject pixels");
        JSONObject large = CardMedia.cropSubject(files,id -> png,"photo:7",List.of(),new JSONArray("[0,0,1,1]"));
        check(large.getInt("width") == 2048 && large.getInt("height") == 683, "Longest side capped");
        refused(() -> CardMedia.cropSubject(files,id -> png,reference.toString(),submitted,new JSONArray("[0,0,1,1]")),
                "PATH_NOT_ALLOWED");

        Path job = Files.createDirectories(work.resolve("3d/job-1"));
        Path model = Files.write(job.resolve("base_basic_pbr.glb"), new byte[]{1,2,3});
        Path preview = Files.copy(capture, job.resolve("preview.png"));
        Path linked = Files.createSymbolicLink(job.resolve("linked.png"), preview);
        Path linkedDir = Files.createSymbolicLink(work.resolve("3d/other"), job);
        denied(() -> files.generatedImage(linked.toString()), "preview symlink");
        denied(() -> files.generatedImage(linkedDir + "/preview.png"), "preview directory symlink");
        denied(() -> files.generatedImage(work + "/3d/job-1/../job-1/preview.png"), "traversal");
        denied(() -> files.generatedImage(temp.toString()), "tmp preview");
        denied(() -> files.generatedImage(model.toString()), "GLB as image");
        denied(() -> files.generatedImage(Files.createDirectories(job.resolve("directory.png")).toString()), "directory");
        Path big = job.resolve("large.webp");
        try (RandomAccessFile out = new RandomAccessFile(big.toFile(), "rw")) {
            denied(() -> files.generatedImage(big.toString()), "empty");
            out.setLength((16L << 20) + 1);
            denied(() -> files.generatedImage(big.toString()), "oversize");
        }

        TurnMedia media = new TurnMedia();
        JSONObject call = new JSONObject().put("service","hyper3d").put("path","/download");
        JSONObject result = new JSONObject().put("saved",new JSONArray().put(new JSONObject()
                .put("path",preview.toString()).put("bytes",Files.size(preview))));
        media.downloaded(files, new JSONObject().put("service","other").put("path","/download"), result);
        denied(() -> media.preview(preview.toString()), "foreign service");
        media.downloaded(files,call,result);
        denied(() -> new TurnMedia().preview(preview.toString()), "foreign turn");
        String handle = CardMedia.generatedPreview(files,media,preview.toString()).getString("image");
        check(handle.matches("taku-media://cache/[a-f0-9]{64}"), "Cache handle");
        String hash = handle.substring(handle.lastIndexOf('/')+1);
        Path cache = CardMedia.ROOT.toPath().resolve("cache/" + hash);
        byte[] jpeg = Files.readAllBytes(Path.of(cache + ".jpg"));
        check((jpeg[0] & 255) == 255 && (jpeg[1] & 255) == 216 && CardMedia.sha256(jpeg).equals(hash),
                "JPEG content-addressed storage");
        check(ImageIO.read(Path.of(cache + ".jpg").toFile()).getWidth() == 1024, "Card dimensions");
        String meta = Files.readString(Path.of(cache + ".json"));
        check(new JSONObject(meta).getLong("expiresAt") > System.currentTimeMillis()
                && !meta.contains(base.toString()), "Cache expiry and no private path");
        Files.delete(preview);
        Files.writeString(preview,"unreadable");
        denied(() -> CardMedia.generatedPreview(files,media,preview.toString()), "replaced download");
        result.getJSONArray("saved").getJSONObject(0).put("bytes",Files.size(preview));
        media.downloaded(files,call,result);
        denied(() -> CardMedia.generatedPreview(files,media,preview.toString()), "not an image");
        System.out.println("GeneratedMediaTest: " + checks + " checks passed (host pixel fixtures)");
    }
}

final class TaskBroker {
    static final File ROOT = new File(System.getProperty("java.io.tmpdir"),"runtime");
    static String read(File file) throws IOException { return Files.readString(file.toPath()); }
    static void write(File file, String value) throws IOException { Files.writeString(file.toPath(),value); }
    static void writeBytes(File file, byte[] value) throws IOException { Files.write(file.toPath(),value); }
}
