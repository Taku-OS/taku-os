package org.agentos.nshgenui

/**
 * What shows that a project has drawn something of its own. The runtime puts up its root before the
 * script has run, a script can mount an empty tree, and `taku.ready` is only the script's word; none of
 * them is a first frame. It takes both a node that is there to be seen and pixels that show it.
 */
internal object FirstFrameEvidence {
    /** One view below the runtime's root, and the part of it the user can see. */
    class Node(val className: String, val text: CharSequence?, val description: CharSequence?, val visibleWidth: Int, val visibleHeight: Int)

    /**
     * The runtime's views that paint what they show and have no text to read. The classes are its own and
     * not public, so `tests/test_contract.py` and `test-host.sh` look for them in the pinned release.
     */
    val PAINTED = setOf("com.longbridge.nsh.ImageBox", "com.longbridge.nsh.CanvasBox", "com.longbridge.nsh.VideoBox")

    fun isContent(node: Node): Boolean = node.visibleWidth > 0 && node.visibleHeight > 0 &&
        (node.className in PAINTED || !node.text.isNullOrBlank() || !node.description.isNullOrBlank())

    /** Whether [pixels], taken where the content is, show more than one color and more than the [ground] it stands on. */
    fun paints(pixels: IntArray, ground: Int): Boolean {
        if (pixels.isEmpty()) return false
        val first = pixels[0]
        return pixels.any { differ(it, first) } && pixels.any { differ(it, ground) }
    }

    /** A copied pixel can be a step or two off through blending and scaling, which nobody sees. */
    private fun differ(one: Int, other: Int): Boolean {
        val alpha = one ushr 24
        if (alpha == 0 && other ushr 24 == 0) return false
        return (0..24 step 8).any { shift -> kotlin.math.abs((one ushr shift and 0xFF) - (other ushr shift and 0xFF)) > TOLERANCE }
    }

    private const val TOLERANCE = 6
}
