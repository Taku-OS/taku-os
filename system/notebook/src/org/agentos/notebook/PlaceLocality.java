package org.agentos.notebook;

import java.text.Normalizer;
import java.util.Arrays;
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

    static boolean matches(String locality, String... addressAreas) {
        if (locality == null || locality.isBlank()) return true;
        var areas = Arrays.stream(addressAreas).map(PlaceLocality::normalize).toList();
        // A screenshot may name both city and region ("Paris, Île-de-France"). Android
        // returns those in separate Address fields; every supplied part must agree.
        for (String part : locality.split("[,，]", -1)) {
            String area = normalize(part);
            if (area.isEmpty() || !areas.contains(area)) return false;
        }
        return true;
    }

    private static String normalize(String text) {
        return text == null ? "" : Normalizer.normalize(text, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replaceAll("[\\p{P}\\p{Z}\\s]+", " ").strip();
    }
}
