package com.mystipixel.royalauctions.api;

import org.bukkit.Material;

/** An item rarity listings can be filtered by, in the configured order. */
public interface AuctionRarity {

    String id();

    /** The configured name, with {@code &} colour codes. */
    String displayName();

    Material icon();
}
