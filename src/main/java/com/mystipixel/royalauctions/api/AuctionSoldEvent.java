package com.mystipixel.royalauctions.api;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;

import java.util.UUID;

/**
 * A listing sold: a buy-now purchase, or an auction that ended with a bid. Called on the main thread
 * once the sale is committed (the item waits for the buyer, the payout for the seller), in any
 * currency. Informational: it cannot be cancelled. A sale finished by recovery after a crash is
 * reported then; key anything you record on {@link #listingId()}.
 */
public final class AuctionSoldEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final UUID listingId;
    private final UUID sellerId;
    private final String sellerName;
    private final UUID buyerId;
    private final String buyerName;
    private final double price;
    private final String currency;
    private final String itemName;
    private final boolean auction;
    private final double tax;
    private final AuctionListing listing;
    private final UUID buyerProfile;

    public AuctionSoldEvent(UUID listingId, UUID sellerId, String sellerName, UUID buyerId, String buyerName,
                            double price, String currency, String itemName, boolean auction) {
        this(listingId, sellerId, sellerName, buyerId, buyerName, price, currency, itemName, auction, 0);
    }

    public AuctionSoldEvent(UUID listingId, UUID sellerId, String sellerName, UUID buyerId, String buyerName,
                            double price, String currency, String itemName, boolean auction, double tax) {
        this(listingId, sellerId, sellerName, buyerId, buyerName, price, currency, itemName, auction, tax, null);
    }

    public AuctionSoldEvent(UUID listingId, UUID sellerId, String sellerName, UUID buyerId, String buyerName,
                            double price, String currency, String itemName, boolean auction, double tax, AuctionListing listing) {
        this(listingId, sellerId, sellerName, buyerId, buyerName, price, currency, itemName, auction, tax, listing, null);
    }

    public AuctionSoldEvent(UUID listingId, UUID sellerId, String sellerName, UUID buyerId, String buyerName,
                            double price, String currency, String itemName, boolean auction, double tax, AuctionListing listing,
                            UUID buyerProfile) {
        this.listingId = listingId; this.sellerId = sellerId; this.sellerName = sellerName;
        this.buyerId = buyerId; this.buyerName = buyerName; this.price = price;
        this.currency = currency; this.itemName = itemName; this.auction = auction; this.tax = tax;
        this.listing = listing; this.buyerProfile = buyerProfile;
    }

    public UUID listingId() { return listingId; }
    public UUID sellerId() { return sellerId; }
    public String sellerName() { return sellerName; }
    public UUID buyerId() { return buyerId; }
    public String buyerName() { return buyerName; }
    /** What the buyer paid, before the seller's sale tax, in {@link #currency()}. */
    public double price() { return price; }
    /** The {@link AuctionCurrency#id()} of the listing, {@link AuctionCurrency#MONEY} for Vault money. */
    public String currency() { return currency; }
    /** The listing's item name as shown in the menus, plain text. */
    public String itemName() { return itemName; }
    /** True for an auction won by its top bid, false for a buy-now purchase. */
    public boolean auction() { return auction; }
    /** The sale tax taken from the seller's payout ({@code listings.tax}), 0 when untaxed; the seller earns {@code price() - tax()}. */
    public double tax() { return tax; }
    /** The listing sold, with its item; null in an event another plugin made. */
    public AuctionListing listing() { return listing; }
    /** The RoyalSkyblock profile that sold it and gets the money; null without profiles. */
    public UUID sellerProfile() { return listing == null ? null : listing.sellerProfile(); }
    /** The profile that bought it and gets the item; null without profiles, all zeros when it was deleted meanwhile. */
    public UUID buyerProfile() { return buyerProfile; }

    @Override
    public @NotNull HandlerList getHandlers() { return HANDLERS; }

    public static @NotNull HandlerList getHandlerList() { return HANDLERS; }
}
