package android.hardware.display

class DisplayManager {
    val panel = android.view.Display()
    fun getDisplay(id: Int) = panel
}
