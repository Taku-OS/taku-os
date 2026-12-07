// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

private fun check(name: String, condition: Boolean) { if(!condition) throw AssertionError(name) }

fun main() {
    val pixel = listOf(4080 to 3072, 1920 to 1080, 1280 to 720, 720 to 480, 640 to 480, 320 to 240)
    check("largest size within the long side", LiveCameraPolicy.consumerSize(pixel, 720) == (720 to 480))
    check("portrait sizes use their long side", LiveCameraPolicy.consumerSize(listOf(480 to 720, 1080 to 1920), 720) == (480 to 720))
    check("smallest size when none fits", LiveCameraPolicy.consumerSize(listOf(1920 to 1080, 1280 to 960), 720) == (1280 to 960))
    check("no sizes", LiveCameraPolicy.consumerSize(emptyList(), 720) == null)
    println("LiveCameraPolicyTest passed")
}
