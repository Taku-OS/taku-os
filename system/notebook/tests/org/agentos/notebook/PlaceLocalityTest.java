package org.agentos.notebook;

public final class PlaceLocalityTest {
    private static int checks;
    public static void main(String[] args) {
        String[] paris = {null, "Paris", "Paris", "Île-de-France", "France"};
        check(PlaceLocality.matches("Paris, Île-de-France", paris));
        check(PlaceLocality.matches(" Paris ， Île-de-France ", paris));
        check(PlaceLocality.matches("Paris", paris));
        check(PlaceLocality.matches("", paris));
        check(PlaceLocality.matches("PARIS, France", paris));
        check(!PlaceLocality.matches("Paris, Texas", paris));
        check(!PlaceLocality.matches("Paris, Île-de-France, Germany", paris));
        check(!PlaceLocality.matches("Paris,", paris));
        check(!PlaceLocality.matches(",", paris));
        check(!PlaceLocality.matches("New York", "York"));
        check(!PlaceLocality.matches("Paris", "Paris suburbs"));
        check(!PlaceLocality.matches("Paris, Île-de-France", "Paris"));
        String ny = PlaceLocality.administrativeAlias("US", "New York");
        check("NY".equals(ny));
        check(PlaceLocality.matches("New York, NY", "New York", ny));
        check(!PlaceLocality.matches("New York, CA", "New York", ny));
        check("".equals(PlaceLocality.administrativeAlias("CA", "New York")));
        check("".equals(PlaceLocality.administrativeAlias("US", "York")));
        check("CA".equals(PlaceLocality.administrativeAlias("US", "California")));
        check("California".equals(PlaceLocality.administrativeAlias("US", "CA")));
        check(PlaceLocality.matches("Los Angeles, California", "Los Angeles", "CA",
                PlaceLocality.administrativeAlias("US", "CA")));
        check("DC".equals(PlaceLocality.administrativeAlias("US", "District of Columbia")));
        check("District of Columbia".equals(PlaceLocality.administrativeAlias("US", "dc")));
        check("WY".equals(PlaceLocality.administrativeAlias("US", "Wyoming")));
        check("".equals(PlaceLocality.administrativeAlias("US", "")));
        check("".equals(PlaceLocality.administrativeAlias(null, null)));
        System.out.println("PlaceLocalityTest: " + checks + " checks passed");
    }
    private static void check(boolean passed) {
        if (!passed) throw new AssertionError("check " + (checks + 1));
        checks++;
    }
}
