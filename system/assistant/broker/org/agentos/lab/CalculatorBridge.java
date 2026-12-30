package org.agentos.lab;

import java.io.IOException;
import java.util.Set;
import org.json.JSONObject;

final class CalculatorBridge {
    static boolean observation(JSONObject args) { return args != null && Set.of("status", "evaluate").contains(args.optString("action")); }
    static JSONObject control(JSONObject input) throws Exception {
        boolean evaluate = input != null && "evaluate".equals(input.optString("action"));
        JSONObject args = P3CapabilityBridge.payload(input, "calculator", Set.of("status", "evaluate"),
                evaluate ? Set.of("expression", "angleUnit", "precision") : Set.of());
        if (evaluate) {
            if (!(args.opt("expression") instanceof String expression) || expression.isBlank() || expression.length() > 500)
                throw new IOException("INVALID_EXPRESSION");
            P3CapabilityBridge.option(args, "angleUnit", "rad", Set.of("rad", "deg"), "INVALID_ANGLE_UNIT");
            if (args.has("precision")) {
                Object value = args.opt("precision");
                if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() < 1 || ((Number) value).longValue() > 15)
                    throw new IOException("INVALID_PRECISION");
            }
        }
        return P3CapabilityBridge.call("calculator", input.getString("action"), args);
    }
    static JSONObject definition() throws Exception {
        return P3CapabilityBridge.definition("calculator",
                "Authoritative local decimal calculations, available readOnly without approval. evaluate requires expression (1..500 chars), angleUnit rad (default) or deg, precision 1..15 significant digits (default 12, half-even). Supports + - * / × ÷ − ^ (right associative), unary signs, parentheses depth 64, pi/π/e, abs sqrt cbrt ln log/log10 exp sin cos tan asin acos atan floor ceil round min max pow mod. Postfix % divides by 100; mod(a,b) is signed remainder. round ties toward positive infinity. No implicit multiplication. Decimal arithmetic stays exact where possible; transcendental functions use Math; exact=false for approximations or rounded results. Errors include DIVISION_BY_ZERO, MATH_DOMAIN_ERROR, INVALID_EXPRESSION, NUMERIC_OVERFLOW. Returns expression, normalizedExpression, result string, numericValue, angleUnit, exact. status reports com.android.calculator2 installation/version and honest unavailable private history. Never scrape Calculator UI/databases. See taku-open-access references/p3-utilities.md.",
                new JSONObject().put("action", P3CapabilityBridge.enumeration("evaluate", "status"))
                        .put("expression", new JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 500))
                        .put("angleUnit", P3CapabilityBridge.enumeration("rad", "deg").put("default", "rad"))
                        .put("precision", new JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 15).put("default", 12)));
    }
    private CalculatorBridge() {}
}
