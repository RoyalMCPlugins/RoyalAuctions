package com.mystipixel.royalskyblock.api;

import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/** The part of RoyalSkyblock's event that RoyalAuctions uses. */
public final class ProfilePreSwitchEvent extends Event implements Cancellable {

    private static final HandlerList HANDLERS = new HandlerList();
    private final Player player;
    private final boolean forced;
    private boolean cancelled;
    public String denyMessage;

    public ProfilePreSwitchEvent(Player player, boolean forced) {
        this.player = player;
        this.forced = forced;
    }

    public Player getPlayer() {
        return player;
    }

    public boolean isForced() {
        return forced;
    }

    public void setDenyMessage(String text) {
        denyMessage = text;
    }

    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public void setCancelled(boolean cancel) {
        cancelled = cancel;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
