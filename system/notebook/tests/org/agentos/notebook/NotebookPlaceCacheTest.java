package org.agentos.notebook;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;

public final class NotebookPlaceCacheTest {
    private static final String NAME = "Cafe de la Gare";
    private static final String CATEGORY = "cafe";
    private static int checks;

    public static void main(String[] args) {
        check(key("Paris, France").equals(key(" PARIS ， france ")), "equivalent component spelling");
        check(!key("Paris France").equals(key("Paris, France")), "compound boundary");
        check(!key("Paris,France").equals(key("Paris,,France")), "empty internal component");
        check(!key(null).equals(key("!")), "missing locality versus an empty supplied component");
        check(!key("Paris").equals(key("Paris,")), "empty trailing component");
        check(key("Paris,").equals(key("Paris，")), "full-width trailing separator");
        checkBatch(List.of("Paris", "Paris,"));
        checkBatch(List.of("Paris,", "Paris"));

        JSONObject legacySimple = legacyResolved("Paris", "paris");
        JSONObject migrated = NotebookPlaceCache.read(legacySimple.toString(), key("Paris"));
        check(migrated != null && key("Paris").equals(migrated.getString("query"))
                && migrated.getInt("matchVersion") == NotebookPlaceCache.MATCH_VERSION,
                "keep a proven single-component resolution");
        check(NotebookPlaceCache.read(legacySimple.toString(), key("Paris,")) == null,
                "legacy Paris result can't satisfy a malformed hint");
        check(NotebookPlaceCache.read(legacyResolved("Paris,", "paris").toString(), key("Paris")) == null,
                "legacy result generated from a malformed hint can't satisfy Paris");
        check(NotebookPlaceCache.read(legacyResolved("New York, NY", "new york ny").toString(), key("New York, NY")) == null,
                "re-resolve old compound results without independent address evidence");
        check(NotebookPlaceCache.read(legacyResolved("", "").toString(), key("")) != null,
                "keep a resolution that originally had no locality hint");
        check(NotebookPlaceCache.read(legacyResolved("Paris", "lyon").toString(), key("Paris")) == null,
                "reject legacy key that disagrees with the stored place");
        check(NotebookPlaceCache.read(legacySimple.put("status", "not_found").toString(), key("Paris")) == null,
                "retry old negative matches");
        check(NotebookPlaceCache.read(migrated.toString(), key("Paris")) != null,
                "use a stored current result");
        check(NotebookPlaceCache.read("{", key("Paris")) == null, "ignore corrupt records");
        System.out.println("NotebookPlaceCacheTest: " + checks + " checks passed");
    }

    private static void checkBatch(List<String> localities) {
        Map<String, String> cachedQueries = new LinkedHashMap<>();
        for (String locality : localities) {
            String result = cachedQueries.computeIfAbsent(key(locality), ignored ->
                    PlaceLocality.matches(locality, null, "Paris", null, "Île-de-France", "France", "FR")
                            ? "resolved" : "not_found");
            check(result.equals(locality.equals("Paris") ? "resolved" : "not_found"),
                    "batch result for " + locality + " with order " + localities);
        }
        check(cachedQueries.size() == 2, "each locality keeps its own cached result");
    }

    private static JSONObject legacyResolved(String locality, String normalizedLocality) {
        return new JSONObject().put("query", "cafe de la gare\n" + normalizedLocality + "\n" + CATEGORY)
                .put("status", "resolved").put("matchVersion", 2)
                .put("place", new JSONObject().put("name", NAME).put("locality", locality).put("category", CATEGORY));
    }

    private static String key(String locality) {
        return NotebookPlaceCache.key(NAME, locality, CATEGORY);
    }

    private static void check(boolean passed, String description) {
        if (!passed) throw new AssertionError(description);
        checks++;
    }
}
