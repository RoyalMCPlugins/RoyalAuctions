package com.mystipixel.royalauctions.service;

import com.mystipixel.royalauctions.api.AuctionPreActionEvent.Action;

import java.util.Set;
import java.util.UUID;

/** What the service asks about the profile a player is on. {@link #NONE} on a server without profiles. */
public interface Profiles {

    /** Whether the player's profile may not do this, or isn't loaded yet. Sends no message. Main thread. */
    boolean blocked(UUID player, Action action);

    /**
     * Who may be paid right now, or null for everyone. With profiles, money paid to someone offline or on a
     * profile that may not use the auction house would land on that profile, so it waits. Main thread.
     */
    Set<UUID> payable();

    /** {@link #payable} for one player. Main thread. */
    boolean payable(UUID player);

    Profiles NONE = new Profiles() {
        @Override
        public boolean blocked(UUID player, Action action) {
            return false;
        }

        @Override
        public Set<UUID> payable() {
            return null;
        }

        @Override
        public boolean payable(UUID player) {
            return true;
        }
    };
}
