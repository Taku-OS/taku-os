// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private fun near(a: Float, b: Double) = abs(a - b) < 1e-4
private fun cosOf(degrees: Int) = cos(Math.toRadians(degrees.toDouble())).roundToInt()
private fun sinOf(degrees: Int) = sin(Math.toRadians(degrees.toDouble())).roundToInt()
/** Where the 2x2 texture transform sends a centred output coordinate. */
private fun FloatArray.at(x: Double, y: Double) = (this[0] * x + this[1] * y) to (this[2] * x + this[3] * y)

/**
 * Camera orientation, sizing and pacing rules (pure, no Android). The drawing itself needs a device;
 * what is checked here is that the numbers handed to the renderer are right for every way a phone
 * can be held, for a 90 degree (Pixel 9 rear) and a 270 degree sensor, back and front.
 */
fun main() {
    val quarters = listOf(0, 90, 180, 270)

    // Rotation that makes the raw sensor image upright, per CameraCharacteristics.JPEG_ORIENTATION.
    for((sensor, front, rotations) in listOf(
        Triple(90, false, listOf(90, 180, 270, 0)), Triple(270, false, listOf(270, 0, 90, 180)),
        Triple(270, true, listOf(270, 180, 90, 0)), Triple(90, true, listOf(90, 0, 270, 180))))
        check(quarters.map { LiveCameraPolicy.rotationDegrees(sensor, it, front) } == rotations) { "sensor=$sensor front=$front" }

    // Pixel 9 rear camera (sensor 90): portrait is drawn a quarter turn, landscape with the right edge up as is.
    check(LiveCameraPolicy.rotationDegrees(90, 0, false) == 90 && LiveCameraPolicy.encodedSize(640, 360, 90, 720) == (352 to 640))
    check(LiveCameraPolicy.rotationDegrees(90, 270, false) == 0 && LiveCameraPolicy.encodedSize(640, 360, 0, 720) == (640 to 352))
    check(LiveCameraPolicy.rotationDegrees(90, 90, false) == 180 && LiveCameraPolicy.encodedSize(640, 360, 180, 720) == (640 to 352))
    check(LiveCameraPolicy.rotationDegrees(90, 180, false) == 270 && LiveCameraPolicy.encodedSize(640, 360, 270, 720) == (352 to 640))
    println("PASS rotation: 90 and 270 degree sensors, back and front, all four ways of holding the phone")

    // What is left for the renderer once SurfaceTexture has applied the sensor's mounting angle,
    // checked against the scene itself. In the natural-pose image a back camera sees the world turned
    // counter-clockwise by the phone's clockwise turn; a front camera (unmirrored) sees it turned clockwise.
    for(sensor in listOf(90, 270)) for(front in listOf(false, true)) for(device in quarters) {
        val turn = LiveCameraPolicy.textureRotation(sensor, device, front)
        check(turn == if(front) Math.floorMod(-device, 360) else device) { "texture rotation sensor=$sensor front=$front device=$device" }
        val matrix = LiveCameraPolicy.transform(turn, 1f, 1f)
        val sign = if(front) -1 else 1
        val up = (-sign * sinOf(device)) * 0.5 to cosOf(device) * 0.5
        val right = cosOf(device) * 0.5 to (sign * sinOf(device)) * 0.5
        // The top of the output must show where "up" is in the scene, and its right edge the scene's right: no mirror.
        val top = matrix.at(0.0, 0.5)
        val side = matrix.at(0.5, 0.0)
        check(abs(top.first - up.first) < 1e-6 && abs(top.second - up.second) < 1e-6) { "up sensor=$sensor front=$front device=$device: $top vs $up" }
        check(abs(side.first - right.first) < 1e-6 && abs(side.second - right.second) < 1e-6) { "right sensor=$sensor front=$front device=$device: $side vs $right" }
    }
    // A clockwise quarter turn brings the image's left edge to the top of the output.
    check(LiveCameraPolicy.transform(90, 1f, 1f).at(0.0, 0.5) == (-0.5 to 0.0))
    check(LiveCameraPolicy.transform(450, 1f, 1f).contentEquals(LiveCameraPolicy.transform(90, 1f, 1f)))
    check(runCatching { LiveCameraPolicy.transform(45, 1f, 1f) }.exceptionOrNull() is IllegalArgumentException)
    // The crop narrows the output axes before the turn: the corner of the output samples inside the image.
    val cropped = LiveCameraPolicy.transform(90, 0.5f, 1f).at(0.5, 0.5)
    check(cropped == (-0.5 to 0.25)) { "crop then turn: $cropped" }
    println("PASS texture transform: output up and right follow the scene for every orientation; crop applied before the turn")

    // Display rotation fallback: the UI turns against the phone.
    check((0..3).map(LiveCameraPolicy::deviceOrientation) == listOf(0, 270, 180, 90))

    // Snapping with hysteresis: 15 degrees past the midpoint, wrap-around included; a flat phone keeps the last value.
    check(LiveCameraPolicy.snap(-1, 100) == 90 && LiveCameraPolicy.snap(-1, 350) == 0 && LiveCameraPolicy.snap(-1, 44) == 0)
    check(LiveCameraPolicy.snap(0, 44) == 0 && LiveCameraPolicy.snap(0, 46) == 0 && LiveCameraPolicy.snap(0, 60) == 0 && LiveCameraPolicy.snap(0, 61) == 90)
    check(LiveCameraPolicy.snap(90, 31) == 90 && LiveCameraPolicy.snap(90, 29) == 0 && LiveCameraPolicy.snap(90, 149) == 90 && LiveCameraPolicy.snap(90, 151) == 180)
    check(LiveCameraPolicy.snap(0, 300) == 0 && LiveCameraPolicy.snap(0, 299) == 270 && LiveCameraPolicy.snap(270, 350) == 0 && LiveCameraPolicy.snap(270, 329) == 270)
    check(LiveCameraPolicy.snap(0, 180) == 180 && LiveCameraPolicy.snap(180, 359) == 0)
    check(LiveCameraPolicy.snap(270, -1) == 270 && LiveCameraPolicy.snap(90, 360) == 90)
    var held = 0
    for(reading in listOf(40, 50, 44, 55, 46, 58, 41)) held = LiveCameraPolicy.snap(held, reading)
    check(held == 0) { "a phone wobbling around 45 degrees must not flip" }
    for(reading in listOf(62, 50, 40, 31)) { held = LiveCameraPolicy.snap(held, reading); check(held == 90) { "turned once, it stays until 15 degrees past the midpoint back" } }
    check(LiveCameraPolicy.snap(held, 29) == 0)
    println("PASS orientation snapping: quarter turns with 15 degree hysteresis, wrap-around, flat phone")

    // Camera size: 640x360 where the camera has it, else the smallest larger 16:9 size, else any shape.
    val pixel = listOf(4032 to 3024, 1920 to 1080, 1280 to 720, 720 to 480, 640 to 480, 640 to 360, 352 to 288, 320 to 240, 176 to 144)
    check(LiveCameraPolicy.chooseSize(pixel, 720) == (640 to 360))
    check(LiveCameraPolicy.chooseSize(listOf(1920 to 1080, 1280 to 720, 640 to 480, 320 to 180), 720) == (1280 to 720))
    check(LiveCameraPolicy.chooseSize(listOf(1024 to 768, 640 to 480, 320 to 240), 720) == (640 to 480))
    check(LiveCameraPolicy.chooseSize(listOf(1600 to 1200, 1024 to 768), 720) == (1024 to 768))
    check(LiveCameraPolicy.chooseSize(listOf(320 to 240, 176 to 144), 720) == (320 to 240))
    check(LiveCameraPolicy.chooseSize(emptyList(), 720) == null && LiveCameraPolicy.chooseSize(listOf(0 to 0), 720) == null)
    // Encoded size: sides swap with a quarter turn, the long side is capped, both are multiples of 16.
    check(LiveCameraPolicy.encodedSize(1280, 720, 0, 720) == (720 to 400) && LiveCameraPolicy.encodedSize(1280, 720, 90, 720) == (400 to 720))
    check(LiveCameraPolicy.encodedSize(640, 480, 270, 720) == (480 to 640) && LiveCameraPolicy.encodedSize(640, 480, 180, 720) == (640 to 480))
    for(rotation in quarters) LiveCameraPolicy.encodedSize(1920, 1080, rotation, 720).let { (w, h) -> check(maxOf(w, h) <= 720 && w % 16 == 0 && h % 16 == 0) }
    println("PASS sizes: 640x360 preferred, larger sizes scaled to a 720 long side, sides swapped by a quarter turn")

    // Centre crop only trims the excess; the viewfinder letterboxes the whole picture.
    LiveCameraPolicy.crop(360, 640, 352, 640).let { (x, y) -> check(near(x, 0.55 / 0.5625) && y == 1f) { "portrait crop $x $y" } }
    LiveCameraPolicy.crop(640, 360, 640, 352).let { (x, y) -> check(x == 1f && near(y, (640.0 / 360) / (640.0 / 352))) { "landscape crop $x $y" } }
    check(LiveCameraPolicy.crop(640, 480, 640, 480) == (1f to 1f))
    check(LiveCameraPolicy.fit(640, 352, 1080, 1920).contentEquals(intArrayOf(0, 663, 1080, 594)))
    check(LiveCameraPolicy.fit(352, 640, 1080, 1080).contentEquals(intArrayOf(243, 0, 594, 1080)))
    check(LiveCameraPolicy.fit(640, 360, 1280, 720).contentEquals(intArrayOf(0, 0, 1280, 720)))
    println("PASS framing: centre crop for the encoder, letterbox for the viewfinder")

    // Pacing: a 30 FPS camera yields exactly the asked rate on average, never a burst after a stall.
    val period = 33_333_333L
    for(fps in 1..5) {
        var due = 0L
        val encoded = ArrayList<Long>()
        for(frame in 0 until 300) {
            val now = 1_000_000_000L + frame * period
            val next = LiveCameraPolicy.pace(due, now, fps)
            if(next >= 0L) { due = next; encoded.add(now) }
        }
        check(encoded.size == fps * 10) { "fps=$fps encoded ${encoded.size} of 300 frames in 10 s" }
        check(encoded.zipWithNext().all { (a, b) -> b - a >= 1_000_000_000L / fps - period }) { "fps=$fps frames too close" }
    }
    var due = LiveCameraPolicy.pace(0L, 5_000_000_000L, 4)
    check(due == 5_250_000_000L && LiveCameraPolicy.pace(due, 5_100_000_000L, 4) == -1L)
    // Three seconds without a frame: the next one is encoded and the grid restarts from it.
    due = LiveCameraPolicy.pace(due, 8_250_000_000L, 4)
    check(due == 8_500_000_000L && LiveCameraPolicy.pace(due, 8_283_333_333L, 4) == -1L)
    check(runCatching { LiveCameraPolicy.pace(0L, 0L, 0) }.exceptionOrNull() is IllegalArgumentException)
    // JPEG pictures (CON608-R1-M3): a reader may pad its rows, and the padding after the last row need not exist.
    // Three layouts of the same 3 x 2 picture give the same tightly packed pixels.
    val picture = ByteArray(3 * 2 * 4) { (it + 1).toByte() }
    fun plane(rowStride: Int, lastRowPadded: Boolean, lead: Int = 0): java.nio.ByteBuffer {
        val size = if(lastRowPadded) rowStride * 2 else rowStride + 12
        val buffer = java.nio.ByteBuffer.allocate(lead + size)
        for(i in 0 until lead + size) buffer.put(i, 0x55)
        for(y in 0 until 2) for(x in 0 until 12) buffer.put(lead + y * rowStride + x, picture[y * 12 + x])
        buffer.position(lead)
        return buffer
    }
    for((name, source) in listOf("no padding" to plane(12, true), "every row padded" to plane(32, true), "last row not padded" to plane(32, false),
        "read from the buffer's position" to plane(32, false, lead = 8))) {
        val out = java.nio.ByteBuffer.allocateDirect(24)
        val position = source.position(); val limit = source.limit()
        LiveCameraPolicy.packRows(source, if(name == "no padding") 12 else 32, 4, 3, 2, out)
        check(out.remaining() == 24 && ByteArray(24).also { out.get(it) }.contentEquals(picture)) { "$name: the picture's own pixels, tightly packed" }
        check(source.position() == position && source.limit() == limit) { "$name: the plane is left as it was" }
    }
    check(plane(32, false).remaining() == 44 && 44 < 32 * 2) { "the short layout really is shorter than rows x stride" }
    val out = java.nio.ByteBuffer.allocateDirect(24)
    for((name, bad) in listOf<Pair<String, () -> Unit>>(
        "three bytes a pixel" to { LiveCameraPolicy.packRows(plane(12, true), 12, 3, 3, 2, out) },
        "rows shorter than the picture" to { LiveCameraPolicy.packRows(plane(12, true), 8, 4, 3, 2, out) },
        "a buffer that ends inside the last row" to { LiveCameraPolicy.packRows(plane(32, false).apply { limit(limit() - 1) }, 32, 4, 3, 2, out) },
        "an output that is too small" to { LiveCameraPolicy.packRows(plane(12, true), 12, 4, 3, 2, java.nio.ByteBuffer.allocate(23)) }))
        check(runCatching(bad).exceptionOrNull() is IllegalArgumentException) { "$name is refused" }
    check(LiveCameraPolicy.JPEG_STEPS.first() == (1 to 75) && LiveCameraPolicy.JPEG_STEPS.zipWithNext().all { (a, b) -> b.first > a.first || b.first == a.first && b.second < a.second } &&
        LiveCameraPolicy.JPEG_STEPS.all { it.first in setOf(1, 2, 4) && it.second in 30..75 }) { "a picture over its budget gets softer first, then smaller" }
    println("PASS LiveCameraPolicyTest: rotation, texture transform, snapping, sizes, framing, pacing, picture rows with and without padding, and the JPEG budget steps")
}
