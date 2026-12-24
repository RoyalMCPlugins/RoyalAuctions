package com.mystipixel.royalauctions.api;

import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

import java.util.Locale;

/**
 * Fired on the main thread before a player lists, bids, buys or collects, whatever started it: a command, the
 * chest menus, or another plugin through {@link AuctionHouse}. Nothing has moved yet. Cancel it to refuse the
 * action; RoyalAuctions then says nothing, so the plugin that cancels explains why.
 *
 * <p>Listing fires it more than once: when the item is put into the create screen and again when the listing
 * is confirmed. Don't count listings with it.
 *
 * <p>RoyalSkyblock's feature gate listens to it under the feature {@code auctions}. {@link #getFeature()} is
 * the part of it, so a gamemode can also block only one.
 */
public final class AuctionPreActionEvent extends Event implements Cancellable {

    public enum Action {
        /** Listing an item. */
        SELL,
        BID,
        /** A buy-now purchase. */
        BUY,
        /** Taking an item or sale earnings out of the collection. */
        COLLECT
    }

    private static final HandlerList HANDLERS = new HandlerList();

    private final Player player;
    private final Action action;
    private final AuctionListing listing;
    private final double amount;
    private boolean cancelled;

    /** RoyalAuctions fires this event; other plugins listen to it. */
    public AuctionPreActionEvent(Player player, Action action, AuctionListing listing, double amount) {
        this.player = player;
        this.action = action;
        this.listing = listing;
        this.amount = amount;
    }

    public Player getPlayer() {
        return player;
    }

    public Action getAction() {
        return action;
    }

    /** The listing bid on or bought, null for {@link Action#SELL} and {@link Action#COLLECT}. */
    public AuctionListing getListing() {
        return listing;
    }

    /** The bid or the price paid, in the listing's currency; 0 for {@link Action#SELL} and {@link Action#COLLECT}. */
    public double getAmount() {
        return amount;
    }

    /** {@code auctions.sell}, {@code auctions.bid}, {@code auctions.buy} or {@code auctions.collect}. */
    public String getFeature() {
        return feature(action);
    }

    public static String feature(Action action) {
        return "auctions." + action.name().toLowerCase(Locale.ROOT);
    }

    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public void setCancelled(boolean cancel) {
        this.cancelled = cancel;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
