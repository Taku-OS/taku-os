// SPDX-License-Identifier: Apache-2.0
package com.stevesoltys.seedvault.ui.recoverycode

import java.util.Locale

/** Pure checks for the setup recovery-code page. Seedvault still validates the checksum. */
internal object SetupRecoveryWords {
    enum class Problem { EMPTY, UNKNOWN }

    /** Recovery words are lower-case ASCII. Surrounding spaces and capitals are typing noise. */
    fun normalize(input: CharSequence?): String = input?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()

    /**
     * BIP39 English words are unique in their first four letters, so a prefix of four or more
     * letters that matches exactly one word stands for that word. Anything else stays as typed.
     */
    fun complete(input: String, words: Collection<String>): String {
        if (input.length < 4 || input in words) return input
        return words.singleOrNull { it.startsWith(input) } ?: input
    }

    /** The first word that blocks validation, in field order, or null when all are known. */
    fun firstProblem(input: List<String>, words: Set<String>): Pair<Int, Problem>? {
        input.forEachIndexed { i, word -> if (word.isEmpty()) return i to Problem.EMPTY }
        input.forEachIndexed { i, word -> if (word !in words) return i to Problem.UNKNOWN }
        return null
    }
}
