package org.taku.surf

/** SurfState.kt's error type; the rest of that file needs Android and the whole app. */
internal class SurfError(val code: String, message: String) : RuntimeException(message)
