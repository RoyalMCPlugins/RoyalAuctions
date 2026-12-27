package com.mystipixel.royalauctions.api;

import org.bukkit.inventory.ItemStack;

import java.util.UUID;

/**
 * A listing as {@link AuctionHouse} read it: a picture of that moment. Pass it back unchanged to the
 * {@link AuctionHouse} actions, which check it against the stored listing (a buy-now price that changed
 * since is refused).
 */
public interface AuctionListing {

    UUID id();

    UUID sellerId();

    String sellerName();

    /** A copy of the item sold. */
    ItemStack item();

    /** Plain item name, as searched. */
    String displayName();

    /** Id of its {@link AuctionCategory}. */
    String category();

    /** Id of its {@link AuctionRarity}, or null without one. */
    default String rarity() {
        return null;
    }

    /** A timed auction; otherwise a buy-now listing. */
    boolean isAuction();

    /** The buy-now price, or an auction's starting bid. */
    double price();

    /** The leading bid; meaningless without {@link #hasBids()}. */
    double currentBid();

    /** The leading bidder, or null without bids. */
    UUID topBidderId();

    String topBidderName();

    int bidCount();

    boolean hasBids();

    /** The amount shown to buyers: the leading bid of an auction with bids, else {@link #price()}. */
    double displayPrice();

    /** Epoch milliseconds. */
    long createdAt();

    /** Epoch milliseconds. */
    long expiresAt();

    /** Id of the currency every amount of the listing is in. */
    String currency();

    /**
     * The RoyalSkyblock profile that listed it, which gets the money or the item back; null on a server without
     * profiles.
     */
    default UUID sellerProfile() {
        return null;
    }

    /**
     * The profile that leads, which gets the item or its bid back; null without profiles or bids, and all zeros once
     * that profile was deleted. For a sale use {@link AuctionSoldEvent#buyerProfile()}.
     */
    default UUID bidderProfile() {
        return null;
    }
}
