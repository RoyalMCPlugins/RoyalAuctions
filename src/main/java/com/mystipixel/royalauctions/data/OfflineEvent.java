package com.mystipixel.royalauctions.data;

import com.mystipixel.royalauctions.api.AuctionCurrency;

import java.util.UUID;

/**
 * An event that happened while the player was offline, replayed on their next join. For
 * {@code EXPIRED} events {@code amount} is the listing count, not money; otherwise it is in {@code currency}.
 * {@code profile}: the RoyalSkyblock profile it is about, or null.
 */
public record OfflineEvent(String type, String item, double amount, long createdAt, String currency, UUID profile) {

    public OfflineEvent(String type, String item, double amount, long createdAt, String currency) {
        this(type, item, amount, createdAt, currency, null);
    }

    public OfflineEvent(String type, String item, double amount, long createdAt) {
        this(type, item, amount, createdAt, AuctionCurrency.MONEY);
    }

    public static final String SOLD = "SOLD";
    /** Sold, and the money waits: in the collection, or for the seller to be on the RoyalSkyblock profile that sold. */
    public static final String SOLD_WAITING = "SOLD_WAITING";
    public static final String OUTBID = "OUTBID";
    /** Outbid, and the bid goes back to the RoyalSkyblock profile that paid it once the player is on it. */
    public static final String OUTBID_WAITING = "OUTBID_WAITING";
    /** Staff took down an auction the player was leading; their bid came back. */
    public static final String REFUND = "REFUND";
    /** Staff took down the player's listing; the item is in the collection. */
    public static final String REMOVED = "REMOVED";
    /** Staff took down the player's listing and kept the item. */
    public static final String DELETED = "DELETED";
    public static final String WON = "WON";
    public static final String EXPIRED = "EXPIRED";
}
