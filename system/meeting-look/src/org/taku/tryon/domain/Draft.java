// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.domain;

/** Immutable generation inputs; any edit creates a new revision requiring a new confirmation. */
public final class Draft {
    public final String id;
    public final long revision;
    public final String personAssetId;
    public final String garmentAssetId;
    public final long createdAt;
    public final int numSamples = 1;

    public Draft(String id, long revision, String personAssetId, String garmentAssetId, long createdAt) {
        this.id = Asset.required(id, "id");
        if (revision < 1) throw new IllegalArgumentException("revision must be positive");
        this.revision = revision;
        this.personAssetId = Asset.required(personAssetId, "personAssetId");
        this.garmentAssetId = Asset.required(garmentAssetId, "garmentAssetId");
        this.createdAt = createdAt;
    }
}
