// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/** How Live Talk picks its camera stream from the sizes the hardware broker offers its consumers. */
internal object LiveCameraPolicy {
    /** The largest size whose long side fits [maxLongSide], else the smallest offered; null when none is. */
    fun consumerSize(sizes: List<Pair<Int, Int>>, maxLongSide: Int): Pair<Int, Int>? =
        sizes.filter { maxOf(it.first, it.second) <= maxLongSide }.maxByOrNull { it.first * it.second }
            ?: sizes.minByOrNull { it.first * it.second }
}
