package org.agentos.assistant

import android.content.Context

/** Stands in for the signed-in Taku account, which these tests name themselves. */
internal class TakuAuthManager private constructor() {
    val localAccountSubject: String get() = throw UnsupportedOperationException()

    companion object {
        fun get(context: Context) = TakuAuthManager()
    }
}
