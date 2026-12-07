// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;

/** The user's on-screen confirmation that clears a latched emergency stop. Not exported. */
public final class ConfirmActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        new AlertDialog.Builder(this)
                .setTitle(R.string.clear_title)
                .setMessage(R.string.clear_body)
                .setPositiveButton(R.string.clear, (dialog, which) -> HardwareBroker.get(this).clearConfirmedByUser())
                .setNegativeButton(R.string.cancel, null)
                .setOnDismissListener(dialog -> finish())
                .show();
    }
}
