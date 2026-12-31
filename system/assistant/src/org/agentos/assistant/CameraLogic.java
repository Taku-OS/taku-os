package org.agentos.assistant;

import java.util.List;
import java.util.Set;

/** Camera selection, bounded output and input semantics without Android or JSON. */
public final class CameraLogic {
    public static final int MAX_DIMENSION = 4096;
    public static final int MAX_JPEG_BYTES = 32 * 1024 * 1024;
    public static final Set<String> ERRORS = Set.of("CAMERA_PERMISSION_DENIED", "MICROPHONE_PERMISSION_DENIED", "INVALID_VIDEO_DURATION", "CAMERA_PROVIDER_ERROR",
            "CAMERA_ACTION_UNSUPPORTED", "CAMERA_CONFIRMATION_REQUIRED", "CAMERA_SOURCE_UNAVAILABLE", "CAMERA_SERVICE_UNAVAILABLE",
            "CAMERA_NOT_FOUND", "CAMERA_BUSY", "CAMERA_IN_USE", "CAMERA_DISABLED", "CAMERA_DISCONNECTED",
            "CAMERA_CAPTURE_FAILED", "CAMERA_CAPTURE_TIMEOUT", "CAMERA_OUTPUT_UNSUPPORTED",
            "OPERATION_NOT_FOUND", "OPERATION_CANCELLED", "OPERATION_FAILED",
            "CAMERA_SAVE_TIMEOUT", "CAMERA_SAVE_FAILED", "CAMERA_SAVE_NOT_VERIFIED", "TORCH_UNAVAILABLE", "FLASH_UNAVAILABLE",
            "INVALID_LENS", "INVALID_FLASH_MODE", "INVALID_SAVE_DESTINATION", "INVALID_ARGUMENT",
            "INVALID_JSON", "REQUEST_TOO_LARGE", "RESULT_TOO_LARGE_NARROW_QUERY");

    public record LensInfo(String cameraId, String facing, boolean flashAvailable, int sensorOrientation,
            int maxWidth, int maxHeight) {}

    public static String lens(Object value) { return option(value, "back", Set.of("back", "front"), "INVALID_LENS"); }
    public static String flashMode(Object value) { return option(value, "auto", Set.of("auto", "on", "off"), "INVALID_FLASH_MODE"); }
    public static String saveTo(Object value) { return option(value, "camera", Set.of("camera", "taku"), "INVALID_SAVE_DESTINATION"); }
    public static String relativePath(String saveTo) { return saveTo(saveTo).equals("camera") ? "DCIM/Camera" : "Pictures/Taku"; }
    public static int durationSeconds(Object value) {
        if (value == null) return 5;
        if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() < 1 || ((Number) value).longValue() > 60)
            throw new IllegalArgumentException("INVALID_VIDEO_DURATION");
        return ((Number) value).intValue();
    }
    public static String videoPath(String saveTo) { return saveTo(saveTo).equals("camera") ? "DCIM/Camera" : "Movies/Taku"; }
    public static int[] chooseVideoSize(List<int[]> sizes) {
        return sizes.stream().filter(s -> s != null && s.length == 2 && s[0] > 0 && s[1] > 0
                && Math.max(s[0], s[1]) <= 1920 && Math.min(s[0], s[1]) <= 1080)
                .max(java.util.Comparator.comparingLong(CameraLogic::pixels)).map(int[]::clone)
                .orElseThrow(() -> new IllegalArgumentException("CAMERA_OUTPUT_UNSUPPORTED"));
    }
    public static boolean enabled(Object value) {
        if (!(value instanceof Boolean flag)) throw new IllegalArgumentException("INVALID_ARGUMENT");
        return flag;
    }
    public static String cameraId(Object value) {
        if (value == null) return null;
        if (!(value instanceof String id) || id.isBlank() || id.length() > 128
                || id.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                        || Character.getType(c) == Character.LINE_SEPARATOR || Character.getType(c) == Character.PARAGRAPH_SEPARATOR))
            throw new IllegalArgumentException("INVALID_ARGUMENT");
        return id;
    }
    private static String option(Object value, String fallback, Set<String> options, String code) {
        if (value == null) return fallback;
        if (!(value instanceof String text) || !options.contains(text)) throw new IllegalArgumentException(code);
        return text;
    }

    public static LensInfo selectCamera(List<LensInfo> cameras, String lens) {
        String facing = lens(lens);
        return cameras.stream().filter(camera -> camera.facing().equals(facing)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("CAMERA_NOT_FOUND"));
    }
    public static LensInfo selectTorch(List<LensInfo> cameras, String cameraId) {
        String id = cameraId(cameraId);
        if (id != null) return cameras.stream().filter(camera -> camera.cameraId().equals(id) && camera.flashAvailable())
                .findFirst().orElseThrow(() -> new IllegalArgumentException("TORCH_UNAVAILABLE"));
        return cameras.stream().filter(camera -> camera.flashAvailable() && camera.facing().equals("back")).findFirst()
                .orElseGet(() -> cameras.stream().filter(LensInfo::flashAvailable).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("TORCH_UNAVAILABLE")));
    }

    /** Prefer a sharp 4:3 output, but never sacrifice over half the available bounded pixel count. */
    public static int[] chooseJpegSize(List<int[]> sizes, int targetMaxDim) {
        int cap = Math.min(MAX_DIMENSION, targetMaxDim);
        int[] largest = null, fourThree = null;
        for (int[] size : sizes) {
            if (size == null || size.length != 2 || size[0] <= 0 || size[1] <= 0 || Math.max(size[0], size[1]) > cap) continue;
            if (largest == null || pixels(size) > pixels(largest)) largest = size;
            if (Math.max(size[0], size[1]) * 3L == Math.min(size[0], size[1]) * 4L
                    && (fourThree == null || pixels(size) > pixels(fourThree))) fourThree = size;
        }
        if (largest == null) throw new IllegalArgumentException("CAMERA_OUTPUT_UNSUPPORTED");
        return (fourThree != null && pixels(fourThree) * 2 >= pixels(largest) ? fourThree : largest).clone();
    }
    private static long pixels(int[] size) { return (long) size[0] * size[1]; }

    /** Camera2: (sensorOrientation + signed deviceRotation) % 360. Portrait rotation is zero
     * for BOTH facings; reversing the front sensor angle would rotate its JPEG upside down. */
    public static int jpegOrientation(int sensorOrientation, String facing) {
        if (!Set.of("back", "front", "external").contains(facing) || sensorOrientation % 90 != 0)
            throw new IllegalArgumentException("CAMERA_OUTPUT_UNSUPPORTED");
        return Math.floorMod(sensorOrientation, 360);
    }
    private CameraLogic() {}
}
