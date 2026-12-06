// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.data;

import android.content.Context;

/** The XMax key, kept apart from the fal keys. Storage is EncryptedKeyStore. */
public final class XmaxKeyStore extends EncryptedKeyStore {
    public static final int MAX_KEY_LENGTH = 4096;
    static final KeyRules RULES = new KeyRules(MAX_KEY_LENGTH, "[A-Za-z0-9_.~:/+=-]+", "请检查 XMax Key 的格式");

    public XmaxKeyStore(Context context) {
        super(context, "private-xmax-credentials", "tryon-xmax-v1", RULES, "请先配置你自己的 XMax Key");
    }
}
