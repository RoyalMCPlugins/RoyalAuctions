package com.mystipixel.royalskyblock.api;

import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

import java.util.UUID;

/** The part of RoyalSkyblock's event that RoyalAuctions uses. */
public final class CoopForfeitClaimEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();
    private final Player player;
    private final UUID profileId;
    private final UUID formerMember;

    public CoopForfeitClaimEvent(Player player, UUID profileId, UUID formerMember) {
        this.player = player;
        this.profileId = profileId;
        this.formerMember = formerMember;
    }

    public Player getPlayer() {
        return player;
    }

    public UUID getProfileId() {
        return profileId;
    }

    public UUID getFormerMember() {
        return formerMember;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
