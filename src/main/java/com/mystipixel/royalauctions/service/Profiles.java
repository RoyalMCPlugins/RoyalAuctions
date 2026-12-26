package com.mystipixel.royalauctions.service;

import com.mystipixel.royalauctions.api.AuctionPreActionEvent.Action;
import com.mystipixel.royalauctions.data.AuctionTransactions;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** What the service asks about the profile a player is on. {@link #NONE} on a server without profiles. */
public interface Profiles {

    /**
     * Why nothing may be shown to or done for the player now, as a key of messages.yml: their profile is still loading,
     * or nobody can tell whose things are whose until staff act. Null when it is known. Any thread.
     */
    String wait(UUID player);

    /** Whether the player's profile may not do this, or isn't known. Sends no message. Main thread. */
    boolean blocked(UUID player, Action action);

    /**
     * The profile the player is on; what they list, bid and buy belongs to it. Null without profiles, and while
     * it isn't known (then {@link #wait} says so and {@link #blocked} is true).
     */
    UUID active(UUID player);

    /**
     * Who may be paid right now, each with the profile they are on. Null without profiles: everyone, but only what
     * belongs to no profile. With profiles, money paid
     * to someone offline or on a profile that may not use the auction house would land on that profile, so it
     * waits. Main thread.
     */
    Map<UUID, UUID> payable();

    /** Whether the player may be paid now what is owed to {@code profile} (null: without profiles). Main thread. */
    boolean payable(UUID player, UUID profile);

    /** The names of the player's profiles by id; empty without profiles. May complete on another thread. */
    CompletableFuture<Map<UUID, String>> names(UUID player);

    /** Whether what belongs to {@code profile} is the player's where they are now. */
    default boolean reaches(UUID player, UUID profile) {
        return wait(player) == null && AuctionTransactions.reaches(active(player), profile);
    }

    Profiles NONE = new Profiles() {
        @Override
        public String wait(UUID player) {
            return null;
        }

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
            return profile == null;
        }

        @Override
        public CompletableFuture<Map<UUID, String>> names(UUID player) {
            return CompletableFuture.completedFuture(Map.of());
        }
    };
}
