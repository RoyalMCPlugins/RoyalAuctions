package com.mystipixel.royalauctions.currency;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.OptionalInt;

/** Rounding of amounts to a currency's scale. BigDecimal.valueOf keeps 0.1 * 3 from becoming 0.30000000000000004. */
public final class Amounts {

    /** Scale of a currency that does not round (a Vault economy whose fractionalDigits() is -1). */
    public static final int UNROUNDED = -1;

    private Amounts() {
    }

    /** {@code amount} rounded up to {@code scale}; unchanged when the currency does not round. */
    public static double roundUp(double amount, int scale) {
        if (scale == UNROUNDED) {
            return amount;
        }
        return BigDecimal.valueOf(amount).setScale(scale, RoundingMode.CEILING).doubleValue();
    }

    /**
     * The larger of {@code floor} and {@code rate} of {@code amount}, never negative, rounded up to {@code scale}
     * once (left exact without a scale). In decimal: a double product turns 7% of 100 into 7.000000000000001.
     */
    public static double share(double amount, double rate, double floor, OptionalInt scale) {
        BigDecimal share = BigDecimal.valueOf(amount).multiply(BigDecimal.valueOf(rate))
                .max(BigDecimal.valueOf(floor)).max(BigDecimal.ZERO);
        return (scale.isPresent() ? rounded(share, scale.getAsInt()) : share).doubleValue();
    }

    /** The smallest fee a mayor discount can leave when the configured fee is not zero. */
    public static final BigDecimal LEAST_DISCOUNTED_FEE = new BigDecimal("0.01");

    /**
     * {@link #share(double, double, double, OptionalInt)} times {@code multiplier}, so the percent part and the
     * floor scale together, then rounded up once. A fee that is not zero stays at least
     * {@link #LEAST_DISCOUNTED_FEE} before rounding. A multiplier of 1, or one that isn't a positive number,
     * gives exactly the plain share.
     */
    public static double share(double amount, double rate, double floor, double multiplier, OptionalInt scale) {
        if (multiplier == 1.0 || !(multiplier > 0) || Double.isInfinite(multiplier)) {
            return share(amount, rate, floor, scale);
        }
        BigDecimal plain = BigDecimal.valueOf(amount).multiply(BigDecimal.valueOf(rate))
                .max(BigDecimal.valueOf(floor)).max(BigDecimal.ZERO);
        BigDecimal share = plain.multiply(BigDecimal.valueOf(multiplier));
        if (plain.signum() > 0) {
            share = share.max(LEAST_DISCOUNTED_FEE);
        }
        return (scale.isPresent() ? rounded(share, scale.getAsInt()) : share).doubleValue();
    }

    /**
     * A typed amount: {@code 1500}, {@code 1,500}, {@code 5k}, {@code 1.5m}, also {@code b} and {@code t}. Null
     * when it isn't a positive number.
     */
    public static Double parse(String input) {
        if (input == null) {
            return null;
        }
        String s = input.trim().toLowerCase(java.util.Locale.ROOT).replace(",", "").replace("$", "");
        if (s.isEmpty()) {
            return null;
        }
        // decimal, so "1.001k" is exactly 1001, not 1000.9999999999999
        int shift = "kmbt".indexOf(s.charAt(s.length() - 1)) + 1;
        if (shift > 0) {
            s = s.substring(0, s.length() - 1);
        }
        try {
            double value = new BigDecimal(s).scaleByPowerOfTen(3 * shift).doubleValue();
            return Double.isInfinite(value) || value <= 0 ? null : value;
        } catch (NumberFormatException | ArithmeticException e) {
            return null;
        }
    }

    /** Whether {@code amount} has no more than {@code scale} digits after the decimal point; any finite amount when the currency does not round. */
    public static boolean fits(double amount, int scale) {
        if (!Double.isFinite(amount)) {
            return false;
        }
        return scale == UNROUNDED || BigDecimal.valueOf(amount).stripTrailingZeros().scale() <= scale;
    }

    /** {@code a + b} in decimal, so 99.99 - 1.01 is 98.98 and not 98.97999999999999. */
    public static double sum(double a, double b) {
        return BigDecimal.valueOf(a).add(BigDecimal.valueOf(b)).doubleValue();
    }

    private static BigDecimal rounded(BigDecimal amount, int scale) {
        return scale == UNROUNDED ? amount : amount.setScale(scale, RoundingMode.CEILING);
    }
}
