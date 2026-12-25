package com.mystipixel.royalauctions.data;

import java.util.OptionalDouble;

/**
 * What a single one of an item goes for in one currency: the cheapest buy-now listing up now, and its last sale.
 * {@code lastSoldAt} is in epoch milliseconds, 0 without a sale.
 */
public record ItemPrices(OptionalDouble lowest, OptionalDouble lastSold, long lastSoldAt) {

    public static final ItemPrices NONE = new ItemPrices(OptionalDouble.empty(), OptionalDouble.empty(), 0);
}
