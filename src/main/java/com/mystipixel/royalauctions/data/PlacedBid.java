package com.mystipixel.royalauctions.data;

import java.util.UUID;

/** One bid of an auction's history; {@code placedAt} is in epoch milliseconds. */
public record PlacedBid(UUID bidderId, String bidderName, double amount, long placedAt) {
}
