package com.mystipixel.royalauctions.service;

import org.bukkit.entity.Player;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * An online player's own numbers for placeholders, on the profile they are on. A scoreboard asks many times a second, so
 * the answer comes from memory and is read again in the background once it is {@link #FRESH_MILLIS} old. All zero
 * until the first read, also the first one after a profile change.
 */
public final class PlayerStats {

    /** {@code earnings}: waiting sale money as text, per currency; empty when none. */
    public record Stats(int selling, int bids, int winning, int items, String earnings) {
        static final Stats NONE = new Stats(0, 0, 0, 0, "");

        public int outbid() {
            return Math.max(0, bids - winning);
        }
    }

    static final long FRESH_MILLIS = 10_000;

    private record Entry(UUID profile, Stats stats, long read) {
    }

    private final AuctionService service;
    private final Map<UUID, Entry> entries = new ConcurrentHashMap<>();

    public PlayerStats(AuctionService service) {
        this.service = service;
    }

    public Stats of(Player player) {
        UUID id = player.getUniqueId();
        if (!service.isKnown(id)) {
            return Stats.NONE;
        }
        UUID profile = service.profile(id);
        long now = System.currentTimeMillis();
        Entry entry = entries.get(id);
        if (entry != null && !Objects.equals(entry.profile(), profile)) {
            entry = null;
        }
        if (entry != null && now - entry.read() <= FRESH_MILLIS) {
            return entry.stats();
        }
        Stats last = entry == null ? Stats.NONE : entry.stats();
        Entry asked = new Entry(profile, last, now);
        entries.put(id, asked); // one read at a time
        // the read may end after the player left, changed profile, or their things were moved
        service.loadStats(id, profile, stats -> entries.replace(id, asked, new Entry(profile, stats, System.currentTimeMillis())));
        return last;
    }

    public void forget(UUID player) {
        entries.remove(player);
    }
}
