package org.agentos.agent.home.ui.assistant

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.agentos.agent.home.assistant.OutfitCandidate
import org.agentos.agent.home.assistant.OutfitChoice
import org.agentos.agent.home.assistant.OutfitSelection
import org.agentos.agent.home.assistant.OutfitTarget
import org.tensorflow.lite.Interpreter

/** One invocation, one in-memory frame. No device downloads, services or image persistence. */
internal object GarmentDetector {
  private const val EDGE = 224
  private const val ASSET = "efficientnet_lite0.tflite"

  // Classify once while the system composer opens. Only geometry and scores survive
  // until the Agent supplies the target, so switching targets needs no second inference.
  class Analysis(private val boxes: List<Rect>, private val scores: List<ByteArray>) {
    fun select(width: Int, height: Int, area: Rect, target: OutfitTarget): OutfitSelection {
      fun selection(box: Rect, choice: OutfitChoice) =
        OutfitSelection(width, height, box.left, box.top, box.right, box.bottom, choice)
      val manual = selection(area, OutfitChoice.Required)
      fun selectable(rect: Rect) = minOf(rect.width(), rect.height()) >= OutfitSpan.MIN_EDGE
      val box = GarmentMatch.unique(target, scores)?.let(boxes::get)
      if (box != null && selectable(box)) return selection(box, OutfitChoice.Automatic)
      val choices = GarmentMatch.possible(target, scores).map(boxes::get).filter(::selectable)
      if (choices.size < 2) return manual
      return manual.copy(candidates = choices.sortedWith(compareBy({ it.top }, { it.left })).map {
        OutfitCandidate(it.left, it.top, it.right, it.bottom)
      })
    }
  }

  val manual = Analysis(emptyList(), emptyList())

  fun area(image: Bitmap): Rect {
    val x = OutfitSpan.suggest(image.width, image.height, false, image::getPixel)
    val y = OutfitSpan.suggest(image.height, image.width, true) { row, col -> image.getPixel(col, row) }
    return Rect(x.start, y.start, x.end, y.end)
  }

  suspend fun analyze(assets: AssetManager, bytes: ByteArray): Analysis {
    return try {
      val image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return manual
      try {
        if (minOf(image.width, image.height) < OutfitSpan.MIN_EDGE) return manual
        val boxes = regions(image, area(image))
        if (boxes.size !in 1..6) return manual
        currentCoroutineContext().ensureActive()
        Analysis(boxes, classify(assets, image, boxes))
      } finally {
        image.recycle()
      }
    } catch (e: Exception) {
      currentCoroutineContext().ensureActive()
      Log.w("GarmentDetector", "Manual selection: ${e.javaClass.simpleName}")
      return manual
    } catch (_: LinkageError) {
      return manual // Incompatible native runtime. Keep the manual editor usable.
    }
  }

  private fun regions(image: Bitmap, area: Rect): List<Rect> {
    val scale = minOf(1f, 384f / maxOf(area.width(), area.height()))
    val w = (area.width() * scale).roundToInt()
    val h = (area.height() * scale).roundToInt()
    val sample = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val pixels = IntArray(w * h)
    try {
      Canvas(sample).drawBitmap(image, area, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
      sample.getPixels(pixels, 0, w, 0, 0, w, h)
    } finally {
      sample.recycle()
    }
    val regions = GarmentRegions.find(pixels, w, h)
    pixels.fill(0)
    return regions.map {
      Rect(area.left + it.left * area.width() / w, area.top + it.top * area.height() / h,
        area.left + it.right * area.width() / w, area.top + it.bottom * area.height() / h)
    }
  }

  private suspend fun classify(assets: AssetManager, image: Bitmap, boxes: List<Rect>): List<ByteArray> {
    val model = assets.open(ASSET).use { input ->
      val bytes = input.readBytes()
      ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).apply { put(bytes); rewind() }
    }
    val bitmap = Bitmap.createBitmap(EDGE, EDGE, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    val pixels = IntArray(EDGE * EDGE)
    val rgb = ByteArray(pixels.size * 3)
    val input = ByteBuffer.wrap(rgb)
    try {
      Interpreter(model, Interpreter.Options().setNumThreads(2)).use { classifier ->
        return boxes.map { box ->
          currentCoroutineContext().ensureActive()
          // Pad to square instead of stretching a slim jacket. The pinned model consumes
          // unsigned RGB bytes and emits 1000 uint8 scores without a background class.
          val scale = EDGE.toFloat() / maxOf(box.width(), box.height())
          val x = ((EDGE - box.width() * scale) / 2).roundToInt()
          val y = ((EDGE - box.height() * scale) / 2).roundToInt()
          canvas.drawColor(image.getPixel(box.left, box.top))
          canvas.drawBitmap(image, box, Rect(x, y, EDGE - x, EDGE - y), paint)
          bitmap.getPixels(pixels, 0, EDGE, 0, 0, EDGE, EDGE)
          var i = 0
          for (pixel in pixels) {
            rgb[i++] = (pixel shr 16).toByte()
            rgb[i++] = (pixel shr 8).toByte()
            rgb[i++] = pixel.toByte()
          }
          val output = Array(1) { ByteArray(1000) }
          input.rewind()
          classifier.run(input, output)
          output[0]
        }
      }
    } finally {
      bitmap.recycle()
      pixels.fill(0)
      rgb.fill(0)
    }
  }
}
