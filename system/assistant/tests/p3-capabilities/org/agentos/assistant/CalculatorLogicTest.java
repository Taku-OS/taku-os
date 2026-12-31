package org.agentos.assistant;

import java.util.Map;

public final class CalculatorLogicTest {
    private static int checks;
    private static void check(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }
    private static CalculatorLogic.Result result(String s) { return CalculatorLogic.evaluate(s, "rad", 12); }
    private static void expect(String s, String expected) { check(result(s).result().equals(expected), s + " => " + result(s)); }
    private static void fail(String s, String error) {
        try { result(s); throw new AssertionError("Accepted " + s); }
        catch (IllegalArgumentException expected) { check(expected.getMessage().equals(error), s + ": " + expected); }
    }
    public static void main(String[] args) {
        String[][] cases = {{"0.1 + 0.2","0.3"}, {"(1+2)*3", "9"}, {"2^3^2", "512"}, {"-2^2","-4"},
                {"2^-2","0.25"}, {"(-2)^2","4"}, {"1−2×3÷4", "-0.5"}, {"200*10%","20"}, {"50%%","0.005"},
                {"mod(10,3)","1"}, {"mod(-10,3)","-1"}, {"1e-2+2E-2","0.03"}, {".5+1.","1.5"}, {"---2","-2"},
                {"abs(-2)","2"}, {"sqrt(4)","2"}, {"cbrt(-8)","-2"}, {"ln(1)","0"}, {"log(100)","2"},
                {"log10(1000)","3"}, {"exp(0)","1"}, {"sin(0)","0"}, {"cos(0)","1"}, {"tan(0)","0"},
                {"asin(0)","0"}, {"acos(1)","0"}, {"atan(0)","0"}, {"floor(-1.2)","-2"}, {"ceil(-1.2)","-1"},
                {"round(-1.5)","-1"}, {"round(1.5)","2"}, {"min(3,1,2)","1"}, {"max(3,1,2)","3"}, {"pow(2,3)","8"},
                {"1/8","0.125"}, {"sqrt(0.04)","0.2"}};
        for (String[] pair : cases) expect(pair[0], pair[1]);
        check(result("0.1+0.2").exact() && result("1/8").exact() && result("sqrt(4)").exact(), "Exact decimals and perfect square");
        check(!result("1/3").exact() && !result("pi").exact() && !result("sqrt(2)").exact() && !result("sin(0)").exact(), "Approximations identified");
        check(Math.abs(result("pi").numericValue()-Math.PI)<1e-11 && result("π").result().equals(result("pi").result()), "Pi constants");
        check(Math.abs(result("e").numericValue()-Math.E)<1e-11, "Euler constant");
        check(CalculatorLogic.evaluate("sin(90)","deg",15).result().equals("1"), "Degree input");
        check(CalculatorLogic.evaluate("asin(1)","deg",15).result().equals("90"), "Degree output");
        check(CalculatorLogic.evaluate("12345", "rad", 3).result().equals("12300") && !CalculatorLogic.evaluate("12345","rad",3).exact(), "Significant precision with exact flag");
        check(result("1−2×3÷4").normalizedExpression().equals("1-2*3/4"), "Unicode normalized");
        for (String invalid : new String[]{"", " ","1+","1 2","2pi","sqrt()","min(1)","pow(2)","pow(2,3,4)","foo(1)","(2","2)","1e", "1..2", ";1", "NaN", "Infinity", "2%3", "a=1", "1".repeat(501), "(".repeat(65)+"1"+")".repeat(65), "-".repeat(65)+"1"}) fail(invalid, "INVALID_EXPRESSION");
        for (String expr : new String[]{"1/0","mod(1,0)","0^-1"}) fail(expr,"DIVISION_BY_ZERO");
        for (String expr : new String[]{"sqrt(-1)","ln(0)","log(-1)","asin(2)","acos(-2)","pow(-2,0.5)"}) fail(expr,"MATH_DOMAIN_ERROR");
        expect("10^-309", result("1e-309").result());
        check(result("10^-309").exact() && result("10^-309").numericValue() == 1e-309, "Finite subnormal reciprocal");
        expect("0^1025", "0");
        for (String expr : new String[]{"10^-1025","1e-1025","10^-324","1e-324","1e309","1e-9999","1e9999999","exp(1000)","10^1000","1e308*10"}) fail(expr,"NUMERIC_OVERFLOW");
        try { CalculatorLogic.evaluate("1.7976931348623157e308", "rad", 1); throw new AssertionError("Rounding overflow"); }
        catch (IllegalArgumentException e) { check(e.getMessage().equals("NUMERIC_OVERFLOW"), "Rounded numericValue stays finite"); }
        expect("(".repeat(64)+"1"+")".repeat(64),"1");
        for (Object value : new Object[]{0,16,12.0,"12",true,Long.MAX_VALUE}) {
            try { CalculatorLogic.validate("evaluate",Map.of("expression","1", "precision",value)); throw new AssertionError("precision coercion"); }
            catch (IllegalArgumentException e) { check(e.getMessage().equals("INVALID_PRECISION"), "Strict precision"); }
        }
        try { CalculatorLogic.validate("evaluate",Map.of("expression","1","angleUnit","grad")); throw new AssertionError(); }
        catch (IllegalArgumentException e) { check(e.getMessage().equals("INVALID_ANGLE_UNIT"),"Angle validation"); }
        check(CalculatorLogic.HISTORY_REASON.contains("does not export"), "Honest history boundary");
        System.out.println("CalculatorLogicTest: " + checks + " checks passed");
    }
}
