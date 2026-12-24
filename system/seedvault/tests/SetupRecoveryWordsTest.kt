// SPDX-License-Identifier: Apache-2.0
package com.stevesoltys.seedvault.ui.recoverycode

import com.stevesoltys.seedvault.ui.recoverycode.SetupRecoveryWords.Problem

internal fun testSetupRecoveryWords() {
    val words = listOf("abandon", "ability", "able", "about", "above", "absent", "zoo")
    check(SetupRecoveryWords.normalize("  Abandon \n") == "abandon")
    check(SetupRecoveryWords.normalize(null) == "")
    // BIP39 words are unique in four letters: only such a prefix stands for a word.
    check(SetupRecoveryWords.complete("aban", words) == "abandon")
    check(SetupRecoveryWords.complete("abou", words) == "about")
    check(SetupRecoveryWords.complete("abo", words) == "abo")
    check(SetupRecoveryWords.complete("able", words) == "able")
    check(SetupRecoveryWords.complete("abl", words) == "abl")
    check(SetupRecoveryWords.complete("zzzz", words) == "zzzz")
    check(SetupRecoveryWords.complete("", words) == "")
    val known = words.toSet()
    check(SetupRecoveryWords.firstProblem(listOf("able", "zoo"), known) == null)
    // Empty fields come first, then unknown words, each in field order.
    check(SetupRecoveryWords.firstProblem(listOf("nope", "zoo", ""), known) == (2 to Problem.EMPTY))
    check(SetupRecoveryWords.firstProblem(listOf("zoo", "nope", "nada"), known) == (1 to Problem.UNKNOWN))
    println("Setup recovery word tests passed")
}
