package com.mystipixel.royalauctions.api;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;

/**
 * A listing ended unsold: a buy-now listing nobody bought or an auction without bids. Called on the main thread
 * once the item is back in the seller's collection, on the server that settled it. Not called when a seller
 * cancels or staff take a listing down.
 */
public final class AuctionExpiredEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final AuctionListing listing;

    public AuctionExpiredEvent(AuctionListing listing) { this.listing = listing; }

    public AuctionListing listing() { return listing; }

    @Override
    public @NotNull HandlerList getHandlers() { return HANDLERS; }

    public static @NotNull HandlerList getHandlerList() { return HANDLERS; }
}
