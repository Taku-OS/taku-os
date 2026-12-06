// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.importing;

import java.util.Map;
import org.taku.context.contract.TryOnImportContract;

/** Pure validation of untrusted source metadata; it never grants file or paid-generation access. */
public final class ImportMetadata {
    private static final long MAX_SOURCE_AGE_MS = 300000;
    private static final long MAX_HANDOFF_MS = 120000;
    public final boolean versioned;
    public final String snapshotId, sourcePackage;
    public final long capturedAt, expiresAt;
    private final double[] initialRegion;

    private ImportMetadata(boolean versioned, String snapshotId, String sourcePackage,
                           long capturedAt, long expiresAt, double[] region) {
        this.versioned = versioned; this.snapshotId = snapshotId; this.sourcePackage = sourcePackage;
        this.capturedAt = capturedAt; this.expiresAt = expiresAt;
        this.initialRegion = region == null ? null : region.clone();
    }

    public static ImportMetadata parse(Map<String, Object> values, long now) {
        String[] fields = {TryOnImportContract.EXTRA_VERSION, TryOnImportContract.EXTRA_SNAPSHOT_ID,
                TryOnImportContract.EXTRA_SOURCE_PACKAGE, TryOnImportContract.EXTRA_CAPTURED_AT,
                TryOnImportContract.EXTRA_EXPIRES_AT, TryOnImportContract.EXTRA_REGION};
        boolean any = false;
        for (String field : fields) any |= values.containsKey(field);
        if (!any) return new ImportMetadata(false, "", "", 0, 0, null);
        if (!TryOnImportContract.VERSION.equals(values.get(TryOnImportContract.EXTRA_VERSION)))
            throw new IllegalArgumentException("不支持或不完整的图片来源版本");
        Object snapshot = values.get(TryOnImportContract.EXTRA_SNAPSHOT_ID);
        Object source = values.get(TryOnImportContract.EXTRA_SOURCE_PACKAGE);
        Object captured = values.get(TryOnImportContract.EXTRA_CAPTURED_AT);
        Object expires = values.get(TryOnImportContract.EXTRA_EXPIRES_AT);
        if (!(snapshot instanceof String) || !((String) snapshot).matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                || !(source instanceof String) || ((String) source).length() > 255
                || !((String) source).matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
                || !(captured instanceof Long) || !(expires instanceof Long))
            throw new IllegalArgumentException("图片来源字段不完整或格式不正确");
        double[] region = null;
        if (values.containsKey(TryOnImportContract.EXTRA_REGION)) {
            Object incoming = values.get(TryOnImportContract.EXTRA_REGION);
            if (!(incoming instanceof double[])) throw new IllegalArgumentException("衣服区域格式不正确");
            region = validateRegion((double[]) incoming);
        }
        ImportMetadata metadata = new ImportMetadata(true, (String) snapshot, (String) source,
                (Long) captured, (Long) expires, region);
        metadata.requireFresh(now);
        return metadata;
    }

    public void requireFresh(long now) {
        if (!versioned) return;
        if (capturedAt <= 0 || capturedAt > now || expiresAt <= capturedAt || expiresAt <= now
                || now - capturedAt > MAX_SOURCE_AGE_MS || expiresAt - now > MAX_HANDOFF_MS
                || expiresAt - capturedAt > MAX_SOURCE_AGE_MS)
            throw new IllegalArgumentException("这张页面图片已过期或时间不正确，请回到原页面重新试穿");
    }

    public double[] region() { return initialRegion == null ? new double[]{0, 0, 1, 1} : initialRegion.clone(); }

    public static double[] validateRegion(double[] region) {
        if (region == null || region.length != 4) throw new IllegalArgumentException("衣服区域格式不正确");
        for (double value : region) if (!Double.isFinite(value) || value < 0 || value > 1)
            throw new IllegalArgumentException("衣服区域超出图片范围");
        if (region[0] >= region[2] || region[1] >= region[3]) throw new IllegalArgumentException("请选择有效的衣服区域");
        return region.clone();
    }
}
