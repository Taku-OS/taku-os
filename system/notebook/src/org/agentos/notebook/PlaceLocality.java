package org.agentos.notebook;

import java.text.Normalizer;
import java.util.Locale;

/** Matches only whole, explicitly supplied administrative areas, never substrings. */
final class PlaceLocality {
    private static final String US_REGIONS = """
            AL=Alabama;AK=Alaska;AZ=Arizona;AR=Arkansas;CA=California;CO=Colorado;
            CT=Connecticut;DE=Delaware;DC=District of Columbia;FL=Florida;GA=Georgia;
            HI=Hawaii;ID=Idaho;IL=Illinois;IN=Indiana;IA=Iowa;KS=Kansas;KY=Kentucky;
            LA=Louisiana;ME=Maine;MD=Maryland;MA=Massachusetts;MI=Michigan;MN=Minnesota;
            MS=Mississippi;MO=Missouri;MT=Montana;NE=Nebraska;NV=Nevada;NH=New Hampshire;
            NJ=New Jersey;NM=New Mexico;NY=New York;NC=North Carolina;ND=North Dakota;
            OH=Ohio;OK=Oklahoma;OR=Oregon;PA=Pennsylvania;RI=Rhode Island;
            SC=South Carolina;SD=South Dakota;TN=Tennessee;TX=Texas;UT=Utah;
            VT=Vermont;VA=Virginia;WA=Washington;WV=West Virginia;WI=Wisconsin;WY=Wyoming
            """;
    private PlaceLocality() {}

    /** A postal state code and its full US state name match only for US addresses. */
    static String administrativeAlias(String countryCode, String adminArea) {
        if (!"US".equalsIgnoreCase(countryCode)) return "";
        String area = normalize(adminArea);
        if (area.isEmpty()) return "";
        for (String entry : US_REGIONS.split(";")) {
            String[] pair = entry.strip().split("=", 2);
            if (normalize(pair[1]).equals(area)) return pair[0];
            if (normalize(pair[0]).equals(area)) return pair[1];
        }
        return "";
    }

    static String[] parts(String locality) {
        if (locality == null || locality.isBlank()) return new String[0];
        String[] parts = locality.split("[,，]", -1);
        for (int i = 0; i < parts.length; i++) parts[i] = normalize(parts[i]);
        return parts;
    }

    static boolean matches(String hint, String subLocality, String locality, String subAdminArea,
            String adminArea, String countryName, String countryCode) {
        String[] parts = parts(hint);
        if (parts.length == 0) return true;
        String[][] fields = {
            {normalize(adminArea), normalize(administrativeAlias(countryCode, adminArea))},
            {normalize(subLocality)}, {normalize(locality)}, {normalize(subAdminArea)}, {normalize(countryName)}
        };
        return parts.length <= fields.length && matchDistinct(parts, fields, 0, 0);
    }

    private static boolean matchDistinct(String[] parts, String[][] fields, int index, int usedFields) {
        if (index == parts.length) return true;
        String part = parts[index];
        if (part.isEmpty()) return false;
        // A field may have alternate spellings. Both spellings use the same field slot.
        // Try another field if an ambiguous match leaves a later component without evidence.
        for (int field = 0; field < fields.length; field++) {
            int bit = 1 << field;
            if ((usedFields & bit) != 0) continue;
            for (String spelling : fields[field]) {
                if (part.equals(spelling) && matchDistinct(parts, fields, index + 1, usedFields | bit)) return true;
            }
        }
        return false;
    }

    static String normalize(String text) {
        return text == null ? "" : Normalizer.normalize(text, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replaceAll("[\\p{P}\\p{Z}\\s]+", " ").strip();
    }
}
