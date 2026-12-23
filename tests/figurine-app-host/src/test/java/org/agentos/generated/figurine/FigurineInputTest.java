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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
    private static final String SUBJECT = FigurineInput.ICON_SUBJECT;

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

    // A self-contained model: one green triangle, slanted to span all three axes, with its positions,
    // normals and indices.
    private static JSONObject scene() throws Exception {
        return new JSONObject("""
                {
                  "asset":{"version":"2.0"}, "buffers":[{"byteLength":80}],
                  "scenes":[{"nodes":[0]}],
                  "nodes":[{"children":[1]}, {"mesh":0}],
                  "bufferViews":[{"buffer":0,"byteLength":36}, {"buffer":0,"byteOffset":36,"byteLength":36},
                                 {"buffer":0,"byteOffset":72,"byteLength":6}],
                  "accessors":[{"bufferView":0,"componentType":5126,"type":"VEC3","count":3},
                               {"bufferView":1,"componentType":5126,"type":"VEC3","count":3},
                               {"bufferView":2,"componentType":5123,"type":"SCALAR","count":3}],
                  "meshes":[{"primitives":[{"attributes":{"POSITION":0,"NORMAL":1},"indices":2,"material":0}]}],
                  "materials":[{"pbrMetallicRoughness":{"baseColorFactor":[0,1,0,1],"metallicFactor":0}}]
                }
                """);
    }

    private static byte[] triangle() throws Exception {
        return model(scene());
    }

    // The triangle's 80 bytes of vertex and index data under the given description.
    private static byte[] model(JSONObject scene) {
        byte[] bytes = glb(scene, 80);
        ByteBuffer data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        data.position(bytes.length - 80);
        for (int x : new int[]{-1, 1, 0}) data.putFloat(x).putFloat(x == 0 ? 2 : 0).putFloat(x == 1 ? 1 : 0);
        for (int i = 0; i < 3; i++) data.putFloat(0).putFloat(0).putFloat(1);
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

    @Test public void packagesTheModelReferenceAndLabelIntoALinkableApp() throws Exception {
        FigurineInput.prepare("  奶龙 & \"Pal\"  ", model, reference, project);
        Path figurine = project.resolve("assets/figurine");
        assertArrayEquals(Files.readAllBytes(model), Files.readAllBytes(figurine.resolve("model.glb")));
        JSONObject meta = new JSONObject(text(figurine.resolve("figurine.json")));
        assertEquals("奶龙 & \"Pal\"", meta.getString("title"));
        assertTrue(meta.getBoolean("reference"));

        Bitmap shown = BitmapFactory.decodeFile(figurine.resolve("reference.jpg").toString());
        assertEquals(1600, shown.getWidth());
        assertEquals(1067, shown.getHeight());
        assertRendered();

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

    @Test public void packagesTheModelWithoutAReference() throws Exception {
        FigurineInput.prepare("Nailong", model, null, project);
        assertFalse(new JSONObject(text(project.resolve("assets/figurine/figurine.json"))).getBoolean("reference"));
        assertFalse(Files.exists(project.resolve("assets/figurine/reference.jpg")));
        assertRendered();
        assertTrue(link(project).contains("application-label:'Nailong'"));
    }

    // The green triangle replaces the blank figure, centred on the dish's transparent canvas.
    private void assertRendered() throws IOException {
        Bitmap icon = BitmapFactory.decodeFile(project.resolve(SUBJECT).toString());
        assertEquals(FigurineIcon.SIZE, icon.getWidth());
        assertEquals(FigurineIcon.SIZE, icon.getHeight());
        assertEquals(0, Color.alpha(icon.getPixel(4, 4)));
        int center = icon.getPixel(216, 216);
        assertEquals(255, Color.alpha(center));
        assertTrue(Integer.toHexString(center), Color.green(center) > Color.red(center) + 64);
        assertFalse(Files.exists(project.resolve("subject.png")));
    }

    // The launcher keeps the template's blank figure.
    private void assertBlank() throws IOException {
        assertArrayEquals(Files.readAllBytes(template().resolve(SUBJECT)), Files.readAllBytes(project.resolve(SUBJECT)));
        assertFalse(Files.exists(project.resolve("subject.png")));
    }

    // Hyper3D's print base sits under the figure; the icon leaves it out, so it changes neither size nor place.
    // Named on its node it goes with its subtree; named only on its mesh, the node's children still show.
    @Test public void leavesThePrintBaseOutOfTheIcon() throws Exception {
        FigurineInput.prepare("Nailong", model, null, project);
        byte[] alone = Files.readAllBytes(project.resolve(SUBJECT));
        byte[][] bases = {withPrintBase("DishBase_1", "Stand", false), withPrintBase("Stand", "DishBase", true)};
        for (int i = 0; i < bases.length; i++) {
            Path withBase = temp.newFolder("with base " + i).toPath();
            copyTree(template().resolve("res"), withBase.resolve("res"));
            Files.write(model, bases[i]);
            FigurineInput.prepare("Nailong", model, null, withBase);
            assertArrayEquals("base " + i, alone, Files.readAllBytes(withBase.resolve(SUBJECT)));
        }
    }

    // The triangle, plus a large print base below it as a second mesh: in a root node of its own, or
    // in the root node that [holdsFigure] as its child.
    private static byte[] withPrintBase(String nodeName, String meshName, boolean holdsFigure) throws Exception {
        JSONObject scene = scene();
        at(scene, "buffers", 0).put("byteLength", 160);
        JSONArray views = scene.getJSONArray("bufferViews"), accessors = scene.getJSONArray("accessors");
        for (int i = 0; i < 3; i++) {
            JSONObject view = new JSONObject(views.getJSONObject(i).toString());
            views.put(view.put("byteOffset", view.optInt("byteOffset") + 80));
            accessors.put(new JSONObject(accessors.getJSONObject(i).toString()).put("bufferView", i + 3));
        }
        scene.getJSONArray("meshes").put(new JSONObject().put("name", meshName).put("primitives", new JSONArray()
                .put(new JSONObject(primitive(scene).toString()).put("attributes",
                        new JSONObject().put("POSITION", 3).put("NORMAL", 4)).put("indices", 5))));
        JSONObject base = new JSONObject().put("name", nodeName).put("mesh", 1);
        scene.getJSONArray("nodes").put(base);
        if (holdsFigure) {
            base.put("children", new JSONArray().put(0));
            at(scene, "scenes", 0).put("nodes", new JSONArray().put(2));
        } else {
            at(scene, "scenes", 0).getJSONArray("nodes").put(2);
        }
        byte[] bytes = glb(scene, 160), figure = triangle();
        System.arraycopy(figure, figure.length - 80, bytes, bytes.length - 160, 80);
        ByteBuffer data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        data.position(bytes.length - 80);
        for (int x : new int[]{-30, 30, 0}) data.putFloat(x).putFloat(-5).putFloat(x == 0 ? 30 : -30);
        for (int i = 0; i < 3; i++) data.putFloat(0).putFloat(1).putFloat(0);
        data.putShort((short) 0).putShort((short) 1).putShort((short) 2);
        return bytes;
    }

    // Along U the edge columns differ in red, along V the edge rows in blue. Sampled at UV (0, 0), REPEAT
    // blends each axis's far edge in, while CLAMP_TO_EDGE and MIRRORED_REPEAT keep to the near one.
    @Test public void wrapsEachTextureAxisAsItsSamplerSays() throws Exception {
        // A wrap glTF does not define cannot be drawn as the viewer would: the blank figure stays.
        sampleCorner(new JSONObject().put("wrapS", 9729));
        assertBlank();
        int repeat = cornerColor(null), clampS = cornerColor(new JSONObject().put("wrapS", 33071));
        int clampT = cornerColor(new JSONObject().put("wrapT", 33071));
        assertTrue(Integer.toHexString(repeat), Color.red(repeat) > 32 && Color.blue(repeat) > 32);
        assertTrue(Integer.toHexString(clampS), Color.red(clampS) > Color.red(repeat) + 32);
        assertTrue(Integer.toHexString(clampT), Color.blue(clampT) < Color.blue(repeat) - 32);
        assertEquals(repeat, cornerColor(new JSONObject().put("wrapS", 10497).put("wrapT", 10497)));
        assertEquals(cornerColor(new JSONObject().put("wrapS", 33071).put("wrapT", 33071)),
                cornerColor(new JSONObject().put("wrapS", 33648).put("wrapT", 33648)));
    }

    // Past each edge REPEAT starts over, CLAMP_TO_EDGE holds the edge texel and MIRRORED_REPEAT turns back.
    @Test public void mapsTexelsPastTheEdgesAsWebGL() {
        int[] repeat = new int[8], clamp = new int[8], mirrored = new int[8];
        for (int i = -4; i < 4; i++) {
            repeat[i + 4] = GlbScene.Wrap.REPEAT.texel(i, 3);
            clamp[i + 4] = GlbScene.Wrap.CLAMP_TO_EDGE.texel(i, 3);
            mirrored[i + 4] = GlbScene.Wrap.MIRRORED_REPEAT.texel(i, 3);
        }
        assertArrayEquals(new int[] {2, 0, 1, 2, 0, 1, 2, 0}, repeat);
        assertArrayEquals(new int[] {0, 0, 0, 0, 0, 1, 2, 2}, clamp);
        assertArrayEquals(new int[] {2, 2, 1, 0, 0, 1, 2, 2}, mirrored);
        assertEquals(.25, GlbScene.Wrap.REPEAT.fold(-2.75), 1e-12);
        assertEquals(1, GlbScene.Wrap.CLAMP_TO_EDGE.fold(7.5), 0);
        assertEquals(1.25, GlbScene.Wrap.MIRRORED_REPEAT.fold(-2.75), 1e-12);
    }

    // The icon's centre, where the triangle samples the edge texture at its corner through [sampler].
    private int cornerColor(JSONObject sampler) throws Exception {
        sampleCorner(sampler);
        int center = BitmapFactory.decodeFile(project.resolve(SUBJECT).toString()).getPixel(216, 216);
        assertEquals(255, Color.alpha(center));
        return center;
    }

    // Builds the project's icon from the corner-sampling triangle, then clears the packaged model for the next build.
    private void sampleCorner(JSONObject sampler) throws Exception {
        Files.write(model, cornerSampled(sampler));
        FigurineInput.prepare("Nailong", model, null, project);
        for (String packaged : new String[] {"model.glb", "figurine.json"}) {
            Files.delete(project.resolve("assets/figurine").resolve(packaged));
        }
    }

    // The triangle, dimmed below the studio's highlights, with every vertex at UV (0, 0) of a 2×2 base
    // color texture read through [sampler], or through the default sampler when it is null.
    private static byte[] cornerSampled(JSONObject sampler) throws Exception {
        byte[] image = edgeTexture();
        JSONObject scene = scene();
        int length = 104 + image.length, binary = (length + 3) / 4 * 4;
        at(scene, "buffers", 0).put("byteLength", length);
        scene.getJSONArray("bufferViews")
                .put(new JSONObject().put("buffer", 0).put("byteOffset", 80).put("byteLength", 24))
                .put(new JSONObject().put("buffer", 0).put("byteOffset", 104).put("byteLength", image.length));
        scene.getJSONArray("accessors").put(new JSONObject().put("bufferView", 3).put("componentType", 5126)
                .put("type", "VEC2").put("count", 3));
        primitive(scene).getJSONObject("attributes").put("TEXCOORD_0", 3);
        scene.put("images", new JSONArray().put(new JSONObject().put("bufferView", 4).put("mimeType", "image/png")));
        JSONObject texture = new JSONObject().put("source", 0);
        if (sampler != null) {
            scene.put("samplers", new JSONArray().put(sampler));
            texture.put("sampler", 0);
        }
        scene.put("textures", new JSONArray().put(texture));
        at(scene, "materials", 0).put("pbrMetallicRoughness", new JSONObject().put("metallicFactor", 0)
                .put("baseColorFactor", new JSONArray().put(.2).put(.2).put(.2).put(1))
                .put("baseColorTexture", new JSONObject().put("index", 0)));
        byte[] bytes = glb(scene, binary), geometry = triangle();
        System.arraycopy(geometry, geometry.length - 80, bytes, bytes.length - binary, 80);
        System.arraycopy(image, 0, bytes, bytes.length - binary + 104, image.length);
        return bytes;
    }

    // Red in the left column, blue in the bottom row: red, black over magenta, blue.
    private static byte[] edgeTexture() {
        Bitmap texture = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888);
        for (int x = 0; x < 2; x++) {
            for (int y = 0; y < 2; y++) texture.setPixel(x, y, Color.rgb(x == 0 ? 255 : 0, 0, y == 0 ? 0 : 255));
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(texture.compress(Bitmap.CompressFormat.PNG, 100, out));
        return out.toByteArray();
    }

    // Each is a model validation accepts but the icon cannot draw: the build keeps the blank figure.
    @Test public void keepsTheBlankFigureForModelsTheIconCannotDraw() throws Exception {
        java.util.Map<String, Change> changes = new java.util.LinkedHashMap<>();
        changes.put("no normals", scene -> primitive(scene).getJSONObject("attributes").remove("NORMAL"));
        changes.put("transparent material", scene -> at(scene, "materials", 0).put("alphaMode", "BLEND"));
        changes.put("only a print base", scene -> at(scene, "nodes", 1).put("name", "DishBase"));
        for (var change : changes.entrySet()) {
            JSONObject drawn = scene();
            change.getValue().apply(drawn);
            Files.write(model, model(drawn));
            FigurineInput.prepare(change.getKey(), model, reference, project);
            assertBlank();
            assertTrue(change.getKey(), link(project).contains("application-label:'" + change.getKey() + "'"));
            for (String packaged : new String[] {"model.glb", "reference.jpg", "figurine.json"}) {
                Files.delete(project.resolve("assets/figurine").resolve(packaged));
            }
        }
        byte[] flat = triangle();
        for (int at = flat.length - 44; at < flat.length - 8; at++) flat[at] = 0;
        Files.write(model, flat);
        FigurineInput.prepare("zero normals", model, null, project);
        assertBlank();
    }

    @Test public void aFailedRenderKeepsTheBlankFigure() throws Exception {
        FigurineInput.writeIcon(project, () -> {
            throw new IllegalStateException("render failed");
        });
        assertBlank();
        FigurineInput.writeIcon(project, () -> {
            throw new OutOfMemoryError("render ran out of memory");
        });
        assertBlank();
    }

    // The build goes on after five seconds and the late render is interrupted before it can publish.
    @Test public void aRenderPastTheBudgetCannotPublishLate() throws Exception {
        CountDownLatch interrupted = new CountDownLatch(1);
        long start = System.nanoTime();
        FigurineInput.writeIcon(project, () -> {
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException cancelled) {
                interrupted.countDown();
            }
            return Files.readAllBytes(project.resolve("res/drawable-nodpi/figurine_icon_plinth.png"));
        });
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(7));
        assertTrue(interrupted.await(1, TimeUnit.SECONDS));
        assertBlank();
    }

    @Test public void rejectsModelsTheViewerCannotShowOffline() throws Exception {
        FigurineInput.checkModel(model);
        JSONObject external = scene();
        external.getJSONArray("buffers").getJSONObject(0).put("uri", "model.bin");
        JSONObject draco = scene().put("extensionsRequired", new JSONArray().put("KHR_draco_mesh_compression"));
        JSONObject linked = scene().put("images", new JSONArray().put(new JSONObject().put("uri", "albedo.png")));
        JSONObject empty = scene().put("meshes", new JSONArray());
        byte[] truncated = triangle();
        truncated = java.util.Arrays.copyOf(truncated, truncated.length - 4);
        for (byte[] invalid : new byte[][] {model(external), model(draco), model(linked), model(empty), truncated,
                "not a model".getBytes(StandardCharsets.UTF_8)}) {
            Files.write(model, invalid);
            assertThrows(IllegalArgumentException.class, () -> FigurineInput.checkModel(model));
        }
    }

    private interface Change { void apply(JSONObject scene) throws Exception; }

    private static JSONObject at(JSONObject scene, String array, int index) throws Exception {
        return scene.getJSONArray(array).getJSONObject(index);
    }

    // Each is the valid triangle with one thing outside a static triangle mesh, or the loader would allocate unbacked.
    @Test public void rejectsModelsWithoutAShowableSurface() throws Exception {
        java.util.Map<String, Change> changes = new java.util.LinkedHashMap<>();
        changes.put("listed extension", scene -> scene.put("extensionsUsed", new JSONArray().put("KHR_materials_unlit")));
        changes.put("material extension", scene -> at(scene, "materials", 0).put("extensions",
                new JSONObject().put("KHR_materials_unlit", new JSONObject())));
        changes.put("interleaved view", scene -> at(scene, "bufferViews", 0).put("byteStride", 12));
        // Each offset is misaligned, though together they would be aligned.
        changes.put("misaligned offsets", scene -> {
            at(scene, "bufferViews", 1).put("byteOffset", 38);
            at(scene, "accessors", 1).put("byteOffset", 2).put("count", 2);
        });
        changes.put("numeric string", scene -> at(scene, "bufferViews", 0).put("byteLength", "36"));
        changes.put("fractional count", scene -> at(scene, "accessors", 1).put("count", 3.5));
        changes.put("normalized accessor", scene -> at(scene, "accessors", 1).put("normalized", true));
        changes.put("transformed node", scene -> at(scene, "nodes", 0).put("scale", new JSONArray().put(1).put(0).put(1)));
        changes.put("animations", scene -> scene.put("animations", new JSONArray()));
        changes.put("skins", scene -> scene.put("skins", new JSONArray()));
        changes.put("morph targets", scene -> primitive(scene).put("targets",
                new JSONArray().put(new JSONObject().put("POSITION", 1))));
        changes.put("sparse accessor", scene -> at(scene, "accessors", 1).put("sparse", new JSONObject().put("count", 1)));
        changes.put("no scenes", scene -> scene.remove("scenes"));
        changes.put("two scenes", scene -> scene.getJSONArray("scenes").put(new JSONObject().put("nodes", new JSONArray().put(1))));
        changes.put("missing default scene", scene -> scene.put("scene", 1));
        changes.put("empty scene", scene -> at(scene, "scenes", 0).put("nodes", new JSONArray()));
        changes.put("scene without a mesh", scene -> at(scene, "nodes", 1).remove("mesh"));
        changes.put("missing node", scene -> at(scene, "scenes", 0).put("nodes", new JSONArray().put(5)));
        changes.put("node cycle", scene -> at(scene, "nodes", 1).put("children", new JSONArray().put(0)));
        changes.put("mesh without primitives", scene -> at(scene, "meshes", 0).put("primitives", new JSONArray()));
        changes.put("lines", scene -> primitive(scene).put("mode", 1));
        changes.put("triangle strip", scene -> primitive(scene).put("mode", 5));
        changes.put("no POSITION", scene -> primitive(scene).getJSONObject("attributes").remove("POSITION"));
        changes.put("two-component POSITION", scene -> at(scene, "accessors", 0).put("type", "VEC2"));
        changes.put("missing accessor", scene -> primitive(scene).getJSONObject("attributes").put("NORMAL", 7));
        changes.put("two indices", scene -> at(scene, "accessors", 2).put("count", 2));
        changes.put("indices of a part triangle", scene -> {
            at(scene, "bufferViews", 2).put("byteLength", 8);
            at(scene, "accessors", 2).put("count", 4);
        });
        changes.put("index past the vertices", scene -> at(scene, "accessors", 0).put("count", 2));
        changes.put("unindexed part triangle", scene -> {
            primitive(scene).remove("indices");
            at(scene, "accessors", 0).put("count", 2);
        });
        changes.put("signed indices", scene -> at(scene, "accessors", 2).put("componentType", 5122));
        changes.put("accessor without a view", scene -> at(scene, "accessors", 1).remove("bufferView"));
        changes.put("accessors sharing a view", scene -> at(scene, "accessors", 1).put("bufferView", 0));
        changes.put("texture sharing an accessor's view", scene -> scene.put("images",
                new JSONArray().put(new JSONObject().put("bufferView", 1))));
        changes.put("accessor past its view", scene -> at(scene, "accessors", 0).put("count", 4));
        changes.put("view past the buffer", scene -> at(scene, "bufferViews", 2).put("byteLength", 200));
        changes.put("misaligned indices", scene -> at(scene, "bufferViews", 2).put("byteOffset", 73));
        for (var change : changes.entrySet()) {
            JSONObject invalid = scene();
            change.getValue().apply(invalid);
            Files.write(model, model(invalid));
            assertThrows(change.getKey(), IllegalArgumentException.class, () -> FigurineInput.checkModel(model));
        }
        JSONObject unindexed = scene();
        primitive(unindexed).remove("indices");
        Files.write(model, model(unindexed));
        FigurineInput.checkModel(model);
    }

    private static JSONObject primitive(JSONObject scene) throws Exception {
        return at(scene, "meshes", 0).getJSONArray("primitives").getJSONObject(0);
    }

    // The loader copies each named buffer view whole: views over the same bytes count once each, textures too.
    @Test public void boundsTheBufferViewsTheLoaderCopies() throws Exception {
        int binary = 20 << 20, vertices = 1024;
        byte[] image = png(1, 1);
        JSONObject scene = new JSONObject()
                .put("asset", new JSONObject().put("version", "2.0"))
                .put("buffers", new JSONArray().put(new JSONObject().put("byteLength", binary)))
                .put("scenes", new JSONArray().put(new JSONObject().put("nodes", new JSONArray().put(0))))
                .put("nodes", new JSONArray().put(new JSONObject().put("mesh", 0)));
        JSONArray views = new JSONArray(), accessors = new JSONArray();
        for (int i = 0; i < 2; i++) {
            views.put(new JSONObject().put("buffer", 0).put("byteOffset", vertices).put("byteLength", binary - vertices));
            accessors.put(new JSONObject().put("bufferView", i).put("componentType", 5126).put("type", "VEC3")
                    .put("count", (binary - vertices) / 36 * 3));
        }
        scene.put("bufferViews", views).put("accessors", accessors);
        scene.put("meshes", new JSONArray().put(new JSONObject().put("primitives", new JSONArray().put(
                new JSONObject().put("attributes", new JSONObject().put("POSITION", 0).put("NORMAL", 1))))));
        Files.write(model, sharedBytes(scene, binary, image, vertices));
        FigurineInput.checkModel(model);
        // The texture's view over the same 20 MiB takes the views past 56 MiB.
        views.put(new JSONObject().put("buffer", 0).put("byteLength", binary));
        scene.put("images", new JSONArray().put(new JSONObject().put("bufferView", 2).put("mimeType", "image/png")));
        Files.write(model, sharedBytes(scene, binary, image, vertices));
        assertThrows(IllegalArgumentException.class, () -> FigurineInput.checkModel(model));
    }

    // The picture at the start of the buffer, then the slanted triangle's positions at [vertices].
    private static byte[] sharedBytes(JSONObject scene, int binary, byte[] image, int vertices) {
        byte[] bytes = glb(scene, binary);
        System.arraycopy(image, 0, bytes, bytes.length - binary, image.length);
        ByteBuffer data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        data.position(bytes.length - binary + vertices);
        for (int x : new int[]{-1, 1, 0}) data.putFloat(x).putFloat(x == 0 ? 2 : 0).putFloat(x == 1 ? 1 : 0);
        return bytes;
    }

    // The viewer and the STL scale the model by its box: a flat or non-finite one is refused.
    @Test public void rejectsGeometryWithoutAFiniteBox() throws Exception {
        for (float z : new float[] {0, Float.NaN}) {
            byte[] bytes = triangle();
            ByteBuffer data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            for (int vertex = 0; vertex < 3; vertex++) data.putFloat(bytes.length - 80 + vertex * 12 + 8, z);
            Files.write(model, bytes);
            assertThrows(Float.toString(z), IllegalArgumentException.class, () -> FigurineInput.checkModel(model));
        }
    }

    // Only each texture's header is read: one wider or taller than 4096 pixels is refused, as is one unreadable.
    @Test public void boundsTheTexturesTheViewerDecodes() throws Exception {
        Files.write(model, textured(png(4096, 1)));
        FigurineInput.checkModel(model);
        for (byte[] invalid : new byte[][] {png(4097, 1), png(1, 4097), "not an image".getBytes(StandardCharsets.UTF_8)}) {
            Files.write(model, textured(invalid));
            assertThrows(IllegalArgumentException.class, () -> FigurineInput.checkModel(model));
        }
    }

    // Together the textures decode to at most 16 megapixels: four 2048×2048 maps, one more than Hyper3D's
    // three, fill it; a fifth is refused though each map alone is valid and all five compress to little.
    @Test public void boundsWhatTheTexturesDecodeToTogether() throws Exception {
        byte[] map = png(2048, 2048);
        Files.write(model, textured(map, map, map, map));
        FigurineInput.checkModel(model);
        Files.write(model, textured(map, map, map, map, map));
        assertThrows(IllegalArgumentException.class, () -> FigurineInput.checkModel(model));
    }

    // The triangle with its embedded textures, each in a view of its own, after its 80 bytes of geometry.
    private static byte[] textured(byte[]... images) throws Exception {
        JSONObject scene = scene();
        JSONArray views = scene.getJSONArray("bufferViews"), entries = new JSONArray();
        int length = 80;
        for (byte[] image : images) {
            entries.put(new JSONObject().put("bufferView", views.length()).put("mimeType", "image/png"));
            views.put(new JSONObject().put("buffer", 0).put("byteOffset", length).put("byteLength", image.length));
            length += image.length;
        }
        at(scene, "buffers", 0).put("byteLength", length);
        scene.put("images", entries);
        int binary = (length + 3) / 4 * 4;
        byte[] bytes = glb(scene, binary), geometry = triangle();
        System.arraycopy(geometry, geometry.length - 80, bytes, bytes.length - binary, 80);
        int at = bytes.length - binary + 80;
        for (byte[] image : images) {
            System.arraycopy(image, 0, bytes, at, image.length);
            at += image.length;
        }
        return bytes;
    }

    private static byte[] png(int width, int height) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, out));
        return out.toByteArray();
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
