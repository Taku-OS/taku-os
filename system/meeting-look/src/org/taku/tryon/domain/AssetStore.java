// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.domain;

import java.io.IOException;

/**
 * Implementations must be thread-safe and resolve only app-owned imported assets. An imported
 * ID is immutable: replacing an image allocates a new ID instead of changing the old content.
 */
public interface AssetStore {
    Asset get(String id) throws IOException;
    void put(Asset asset) throws IOException;
}
