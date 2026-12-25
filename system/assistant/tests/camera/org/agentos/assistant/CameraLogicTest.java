package org.agentos.assistant;

import java.util.Arrays;
import java.util.List;

public final class CameraLogicTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private static void fails(String code, Runnable work) {
        try { work.run(); throw new AssertionError("Expected " + code); }
        catch (IllegalArgumentException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    public static void main(String[] ignored) {
        check(CameraLogic.lens(null).equals("back") && CameraLogic.lens("front").equals("front"), "Lens defaults");
        check(CameraLogic.flashMode(null).equals("auto") && CameraLogic.flashMode("on").equals("on") && CameraLogic.flashMode("off").equals("off"), "Flash options");
        check(CameraLogic.relativePath(null).equals("DCIM/Camera") && CameraLogic.relativePath("taku").equals("Pictures/Taku"), "Fixed destinations");
        for (Object invalid : new Object[]{"", "BACK", "external", true, 1, new Object()}) fails("INVALID_LENS", () -> CameraLogic.lens(invalid));
        for (Object invalid : new Object[]{"", "always", "AUTO", false, 0}) fails("INVALID_FLASH_MODE", () -> CameraLogic.flashMode(invalid));
        for (Object invalid : new Object[]{"", "Pictures/Taku", "../", "CAMERA", false}) fails("INVALID_SAVE_DESTINATION", () -> CameraLogic.saveTo(invalid));
        check(CameraLogic.enabled(true) && !CameraLogic.enabled(false), "Boolean torch");
        for (Object invalid : new Object[]{null, "true", "false", 0, 1}) fails("INVALID_ARGUMENT", () -> CameraLogic.enabled(invalid));
        check(CameraLogic.cameraId(null) == null && CameraLogic.cameraId("usb:2").equals("usb:2"), "Optional opaque camera ID");
        for (Object invalid : new Object[]{"", " ", 1, "0\n", "0\u202e", "a\u2028b", "x".repeat(129)}) fails("INVALID_ARGUMENT", () -> CameraLogic.cameraId(invalid));
        var front = new CameraLogic.LensInfo("1", "front", true, 270, 4032, 3024);
        var external = new CameraLogic.LensInfo("usb", "external", true, 0, 1920, 1080);
        var backNoFlash = new CameraLogic.LensInfo("2", "back", false, 90, 4032, 3024);
        var back = new CameraLogic.LensInfo("0", "back", true, 90, 4032, 3024);
        var cameras = List.of(front, external, backNoFlash, back);
        check(CameraLogic.selectCamera(cameras, "back").equals(backNoFlash), "First matching facing, not flash preference");
        check(CameraLogic.selectCamera(cameras, "front").equals(front), "Front selection");
        fails("CAMERA_NOT_FOUND", () -> CameraLogic.selectCamera(List.of(external), "back"));
        fails("INVALID_LENS", () -> CameraLogic.selectCamera(cameras, "external"));
        check(CameraLogic.selectTorch(cameras, null).equals(back), "Back flash preferred");
        check(CameraLogic.selectTorch(List.of(front, external), null).equals(front), "Fallback to first flash camera");
        check(CameraLogic.selectTorch(cameras, "usb").equals(external), "Exact torch ID");
        fails("TORCH_UNAVAILABLE", () -> CameraLogic.selectTorch(cameras, "2"));
        fails("TORCH_UNAVAILABLE", () -> CameraLogic.selectTorch(cameras, "missing"));
        fails("TORCH_UNAVAILABLE", () -> CameraLogic.selectTorch(List.of(backNoFlash), null));
        fails("TORCH_UNAVAILABLE", () -> CameraLogic.selectTorch(List.of(), null));
        var sizes = List.of(new int[]{8000, 6000}, new int[]{4032, 3024}, new int[]{3840, 2160}, new int[]{2048, 1536}, new int[]{640, 480});
        check(Arrays.equals(CameraLogic.chooseJpegSize(sizes, 4032), new int[]{4032, 3024}), "Sharp bounded 4:3");
        check(Arrays.equals(CameraLogic.chooseJpegSize(sizes, 2048), new int[]{2048, 1536}), "Requested smaller cap");
        check(Arrays.equals(CameraLogic.chooseJpegSize(sizes, Integer.MAX_VALUE), new int[]{4032, 3024}), "Hard cap cannot be bypassed");
        check(Arrays.equals(CameraLogic.chooseJpegSize(List.of(new int[]{3840, 2160}, new int[]{640, 480}), 4096), new int[]{3840, 2160}), "Do not sacrifice sharpness for 4:3");
        check(Arrays.equals(CameraLogic.chooseJpegSize(List.of(new int[]{4032, 2268}, new int[]{3264, 2448}), 4032), new int[]{3264, 2448}), "Reasonably sharp 4:3 preferred");
        fails("CAMERA_OUTPUT_UNSUPPORTED", () -> CameraLogic.chooseJpegSize(List.of(new int[]{8000, 6000}), 4032));
        fails("CAMERA_OUTPUT_UNSUPPORTED", () -> CameraLogic.chooseJpegSize(List.of(new int[]{0, 1}, new int[]{1}, new int[]{-1, 2}), 4096));
        fails("CAMERA_OUTPUT_UNSUPPORTED", () -> CameraLogic.chooseJpegSize(sizes, 0));
        int[] source = {2048, 1536}; CameraLogic.chooseJpegSize(List.of(source), 2048)[0] = 1;
        check(source[0] == 2048, "No alias to input dimensions");
        for (int orientation : new int[]{0, 90, 180, 270}) for (String facing : new String[]{"back", "front", "external"})
            check(CameraLogic.jpegOrientation(orientation, facing) == orientation, "Portrait orientation " + facing + " " + orientation);
        check(CameraLogic.jpegOrientation(-90, "front") == 270, "Normalize rotation");
        fails("CAMERA_OUTPUT_UNSUPPORTED", () -> CameraLogic.jpegOrientation(45, "back"));
        System.out.println("CameraLogicTest: " + checks + " checks passed");
    }
}
