package android.graphics

object Color { const val WHITE = -1 }
object PixelFormat { const val TRANSLUCENT = -3 }

class Rect(var left:Int=0, var top:Int=0, var right:Int=0, var bottom:Int=0) {
    fun width() = right - left
    fun height() = bottom - top
    val isEmpty get() = width() <= 0 || height() <= 0
    fun offsetTo(x:Int, y:Int) { right = x + width(); bottom = y + height(); left = x; top = y }
    fun contains(r:Rect) = r.left >= left && r.top >= top && r.right <= right && r.bottom <= bottom
    companion object {
        fun intersects(a:Rect,b:Rect) = a.right > b.left && b.right > a.left && a.bottom > b.top && b.bottom > a.top
    }
}
class RectF(val src:Rect) {
    fun round(out:Rect) { out.left=src.left; out.top=src.top; out.right=src.right; out.bottom=src.bottom }
}
class Matrix { fun mapRect(r:RectF) {} }

class Region(val rects: List<Rect> = emptyList())
class RegionIterator(region: Region) {
    private val parts = region.rects.iterator()
    fun next(out: Rect): Boolean {
        if (!parts.hasNext()) return false
        val r = parts.next()
        out.left = r.left; out.right = r.right; out.top = r.top; out.bottom = r.bottom
        return true
    }
}
