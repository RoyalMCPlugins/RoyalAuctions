package com.mystipixel.royalauctions.api;

import org.bukkit.inventory.ItemStack;

import java.util.UUID;

/** An item waiting in a player's collection: a purchase, or a listing that came back. */
public interface AuctionClaim {

    UUID id();

    /** A copy of the item. */
    ItemStack item();

    /** Bought by the player; otherwise their own listing returned (expired or cancelled). */
    boolean purchased();

    /** Epoch milliseconds. */
    long createdAt();

    /** The RoyalSkyblock profile it belongs to, and can only be claimed on; null on a server without profiles. */
    default UUID profile() {
        return null;
    }
}
