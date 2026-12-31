// SPDX-License-Identifier: Apache-2.0
package org.agentos.environment.arrival;

/** Approximate street and area only. A geocoder feature can be a unit number or an unrelated business. */
final class VisitLabel {
    private VisitLabel() {}

    static String area(String road, String district, String city, String region) {
        String locality = null;
        for (String value : new String[]{district,city,region}) {
            locality = clean(value);
            if (locality != null) break;
        }
        String street = clean(road);
        if (street == null) return locality;
        if (locality == null || street.equalsIgnoreCase(locality)) return street;
        String label = street + ", " + locality;
        return label.length() <= 100 ? label : street;
    }

    static String clean(String raw) {
        if (raw == null) return null;
        String value = raw.strip();
        if (value.length() > 100 || value.codePoints().noneMatch(Character::isLetter)
                || value.codePoints().anyMatch(Character::isISOControl)) return null;
        return value;
    }
}
