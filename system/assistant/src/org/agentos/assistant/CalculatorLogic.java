package org.agentos.assistant;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Bounded recursive-descent decimal calculator. No scripting, application history or side effects. */
final class CalculatorLogic {
    static final Set<String> ERRORS = Set.of("INVALID_ARGUMENT", "INVALID_EXPRESSION", "INVALID_ANGLE_UNIT", "INVALID_PRECISION",
            "DIVISION_BY_ZERO", "MATH_DOMAIN_ERROR", "NUMERIC_OVERFLOW", "CALCULATOR_ACTION_UNSUPPORTED",
            "CALCULATOR_PERMISSION_DENIED", "CALCULATOR_PROVIDER_ERROR", "INVALID_JSON", "REQUEST_TOO_LARGE");
    static final String HISTORY_REASON = "AOSP com.android.calculator2 does not export a ContentProvider for private calculation history; use taku_phone.calculator evaluate for authoritative calculations.";
    private static final MathContext WORK = new MathContext(50, RoundingMode.HALF_EVEN);
    record Result(String expression, String normalizedExpression, String result, double numericValue, String angleUnit, boolean exact) {}
    private record Value(BigDecimal number, boolean exact) {}

    static void validate(String method, Map<String, ?> input) {
        Set<String> allowed = switch (method == null ? "" : method) {
            case "status" -> Set.of();
            case "evaluate" -> Set.of("expression", "angleUnit", "precision");
            default -> throw error("CALCULATOR_ACTION_UNSUPPORTED");
        };
        if (!allowed.containsAll(input.keySet())) throw error("INVALID_ARGUMENT");
        if (method.equals("status")) return;
        if (!(input.get("expression") instanceof String expression) || expression.isBlank() || expression.length() > 500)
            throw error("INVALID_EXPRESSION");
        if (input.containsKey("angleUnit") && !Set.of("rad", "deg").contains(input.get("angleUnit") instanceof String s ? s : ""))
            throw error("INVALID_ANGLE_UNIT");
        if (input.containsKey("precision")) {
            Object n = input.get("precision");
            if (!(n instanceof Integer || n instanceof Long) || ((Number) n).longValue() < 1 || ((Number) n).longValue() > 15)
                throw error("INVALID_PRECISION");
        }
    }
    static Result evaluate(String expression, String angleUnit, int precision) {
        validate("evaluate", Map.of("expression", expression, "angleUnit", angleUnit, "precision", precision));
        String normalized = expression.replace('×', '*').replace('÷', '/').replace('−', '-').toLowerCase(Locale.ROOT);
        Parser parser = new Parser(normalized, angleUnit.equals("deg"));
        Value value = parser.expression();
        parser.spaces();
        if (parser.pos != normalized.length()) throw error("INVALID_EXPRESSION");
        BigDecimal rounded = value.number.round(new MathContext(precision, RoundingMode.HALF_EVEN)).stripTrailingZeros();
        value(rounded, value.exact); // Rounding near the finite limit must not manufacture Infinity.
        return new Result(expression, normalized, rounded.toPlainString(), rounded.doubleValue(), angleUnit,
                value.exact && value.number.compareTo(rounded) == 0);
    }
    private static IllegalArgumentException error(String code) { return new IllegalArgumentException(code); }
    private static Value value(BigDecimal n, boolean exact) {
        if (n.precision() > 4096 || Math.abs((long) n.scale()) > 4096 || !Double.isFinite(n.doubleValue())
                || n.signum() != 0 && n.doubleValue() == 0) throw error("NUMERIC_OVERFLOW");
        return new Value(n, exact);
    }
    private static Value approximate(double n) {
        if (Double.isNaN(n)) throw error("MATH_DOMAIN_ERROR");
        if (!Double.isFinite(n)) throw error("NUMERIC_OVERFLOW");
        return value(BigDecimal.valueOf(n), false);
    }
    private static Value divide(Value a, Value b) {
        if (b.number.signum() == 0) throw error("DIVISION_BY_ZERO");
        try { return value(a.number.divide(b.number), a.exact && b.exact); }
        catch (ArithmeticException repeating) { return value(a.number.divide(b.number, WORK), false); }
    }
    private static Value power(Value a, Value b) {
        if (a.number.signum() == 0 && b.number.signum() < 0) throw error("DIVISION_BY_ZERO");
        BigDecimal exponent = b.number.stripTrailingZeros();
        if (exponent.scale() <= 0 && exponent.abs().compareTo(BigDecimal.valueOf(1024)) <= 0) {
            int n = exponent.intValueExact();
            if ((long) a.number.precision() * Math.abs(n) <= 4096) {
                BigDecimal power = a.number.pow(Math.abs(n));
                // Only the reciprocal has to fit a double for negative exponents.
                if (n < 0) return divide(value(BigDecimal.ONE, true), new Value(power, a.exact && b.exact));
                return value(power, a.exact && b.exact);
            }
        }
        double result = Math.pow(a.number.doubleValue(), b.number.doubleValue());
        if (result == 0 && a.number.signum() != 0) throw error("NUMERIC_OVERFLOW");
        return approximate(result);
    }
    private static final class Parser {
        final String input;
        final boolean degrees;
        int pos, depth;
        Parser(String input, boolean degrees) { this.input = input; this.degrees = degrees; }
        void spaces() { while (pos < input.length() && Character.isWhitespace(input.charAt(pos))) pos++; }
        boolean take(char c) { spaces(); if (pos < input.length() && input.charAt(pos) == c) { pos++; return true; } return false; }
        void enter() { if (++depth > 64) throw error("INVALID_EXPRESSION"); }
        Value expression() {
            Value a = product();
            while (true) {
                if (take('+')) { Value b = product(); a = value(a.number.add(b.number), a.exact && b.exact); }
                else if (take('-')) { Value b = product(); a = value(a.number.subtract(b.number), a.exact && b.exact); }
                else return a;
            }
        }
        Value product() {
            Value a = unary();
            while (true) {
                if (take('*')) { Value b = unary(); a = value(a.number.multiply(b.number), a.exact && b.exact); }
                else if (take('/')) a = divide(a, unary());
                else return a;
            }
        }
        // Exponentiation binds more tightly than a leading sign: -2^2=-4, 2^-2=0.25.
        Value unary() {
            if (take('+')) { enter(); try { return unary(); } finally { depth--; } }
            if (take('-')) { enter(); try { Value v = unary(); return value(v.number.negate(), v.exact); } finally { depth--; } }
            Value a = postfix();
            if (take('^')) { enter(); try { a = power(a, unary()); } finally { depth--; } }
            return a;
        }
        Value postfix() {
            Value a = primary();
            while (take('%')) a = value(a.number.movePointLeft(2), a.exact);
            return a;
        }
        Value primary() {
            spaces();
            if (take('(')) {
                enter();
                try { Value v = expression(); if (!take(')')) throw error("INVALID_EXPRESSION"); return v; }
                finally { depth--; }
            }
            if (pos >= input.length()) throw error("INVALID_EXPRESSION");
            char c = input.charAt(pos);
            if (c >= '0' && c <= '9' || c == '.') return number();
            if (c == 'π') { pos++; return approximate(Math.PI); }
            int start = pos;
            while (pos < input.length() && (input.charAt(pos) >= 'a' && input.charAt(pos) <= 'z'
                    || input.charAt(pos) >= '0' && input.charAt(pos) <= '9')) pos++;
            if (start == pos) throw error("INVALID_EXPRESSION");
            String name = input.substring(start, pos);
            if (name.equals("pi")) return approximate(Math.PI);
            if (name.equals("e")) return approximate(Math.E);
            if (!take('(')) throw error("INVALID_EXPRESSION");
            enter();
            try {
                List<Value> args = new ArrayList<>();
                args.add(expression());
                while (take(',')) args.add(expression());
                if (!take(')')) throw error("INVALID_EXPRESSION");
                return function(name, args);
            } finally { depth--; }
        }
        Value number() {
            int start = pos;
            while (pos < input.length() && Character.isDigit(input.charAt(pos))) pos++;
            if (pos < input.length() && input.charAt(pos) == '.') {
                pos++; while (pos < input.length() && Character.isDigit(input.charAt(pos))) pos++;
            }
            if (pos < input.length() && input.charAt(pos) == 'e') {
                pos++; if (pos < input.length() && (input.charAt(pos) == '+' || input.charAt(pos) == '-')) pos++;
                int exponentStart = pos;
                while (pos < input.length() && Character.isDigit(input.charAt(pos))) pos++;
                if (exponentStart == pos) throw error("INVALID_EXPRESSION");
                if (pos - exponentStart > 4) throw error("NUMERIC_OVERFLOW");
            }
            try { return value(new BigDecimal(input.substring(start, pos)), true); }
            catch (NumberFormatException invalid) { throw error("INVALID_EXPRESSION"); }
        }
        Value function(String name, List<Value> args) {
            int expected = switch (name) {
                case "min", "max" -> -1;
                case "pow", "mod" -> 2;
                case "abs", "sqrt", "cbrt", "ln", "log", "log10", "exp", "sin", "cos", "tan", "asin", "acos", "atan", "floor", "ceil", "round" -> 1;
                default -> throw error("INVALID_EXPRESSION");
            };
            if (expected < 0 ? args.size() < 2 : args.size() != expected) throw error("INVALID_EXPRESSION");
            Value a = args.get(0); BigDecimal n = a.number; double x = n.doubleValue();
            if (name.equals("pow")) return power(a, args.get(1));
            if (name.equals("mod")) {
                Value b = args.get(1);
                if (b.number.signum() == 0) throw error("DIVISION_BY_ZERO");
                return value(n.remainder(b.number), a.exact && b.exact);
            }
            if (name.equals("min") || name.equals("max")) {
                BigDecimal result = n; boolean exact = true;
                for (Value v : args) { result = name.equals("min") ? result.min(v.number) : result.max(v.number); exact &= v.exact; }
                return value(result, exact);
            }
            if (name.equals("abs")) return value(n.abs(), a.exact);
            if (name.equals("floor")) return value(n.setScale(0, RoundingMode.FLOOR), a.exact);
            if (name.equals("ceil")) return value(n.setScale(0, RoundingMode.CEILING), a.exact);
            if (name.equals("round")) return value(n.add(new BigDecimal("0.5")).setScale(0, RoundingMode.FLOOR), a.exact);
            if (name.equals("sqrt")) {
                if (n.signum() < 0) throw error("MATH_DOMAIN_ERROR");
                BigDecimal root = n.sqrt(WORK);
                return value(root, a.exact && root.multiply(root).compareTo(n) == 0);
            }
            if ((name.equals("ln") || name.equals("log") || name.equals("log10")) && x <= 0) throw error("MATH_DOMAIN_ERROR");
            if ((name.equals("asin") || name.equals("acos")) && Math.abs(x) > 1) throw error("MATH_DOMAIN_ERROR");
            double radians = degrees ? Math.toRadians(x % 360) : x;
            if (name.equals("tan") && Math.abs(Math.cos(radians)) < 1e-15) throw error("MATH_DOMAIN_ERROR");
            double result = switch (name) {
                case "cbrt" -> Math.cbrt(x);
                case "ln" -> Math.log(x);
                case "log", "log10" -> Math.log10(x);
                case "exp" -> Math.exp(x);
                case "sin" -> Math.sin(radians);
                case "cos" -> Math.cos(radians);
                case "tan" -> Math.tan(radians);
                case "asin" -> degrees ? Math.toDegrees(Math.asin(x)) : Math.asin(x);
                case "acos" -> degrees ? Math.toDegrees(Math.acos(x)) : Math.acos(x);
                case "atan" -> degrees ? Math.toDegrees(Math.atan(x)) : Math.atan(x);
                default -> throw error("INVALID_EXPRESSION");
            };
            return approximate(result);
        }
    }
    private CalculatorLogic() {}
}
