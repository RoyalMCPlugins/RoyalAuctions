package com.mystipixel.royalauctions.service;

import com.mystipixel.royalauctions.api.AuctionPreActionEvent.Action;
import com.mystipixel.royalauctions.data.AuctionTransactions;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** What the service asks about the profile a player is on. {@link #NONE} on a server without profiles. */
public interface Profiles {

    /** Whether the player's profile may not do this, or isn't loaded yet. Sends no message. Main thread. */
    boolean blocked(UUID player, Action action);

    /**
     * The profile the player is on; what they list, bid and buy belongs to it. Null without profiles, and while
     * it isn't known (then {@link #blocked} is true).
     */
    UUID active(UUID player);

    /**
     * Who may be paid right now, each with the profile they are on, or null for everyone. With profiles, money paid
     * to someone offline or on a profile that may not use the auction house would land on that profile, so it
     * waits. Main thread.
     */
    Map<UUID, UUID> payable();

    /** Whether the player may be paid now what is owed to {@code profile} (null: to them on any). Main thread. */
    boolean payable(UUID player, UUID profile);

    /** The names of the player's profiles by id; empty without profiles. May complete on another thread. */
    CompletableFuture<Map<UUID, String>> names(UUID player);

    /** Whether the player is on a profile that may have what belongs to {@code profile}. */
    default boolean reaches(UUID player, UUID profile) {
        return AuctionTransactions.reaches(active(player), profile);
    }

    Profiles NONE = new Profiles() {
        @Override
        public boolean blocked(UUID player, Action action) {
            return false;
        }

        @Override
        public UUID active(UUID player) {
            return null;
        }

        @Override
        public Map<UUID, UUID> payable() {
            return null;
        }

        @Override
        public boolean payable(UUID player, UUID profile) {
            return true;
        }

        @Override
        public CompletableFuture<Map<UUID, String>> names(UUID player) {
            return CompletableFuture.completedFuture(Map.of());
        }
    };
}
