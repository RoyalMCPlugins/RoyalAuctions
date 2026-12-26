package com.mystipixel.royalauctions.service;

import com.mystipixel.royalauctions.config.PluginConfig;
import com.mystipixel.royalauctions.currency.Currencies;
import com.mystipixel.royalauctions.data.AuctionDatabase;
import com.mystipixel.royalauctions.data.OfflineEvent;
import com.mystipixel.royalauctions.message.MessageManager;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;

/**
 * Replays events from while a player was offline as a short summary after they join, and reminds
 * them of anything waiting in their collection unless the summary already pointed there.
 *
 * <p>Read, send, then delete by row id, so a disconnect or crash leaves events queued. One delivery
 * per player at a time, so a join and a live notification cannot show the same events twice.
 */
public final class OfflineEventNotifier implements Listener {

    private static final long DELAY_TICKS = 60L;
    // after RoyalSkyblock's own message about the change
    private static final long SWITCH_DELAY_TICKS = 20L;
    private static final int MAX_LINES = 8;

    private final JavaPlugin plugin;
    private final AuctionDatabase db;
    private final MessageManager messages;
    private final Currencies currencies;
    private final PluginConfig config;
    private final Workers workers;
    private final Profiles profiles;
    private final Set<UUID> delivering = ConcurrentHashMap.newKeySet();
    private final Set<UUID> again = ConcurrentHashMap.newKeySet();
    private final Set<UUID> remind = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean polling = new AtomicBoolean();
    // Newest event id the last full poll saw; the per-player lookup runs only once it moves.
    private volatile long polledEventId = -1;

    // earnings: per currency, never summed across currencies
    private record Waiting(int items, Map<String, Double> earnings) {
        static final Waiting NOTHING = new Waiting(0, Map.of());

        boolean any() {
            return items > 0 || !earnings.isEmpty();
        }
    }

