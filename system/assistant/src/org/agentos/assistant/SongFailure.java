// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant;

/** Only locally defined stage/code pairs cross the tool boundary. */
final class SongFailure extends Exception {
    final String stage, code;

    SongFailure(String stage, String code) {
        super(code);
        this.stage = stage;
        this.code = code;
    }
}
