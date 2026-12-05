// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.data;

import android.content.Context;

/** The fal keys: Lucy's, and a separate one for reference matting. Storage is EncryptedKeyStore. */
public final class FalKeyStore extends EncryptedKeyStore {
    public static final int MAX_KEY_LENGTH = 1024;
    static final KeyRules RULES = new KeyRules(MAX_KEY_LENGTH, "[A-Za-z0-9_:.-]+", "请检查 fal Key 的格式");
    private static final String MATTING_PREFERENCES = "private-matting-credentials";
    private static final String MATTING_ALIAS = "tryon-fal-matting-v1";

    public FalKeyStore(Context context) {
        this(context, "private-credentials", "tryon-fal-v1");
    }

    /** Separate key for the optional TikTok reference preprocessing request. */
    public static FalKeyStore forMatting(Context context) {
        return new FalKeyStore(context, MATTING_PREFERENCES, MATTING_ALIAS);
    }

    private FalKeyStore(Context context, String preferencesName, String alias) {
        super(context, preferencesName, alias, RULES, "请先配置你自己的 fal Key");
    }
}
