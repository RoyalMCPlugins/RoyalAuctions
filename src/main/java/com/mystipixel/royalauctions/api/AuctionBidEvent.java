package com.mystipixel.royalauctions.api;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;

import java.util.UUID;

/**
 * A bid was placed, also when the leader raised their own. Called on the main thread once the bid is paid and
 * stored, on the server it was placed on. Informational: it cannot be cancelled ({@link AuctionPreActionEvent}
 * can). One finished by recovery after a crash is reported then, possibly after later bids.
 */
public final class AuctionBidEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final AuctionListing listing;
    private final UUID bidderId;
    private final String bidderName;
    private final UUID bidderProfile;
    private final double amount;
    private final double paid;

    public AuctionBidEvent(AuctionListing listing, UUID bidderId, String bidderName, double amount, double paid) {
        this(listing, bidderId, bidderName, null, amount, paid);
    }

    public AuctionBidEvent(AuctionListing listing, UUID bidderId, String bidderName, UUID bidderProfile, double amount, double paid) {
        this.bidderProfile = bidderProfile; this.listing = listing; this.bidderId = bidderId; this.bidderName = bidderName; this.amount = amount; this.paid = paid;
    }

    /** The auction with this bid on it. */
    public AuctionListing listing() { return listing; }
    public UUID bidderId() { return bidderId; }
    public String bidderName() { return bidderName; }
    /** The RoyalSkyblock profile that bid; null without profiles. */
    public UUID bidderProfile() { return bidderProfile; }
    /** The whole bid, in the listing's currency. */
    public double amount() { return amount; }
    /** What it cost them now: less than the bid for a leader raising their own. */
    public double paid() { return paid; }

    @Override
    public @NotNull HandlerList getHandlers() { return HANDLERS; }

    public static @NotNull HandlerList getHandlerList() { return HANDLERS; }
}
