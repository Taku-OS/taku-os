package org.agentos.lab;

import java.math.BigInteger;
import java.util.Arrays;

/** Exact USD cents; largest remainder, stable participant-order tie breaking. No network or UI. */
final class BillSplitCalculator {
    static final long MAX_CENTS = 1_000_000_000_000L; // computational bound, NOT a Venmo limit
    record Split(long totalCents, long[] sharesCents, long[] remainderRecipients) {}
    static long money(long value) {
        if (value < 0 || value > MAX_CENTS) throw new IllegalArgumentException("INVALID_CENTS");
        return value;
    }
    static Split calculate(long subtotal, long tax, long tip, int count, String mode, long[] values) {
        money(subtotal); money(tax); money(tip);
        long total = money(Math.addExact(Math.addExact(subtotal, tax), tip));
        if (count < 1 || count > 100) throw new IllegalArgumentException("INVALID_PARTICIPANT_COUNT");
        long[] weights = new long[count];
        if ("equal".equals(mode)) {
            if (values != null) throw new IllegalArgumentException("UNEXPECTED_VALUES");
            Arrays.fill(weights, 1);
        } else if ("weights".equals(mode) || "items".equals(mode)) {
            if (values == null || values.length != count) throw new IllegalArgumentException("INVALID_VALUES");
            weights = values.clone();
            long sum = 0;
            for (long value : weights) sum = Math.addExact(sum, money(value));
            if (sum == 0 || ("items".equals(mode) && sum != subtotal))
                throw new IllegalArgumentException("INVALID_VALUES_TOTAL");
        } else throw new IllegalArgumentException("INVALID_SPLIT_MODE");
        BigInteger denominator = BigInteger.ZERO;
        for (long value : weights) denominator = denominator.add(BigInteger.valueOf(value));
        long[] shares = new long[count];
        BigInteger[] remainders = new BigInteger[count];
        long assigned = 0;
        for (int i = 0; i < count; i++) {
            BigInteger[] qr = BigInteger.valueOf(total).multiply(BigInteger.valueOf(weights[i])).divideAndRemainder(denominator);
            shares[i] = qr[0].longValueExact(); remainders[i] = qr[1]; assigned += shares[i];
        }
        long[] extras = new long[(int)(total - assigned)];
        for (int n = 0; n < extras.length; n++) {
            int best = 0;
            for (int i = 1; i < count; i++) if (remainders[i].compareTo(remainders[best]) > 0) best = i;
            shares[best]++; extras[n] = best; remainders[best] = BigInteger.valueOf(-1);
        }
        return new Split(total, shares, extras);
    }
}
