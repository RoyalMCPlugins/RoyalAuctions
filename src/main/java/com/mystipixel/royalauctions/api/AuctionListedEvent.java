package com.mystipixel.royalauctions.api;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;

/**
 * An item went up for sale, as an auction or buy-now listing. Called on the main thread once the listing is
 * stored and its fee paid. Informational: it cannot be cancelled ({@link AuctionPreActionEvent} can). One
 * finished by recovery after a crash is reported then; key anything you record on the listing's id.
 */
public final class AuctionListedEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final AuctionListing listing;

    public AuctionListedEvent(AuctionListing listing) { this.listing = listing; }

    public AuctionListing listing() { return listing; }

    @Override
    public @NotNull HandlerList getHandlers() { return HANDLERS; }

    public static @NotNull HandlerList getHandlerList() { return HANDLERS; }
}
