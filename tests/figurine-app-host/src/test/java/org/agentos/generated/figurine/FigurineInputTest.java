package org.agentos.generated.figurine;

import static org.junit.Assert.*;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipFile;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class FigurineInputTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private Path model;
    private Path reference;
    private Path project;
    private static final String SUBJECT = "res/drawable-nodpi/figurine_icon_subject.png";

    @Before public void inputs() throws Exception {
        model = temp.getRoot().toPath().resolve("base_basic_pbr.glb");
        Files.write(model, triangle());
        reference = temp.getRoot().toPath().resolve("crop.png");
        Bitmap picture = Bitmap.createBitmap(3000, 2000, Bitmap.Config.ARGB_8888);
        picture.eraseColor(Color.RED);
        try (OutputStream out = Files.newOutputStream(reference)) {
            assertTrue(picture.compress(Bitmap.CompressFormat.PNG, 100, out));
        }
        project = temp.newFolder("project").toPath();
        copyTree(template().resolve("res"), project.resolve("res"));
    }

    private static JSONObject scene() throws Exception {
        return new JSONObject().put("asset", new JSONObject().put("version", "2.0"))
                .put("buffers", new JSONArray().put(new JSONObject().put("byteLength", 24)))
                .put("meshes", new JSONArray().put(new JSONObject().put("primitives", new JSONArray())));
    }

    // A green triangle with interleaved position and normal. The distant print base must not affect fit.
    private static byte[] triangle() throws Exception {
        JSONObject scene = new JSONObject("""
                {
                  "asset":{"version":"2.0"}, "buffers":[{"byteLength":80}],
                  "scenes":[{"nodes":[0,2]}],
                  "nodes":[{"children":[1],"translation":[1,2,3]}, {"mesh":0},
                           {"name":"DishBase_1","mesh":0,"translation":[100,0,0]}],
                  "bufferViews":[{"buffer":0,"byteStride":24,"byteLength":72},
                                 {"buffer":0,"byteOffset":72,"byteLength":6}],
                  "accessors":[{"bufferView":0,"componentType":5126,"type":"VEC3","count":3},
                               {"bufferView":0,"componentType":5126,"type":"VEC3","count":3,"byteOffset":12},
                               {"bufferView":1,"componentType":5123,"type":"SCALAR","count":3}],
                  "meshes":[{"primitives":[{"attributes":{"POSITION":0,"NORMAL":1},"indices":2,"material":0}]}],
                  "materials":[{"pbrMetallicRoughness":{"baseColorFactor":[0,1,0,1],"metallicFactor":0}}]
                }
                """);
        byte[] bytes = glb(scene, 80);
        ByteBuffer data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        data.position(bytes.length - 80);
        for (int x : new int[]{-1, 1, 0}) {
            data.putFloat(x).putFloat(x == 0 ? 2 : 0).putFloat(0);
            data.putFloat(0).putFloat(0).putFloat(1);
        }
        data.putShort((short) 0).putShort((short) 1).putShort((short) 2);
        return bytes;
    }

    // A glTF 2 binary: 12-byte header, a space-padded JSON chunk and a binary chunk.
    private static byte[] glb(JSONObject scene, int binary) {
        byte[] json = scene.toString().getBytes(StandardCharsets.UTF_8);
        int padded = (json.length + 3) / 4 * 4;
        ByteBuffer out = ByteBuffer.allocate(28 + padded + binary).order(ByteOrder.LITTLE_ENDIAN);
        out.putInt(0x46546c67).putInt(2).putInt(out.capacity());
        out.putInt(padded).putInt(0x4e4f534a).put(json);
        for (int i = json.length; i < padded; i++) out.put((byte) ' ');
        out.putInt(binary).putInt(0x004e4942);
        return out.array();
    }

    @Test public void packagesTheModelReferenceIconAndLabelIntoALinkableApp() throws Exception {
        FigurineInput.prepare("  奶龙 & \"Pal\"  ", model, reference, project);
        Path figurine = project.resolve("assets/figurine");
        assertArrayEquals(Files.readAllBytes(model), Files.readAllBytes(figurine.resolve("model.glb")));
        JSONObject meta = new JSONObject(text(figurine.resolve("figurine.json")));
        assertEquals("奶龙 & \"Pal\"", meta.getString("title"));
        assertTrue(meta.getBoolean("reference"));

        Bitmap shown = BitmapFactory.decodeFile(figurine.resolve("reference.jpg").toString());
        assertEquals(1600, shown.getWidth());
        assertEquals(1067, shown.getHeight());
        Bitmap icon = BitmapFactory.decodeFile(project.resolve(SUBJECT).toString());
        assertEquals(432, icon.getWidth());
        assertEquals(432, icon.getHeight());
        assertEquals(0, Color.alpha(icon.getPixel(4, 4)));
        int center = icon.getPixel(216, 216);
        assertEquals(255, Color.alpha(center));
        assertTrue(Color.green(center) > Color.red(center));
        assertEquals(0, Color.alpha(icon.getPixel(216, 80)));

        // Badging escapes the quotes it prints; the label resource holds them as typed.
        String badging = link(project);
        assertTrue(badging, badging.contains("application: label='奶龙 & \\\"Pal\\\"' icon='res/mipmap-anydpi-v26/ic_launcher.xml'"));
        try (ZipFile apk = new ZipFile(project.resolve("figurine.apk").toFile())) {
            for (String entry : new String[] {"assets/figurine/model.glb", "assets/figurine/reference.jpg",
                    "assets/figurine/figurine.json", "res/drawable-nodpi-v4/figurine_icon_subject.png",
                    "res/drawable-nodpi-v4/figurine_icon_plinth.png", "res/drawable/figurine_icon_foreground.xml"}) {
                assertNotNull(entry, apk.getEntry(entry));
            }
        }
    }

    @Test public void rendersTheModelWithoutAReference() throws Exception {
        FigurineInput.prepare("Nailong", model, null, project);
        assertFalse(new JSONObject(text(project.resolve("assets/figurine/figurine.json"))).getBoolean("reference"));
        assertFalse(Files.exists(project.resolve("assets/figurine/reference.jpg")));
        assertFalse(java.util.Arrays.equals(Files.readAllBytes(template().resolve(SUBJECT)),
                Files.readAllBytes(project.resolve(SUBJECT))));
        assertTrue(link(project).contains("application-label:'Nailong'"));
    }

    private void assertBlank() throws IOException {
        assertArrayEquals(Files.readAllBytes(template().resolve(SUBJECT)), Files.readAllBytes(project.resolve(SUBJECT)));
        assertFalse(Files.exists(project.resolve("subject.png")));
    }

    @Test public void invalidVertexIndexKeepsBlankEvenWithAReference() throws Exception {
        byte[] bad = triangle();
        bad[bad.length - 4] = 3;
        Files.write(model, bad);
        FigurineInput.prepare("Bad mesh", model, reference, project);
        assertBlank();
        assertTrue(link(project).contains("application-label:'Bad mesh'"));
    }

    @Test public void emptySceneKeepsBlankAndStillLinks() throws Exception {
        JSONObject empty = scene().put("scenes", new JSONArray().put(new JSONObject().put("nodes", new JSONArray())));
        Files.write(model, glb(empty, 24));
        FigurineInput.prepare("Empty", model, null, project);
        assertBlank();
        assertTrue(link(project).contains("application-label:'Empty'"));
    }

    @Test public void timedOutRenderCannotPublishLate() throws Exception {
        java.util.concurrent.CountDownLatch finished = new java.util.concurrent.CountDownLatch(1);
        FigurineInput.writeIcon(project, () -> {
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException cancelled) {
                finished.countDown();
            }
            return new byte[]{1};
        });
        assertTrue(finished.await(1, java.util.concurrent.TimeUnit.SECONDS));
        assertBlank();
    }

    @Test public void rejectsModelsTheViewerCannotShowOffline() throws Exception {
        JSONObject external = scene();
        external.getJSONArray("buffers").getJSONObject(0).put("uri", "model.bin");
        JSONObject draco = scene().put("extensionsRequired", new JSONArray().put("KHR_draco_mesh_compression"));
        JSONObject linked = scene().put("images", new JSONArray().put(new JSONObject().put("uri", "albedo.png")));
        JSONObject empty = scene().put("meshes", new JSONArray());
        byte[] truncated = glb(scene(), 24);
        truncated = java.util.Arrays.copyOf(truncated, truncated.length - 4);
        for (byte[] invalid : new byte[][] {glb(external, 24), glb(draco, 24), glb(linked, 24), glb(empty, 24), truncated,
                "not a model".getBytes(StandardCharsets.UTF_8)}) {
            Files.write(model, invalid);
            assertThrows(IllegalArgumentException.class, () -> FigurineInput.checkModel(model));
        }
    }

    @Test public void titlesNeedOneToFortyVisibleCharacters() {
        assertEquals("Nailong", FigurineInput.title(" Nailong\n"));
        assertEquals("龙".repeat(40), FigurineInput.title("龙".repeat(40)));
        for (String invalid : new String[] {"", "   ", "龙".repeat(41), "Nai\u0000long"}) {
            assertThrows(invalid, IllegalArgumentException.class, () -> FigurineInput.title(invalid));
        }
    }

    private static String text(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static Path template() {
        return Path.of(System.getProperty("figurine.template"));
    }

    // Links the generated project with the template manifest and resources as the phone does.
    private static String link(Path project) throws Exception {
        Path kit = template();
        String aapt2 = System.getProperty("figurine.aapt2");
        run(project, aapt2, "compile", "--dir", "res", "-o", "resources.zip");
        run(project, aapt2, "link", "-I", System.getProperty("figurine.androidJar"),
                "--manifest", kit.resolve("AndroidManifest.xml").toString(),
                "-A", "assets", "resources.zip", "-o", "figurine.apk");
        return run(project, aapt2, "dump", "badging", "figurine.apk");
    }

    private static void copyTree(Path from, Path to) throws IOException {
        try (var files = Files.walk(from)) {
            for (Path source : (Iterable<Path>) files::iterator) {
                Path target = to.resolve(from.relativize(source).toString());
                if (Files.isDirectory(source)) Files.createDirectories(target);
                else Files.copy(source, target);
            }
        }
    }

    private static String run(Path directory, String... command) throws Exception {
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        process.getInputStream().transferTo(output);
        String text = output.toString(StandardCharsets.UTF_8);
        assertEquals(text, 0, process.waitFor());
        return text;
    }
}
