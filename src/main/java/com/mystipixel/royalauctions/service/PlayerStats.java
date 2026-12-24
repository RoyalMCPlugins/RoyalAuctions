package com.mystipixel.royalauctions.service;

import org.bukkit.entity.Player;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * An online player's own numbers for placeholders. A scoreboard asks many times a second, so the answer comes
 * from memory and is read again in the background once it is {@link #FRESH_MILLIS} old. All zero until the first read.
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

    private record Entry(Stats stats, long read) {
    }

    private final AuctionService service;
    private final Map<UUID, Entry> entries = new ConcurrentHashMap<>();

    public PlayerStats(AuctionService service) {
        this.service = service;
    }

    public Stats of(Player player) {
        UUID id = player.getUniqueId();
        long now = System.currentTimeMillis();
        Entry entry = entries.get(id);
        if (entry == null || now - entry.read() > FRESH_MILLIS) {
            Stats last = entry == null ? Stats.NONE : entry.stats();
            entries.put(id, new Entry(last, now)); // one read at a time
            service.loadStats(id, stats -> {
                // the read may end after the player left
                if (player.isOnline()) entries.put(id, new Entry(stats, System.currentTimeMillis()));
                else entries.remove(id);
            });
            return last;
        }
        return entry.stats();
    }

    public void forget(UUID player) {
        entries.remove(player);
    }
}
