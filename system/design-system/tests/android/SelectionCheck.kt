// SPDX-License-Identifier: Apache-2.0
package org.agentos.design

/** Runs the filter bar's selection rules and the avatar's initial on the JVM, compiled with the library for its internal API. */
object SelectionCheck {
    private var checks = 0

    private fun expect(actual: Any?, expected: Any?, message: String) {
        if (actual != expected) throw AssertionError("$message: expected $expected, got $actual")
        checks++
    }

    @JvmStatic
    fun main(args: Array<String>) {
        expect(SelectionRules.tapped(setOf(0), 2, multiple = false), setOf(2), "A single choice moves to the tapped filter")
        expect(SelectionRules.tapped(setOf(2), 2, multiple = false), setOf(2), "and cannot be turned off")
        expect(SelectionRules.tapped(setOf(0), 2, multiple = true), setOf(0, 2), "A multiple choice adds the tapped filter")
        expect(SelectionRules.tapped(setOf(0, 2), 0, multiple = true), setOf(2), "and a second tap removes it")
        expect(SelectionRules.tapped(setOf(2), 2, multiple = true), emptySet<Int>(), "down to none")
        expect(SelectionRules.valid(setOf(3, 1), 4, multiple = false), setOf(1), "Going back to a single choice keeps the first")
        expect(SelectionRules.valid(setOf(3, 1, 9, -1), 4, multiple = true).toList(), listOf(1, 3), "Filters that do not exist are dropped")

        expect(NameInitial.of("alex morgan"), "A", "A Latin name gives its capital")
        expect(NameInitial.of("  小林"), "小", "A Chinese name its first character")
        expect(NameInitial.of("e\u0301va"), "E\u0301", "An accent stays on its letter")
        expect(NameInitial.of("\uD83D\uDC31 cat"), "\uD83D\uDC31", "An emoji stays whole")
        expect(NameInitial.of(" ") + NameInitial.of(null), "", "No name gives no initial")
        println("Design-system Android selection and initials: $checks checks passed")
    }
}
