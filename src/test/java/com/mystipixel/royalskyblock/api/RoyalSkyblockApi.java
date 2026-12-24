package com.mystipixel.royalskyblock.api;

import org.bukkit.event.Event;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Stands in for RoyalSkyblock's API, which RoyalAuctions reaches by name. */
public final class RoyalSkyblockApi {

    public static final Map<Class<?>, String> GATED = new HashMap<>();
    /** "player feature" pairs that are blocked. */
    public static final Set<String> BLOCKED = new HashSet<>();

    public static boolean gate(Class<? extends Event> type, String feature) {
        GATED.put(type, feature);
        return true;
    }

    public static boolean featureBlocked(UUID player, String feature) {
        return BLOCKED.contains(player + " " + feature);
    }
}
