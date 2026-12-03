// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.domain;

/** An imported private file. localPath must never be returned by a public app API. */
public final class Asset {
    public final String id;
    public final String mimeType;
    public final String localPath;
    public final String sha256;
    public final long byteCount;
    public final int width;
    public final int height;
    public final long createdAt;

    public Asset(String id, String mimeType, String localPath, String sha256,
                 long byteCount, int width, int height, long createdAt) {
        this.id = required(id, "id");
        this.mimeType = required(mimeType, "mimeType");
        this.localPath = required(localPath, "localPath");
        this.sha256 = required(sha256, "sha256");
        if (byteCount <= 0 || width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Asset size and dimensions must be positive");
        }
        this.byteCount = byteCount;
        this.width = width;
        this.height = height;
        this.createdAt = createdAt;
    }

    static String required(String value, String name) {
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException(name + " is required");
        return value;
    }
}
