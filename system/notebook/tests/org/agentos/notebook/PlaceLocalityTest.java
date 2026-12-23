package org.agentos.notebook;

public final class PlaceLocalityTest {
    private static int checks;
    public static void main(String[] args) {
        check(matchesParis("Paris, Île-de-France"));
        check(matchesParis(" Paris ， Île-de-France "));
        check(matchesParis("Paris"));
        check(matchesParis(""));
        check(matchesParis("PARIS, France"));
        check(!matchesParis("Paris, Texas"));
        check(!matchesParis("Paris, Île-de-France, Germany"));
        check(!matchesParis("Paris,"));
        check(!matchesParis(","));
        check(!PlaceLocality.matches("New York", null, "York", null, null, null, null));
        check(!PlaceLocality.matches("Paris", null, "Paris suburbs", null, null, null, null));
        check(!PlaceLocality.matches("Paris, Île-de-France", null, "Paris", null, null, null, null));
        String ny = PlaceLocality.administrativeAlias("US", "New York");
        check("NY".equals(ny));
        check(!PlaceLocality.matches("New York, NY", null, "Albany", "Albany County", "New York", "United States", "US"));
        check(!PlaceLocality.matches("NY, New York", null, "Albany", "Albany County", "NY", "United States", "US"));
        check(PlaceLocality.matches("New York, NY", "Manhattan", "New York", "New York County", "New York", "United States", "US"));
        check(PlaceLocality.matches("NY, New York, United States", null, "New York", null, "New York", "United States", "US"));
        check(!PlaceLocality.matches("New York, CA", null, "New York", null, "New York", "United States", "US"));
        check(!PlaceLocality.matches("Paris, TX", null, "Paris", null, "Texas", "France", "FR"));
        check(!PlaceLocality.matches("Paris, Paris, Paris", null, "Paris", "Paris", null, null, "FR"));
        check("".equals(PlaceLocality.administrativeAlias("CA", "New York")));
        check("".equals(PlaceLocality.administrativeAlias("US", "York")));
        check("CA".equals(PlaceLocality.administrativeAlias("US", "California")));
        check("California".equals(PlaceLocality.administrativeAlias("US", "CA")));
        check(PlaceLocality.matches("Los Angeles, California", null, "Los Angeles", "Los Angeles County", "CA", "United States", "US"));
        check("DC".equals(PlaceLocality.administrativeAlias("US", "District of Columbia")));
        check("District of Columbia".equals(PlaceLocality.administrativeAlias("US", "dc")));
        check("WY".equals(PlaceLocality.administrativeAlias("US", "Wyoming")));
        check("".equals(PlaceLocality.administrativeAlias("US", "")));
        check("".equals(PlaceLocality.administrativeAlias(null, null)));
        System.out.println("PlaceLocalityTest: " + checks + " checks passed");
    }

    private static boolean matchesParis(String hint) {
        return PlaceLocality.matches(hint, null, "Paris", "Paris", "Île-de-France", "France", "FR");
    }

    private static void check(boolean passed) {
        if (!passed) throw new AssertionError("check " + (checks + 1));
        checks++;
    }
}
