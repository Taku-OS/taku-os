// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.context.contract;

/** New, versioned local application contract; not an existing Taku SDK method. */
public final class TryOnImportContract {
    private TryOnImportContract() {}
    public static final String VERSION="taku.tryon.import.v1";
    public static final String EXTRA_VERSION="org.taku.tryon.extra.IMPORT_VERSION";
    public static final String EXTRA_SNAPSHOT_ID="org.taku.tryon.extra.SNAPSHOT_ID";
    public static final String EXTRA_SOURCE_PACKAGE="org.taku.tryon.extra.SOURCE_PACKAGE";
    public static final String EXTRA_CAPTURED_AT="org.taku.tryon.extra.CAPTURED_AT";
    public static final String EXTRA_EXPIRES_AT="org.taku.tryon.extra.EXPIRES_AT";
    public static final String EXTRA_REGION="org.taku.tryon.extra.REGION";
    public static final String ACTIVITY="org.taku.tryon.ImportActivity";
}
