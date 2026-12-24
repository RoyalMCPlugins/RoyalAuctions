package com.mystipixel.royalauctions.data;

import com.mystipixel.royalauctions.currency.Amounts;

import java.util.OptionalInt;

/**
 * The sale tax a listing was created with: {@code rate} of the final price, at least {@code minimum}, both
 * times the seller's RoyalMayors {@code multiplier}, rounded up to the currency's {@code scale}
 * ({@link Amounts#UNROUNDED} for one that doesn't round). Stored on the listing, so a config change or a new
 * mayor never changes the tax of a listing already up.
 */
public record TaxTerms(double rate, double minimum, double multiplier, int scale) {

    /** The tax on a sale at {@code price}: never negative, never more than the price. */
    public double taxOn(double price) {
        if (!(price > 0) || !(rate > 0 || minimum > 0)) return 0;
        double tax = Amounts.share(price, rate, minimum, multiplier, OptionalInt.of(scale));
        return Math.min(price, Math.max(0, tax));
    }

    /** The least a sale is taxed, 0 without a minimum. */
    public double leastTax() {
        return minimum > 0 ? Amounts.share(0, rate, minimum, multiplier, OptionalInt.of(scale)) : 0;
    }
}