    public OfflineEventNotifier(JavaPlugin plugin, AuctionDatabase db, MessageManager messages, Currencies currencies,
                                PluginConfig config, Workers workers, Profiles profiles) {
        this.plugin = plugin;
        this.db = db;
        this.messages = messages;
        this.currencies = currencies;
        this.config = config;
        this.workers = workers;
        this.profiles = profiles;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            // with profiles the reminder comes with the profile, see entered()
            if (profiles.wait(id) == null && profiles.active(id) == null) remind.add(id);
            start(id);
        }, DELAY_TICKS);
    }

    /** The player's profile is loaded, on join or after a change: reminds them of what waits on it. Main thread. */
    public void entered(UUID id, boolean join) {
        if (workers.closing()) return;
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            remind.add(id);
            start(id);
        }, join ? DELAY_TICKS : SWITCH_DELAY_TICKS);
    }

    /** Delivers now to an online recipient; offline players' notices wait for their join. */
    public void notifyOnline(UUID id) {
        workers.sync(() -> {
            Player player = Bukkit.getPlayer(id);
            if (player != null && player.isOnline()) start(id);
        });
    }

    /**
     * Delivers events another server queued for players online here (a sale or outbid that happened
     * there). Call on the main thread; a poll still running makes the next one skip.
     */
    public void pollOnline(Collection<UUID> online) {
        if (online.isEmpty() || workers.closing() || !polling.compareAndSet(false, true)) return;
        List<UUID> players = List.copyOf(online);
        workers.async(() -> {
            try {
                long latest = db.latestEventId();
                if (latest == polledEventId) return;
                db.playersWithEvents(players).forEach(this::notifyOnline);
                polledEventId = latest;
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Could not check for auction events from other servers", e);
            } finally {
                polling.set(false);
            }
        });
    }

    private void start(UUID id) {
        if (workers.closing()) return;
        if (!delivering.add(id)) {
            again.add(id);                       // picked up when the running delivery finishes
            return;
        }
        workers.async(() -> deliver(id));
    }

    private void deliver(UUID id) {
        boolean joined = remind.remove(id);
        Map<Long, OfflineEvent> events;
        Waiting waiting;
        try {
            events = db.peekEvents(id);
            waiting = joined ? waiting(id) : Waiting.NOTHING;
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Could not read the join notice (offline events, collection) for " + id, e);
            polledEventId = -1;                  // let the next poll try again
            finish(id);
            return;
        }
        if (events.isEmpty() && !waiting.any()) {
            finish(id);
            return;
        }
        // a notice says which of the player's profiles it is about
        boolean named = events.values().stream().anyMatch(event -> event.profile() != null);
        CompletableFuture<Map<UUID, String>> names = named ? profiles.names(id).exceptionally(e -> Map.of())
                : CompletableFuture.completedFuture(Map.of());
        names.thenAccept(found -> show(id, events, waiting, found));
    }

    private void show(UUID id, Map<Long, OfflineEvent> events, Waiting waiting, Map<UUID, String> names) {
        workers.sync(() -> {
            Player player = Bukkit.getPlayer(id);
            if (player == null || !player.isOnline()) {
                finish(id);                      // left before delivery: the events stay queued
                return;
            }
            boolean pointedAtCollect = !events.isEmpty() && send(player, List.copyOf(events.values()), names);
            if (waiting.any() && !pointedAtCollect) {
                messages.send(player, "collection.waiting", "items", String.valueOf(waiting.items()),
                        "earnings", currencies.formatTotals(waiting.earnings(), messages.text("gui.amount-separator")));
            }
            if (events.isEmpty()) {
                finish(id);
                return;
            }
            List<Long> shown = new ArrayList<>(events.keySet());
            workers.async(() -> {
                try {
                    db.deleteEvents(shown);
                } catch (Exception e) {
                    plugin.getLogger().log(Level.WARNING, "Could not clear delivered offline auction events", e);
                    polledEventId = -1;
                } finally {
                    finish(id);
                }
            });
        });
    }

    private Waiting waiting(UUID id) throws SQLException {
        if (profiles.wait(id) != null) return Waiting.NOTHING;
        UUID profile = profiles.active(id);
        int items = db.countCollectionItems(id, profile);
        Map<String, Double> earnings = config.manualEarnings()
                ? AuctionService.earningsByCurrency(db.transactions().unclaimedEarnings(id, profile)) : Map.of();
        return new Waiting(items, earnings);
    }

    private void finish(UUID id) {
        delivering.remove(id);
        if (again.remove(id)) start(id);
    }

    private static final UUID HERE = new UUID(0, 0);

    // nothing for a profile that isn't the player's any more
    private String on(UUID profile, Map<UUID, String> names) {
        return names.containsKey(profile) ? messages.text("away.on-profile", "profile", names.get(profile)) : "";
    }

    // Returns true if a line pointing at /ah collect (won auction, expired listings) was shown.
    private boolean send(Player player, List<OfflineEvent> events, Map<UUID, String> names) {
        messages.send(player, "away.header");
        UUID here = profiles.active(player.getUniqueId());

        // Expired listings collapse into one count line however many sweeps produced them.
        Map<UUID, Long> expired = new LinkedHashMap<>();
        for (OfflineEvent event : events) {
            if (OfflineEvent.EXPIRED.equals(event.type())) {
                UUID profile = event.profile();
                // names is empty when they couldn't be read
                if (profile == null || profile.equals(here) || names.isEmpty()) expired.merge(HERE, (long) event.amount(), Long::sum);
                else expired.merge(profile, (long) event.amount(), Long::sum);
            }
        }

        int lines = 0;
        int hidden = 0;
        boolean pointedAtCollect = expired.containsKey(HERE);
        for (OfflineEvent event : events) {
            if (OfflineEvent.EXPIRED.equals(event.type())) {
                continue;
            }
            if (lines >= MAX_LINES) {
                hidden++;
                continue;
            }
            boolean elsewhere = event.profile() != null && !event.profile().equals(here);
            String item = (event.item() == null ? messages.text("away.unknown-item") : event.item())
                    + (elsewhere ? on(event.profile(), names) : "");
            String amount = currencies.format(event.currency(), event.amount());
            switch (event.type()) {
                case OfflineEvent.SOLD -> messages.send(player, "away.sold", "item", item, "amount", amount);
                case OfflineEvent.SOLD_WAITING -> {
                    boolean byHand = config.manualEarnings();
                    // else paid within moments to a player who is on the profile that sold
                    messages.send(player, byHand ? "away.sold-waiting" : elsewhere ? "away.sold-elsewhere" : "away.sold",
                            "item", item, "amount", amount);
                    pointedAtCollect |= byHand && !elsewhere;
                }
                case OfflineEvent.OUTBID -> messages.send(player, "away.outbid", "item", item, "amount", amount);
                // paid within moments to a player who is on the profile that bid
                case OfflineEvent.OUTBID_WAITING -> messages.send(player, elsewhere ? "away.outbid-waiting" : "away.outbid", "item", item, "amount", amount);
                case OfflineEvent.REFUND -> messages.send(player, "away.refunded", "item", item, "amount", amount);
                case OfflineEvent.REMOVED -> {
                    messages.send(player, "away.removed", "item", item);
                    pointedAtCollect |= !elsewhere;
                }
                case OfflineEvent.DELETED -> messages.send(player, "away.deleted", "item", item);
                case OfflineEvent.WON -> {
                    messages.send(player, "away.won", "item", item, "amount", amount);
                    pointedAtCollect |= !elsewhere;
                }
                default -> {
                    continue;                    // a type from a future version: skip
                }
            }
            lines++;
        }
        expired.forEach((profile, count) -> {
            if (profile.equals(HERE)) messages.send(player, "away.expired", "count", String.valueOf(count));
            else messages.send(player, "away.expired-elsewhere", "count", String.valueOf(count), "profile", names.getOrDefault(profile, "?"));
        });
        if (hidden > 0) {
            messages.send(player, "away.more", "count", String.valueOf(hidden));
        }
        return pointedAtCollect;
    }
}
