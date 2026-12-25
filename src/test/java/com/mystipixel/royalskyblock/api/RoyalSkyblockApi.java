package com.mystipixel.royalskyblock.api;

import org.bukkit.event.Event;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Stands in for RoyalSkyblock's API, which RoyalAuctions reaches by name. */
public final class RoyalSkyblockApi {

    public static final Map<Class<?>, String> GATED = new HashMap<>();
    /** "player feature" pairs that are blocked. */
    public static final Set<String> BLOCKED = new HashSet<>();
    public static final Map<UUID, UUID> ACTIVE = new HashMap<>();

    public record ProfileInfo(UUID id, String name) {
    }

    public static boolean gate(Class<? extends Event> type, String feature) {
        GATED.put(type, feature);
        return true;
    }

    public static boolean featureBlocked(UUID player, String feature) {
        return BLOCKED.contains(player + " " + feature);
    }

    public static UUID activeProfileId(UUID player) {
        return ACTIVE.get(player);
    }

    public static CompletableFuture<List<ProfileInfo>> profilesOf(UUID player) {
        return CompletableFuture.completedFuture(List.of(new ProfileInfo(ACTIVE.get(player), "Apple")));
    }
}
