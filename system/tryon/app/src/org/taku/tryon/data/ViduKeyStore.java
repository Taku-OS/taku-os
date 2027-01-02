// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.data;

import android.content.Context;

/** Device-only AES-GCM store. Uses the existing Vidu alias and never shares the XMax key. */
public final class ViduKeyStore extends EncryptedKeyStore {
    public static final int MAX_KEY_LENGTH = 4096;
    private static final KeyRules RULES = new KeyRules(MAX_KEY_LENGTH,
            "(?:vda_)?[A-Za-z0-9_.~:/+=-]{8,}", "Check the Vidu key format.");
    public ViduKeyStore(Context context) {
        super(context, "private-vidu-credentials", "tryon-vidu-v1", RULES, "Add your Vidu key.");
    }
}
