package com.mystipixel.royalauctions.hooks;

import com.mystipixel.royalauctions.api.AuctionPreActionEvent;
import com.mystipixel.royalauctions.api.AuctionPreActionEvent.Action;
import com.mystipixel.royalauctions.data.AuctionRows;
import com.mystipixel.royalauctions.data.AuctionTransactions;
import com.mystipixel.royalauctions.service.Profiles;
import com.mystipixel.royalcommon.profile.ProfileAnswer;
import com.mystipixel.royalcommon.profile.ProfileKey;
import com.mystipixel.royalcommon.profile.ProfileListener;
import com.mystipixel.royalcommon.profile.ProfileRows;
import com.mystipixel.royalcommon.profile.ProfileScope;
import com.mystipixel.royalcommon.profile.Skyblock;
import com.mystipixel.royalcommon.profile.SkyblockProfile;
import com.mystipixel.royalcommon.storage.MainThread;
import com.mystipixel.royalcommon.storage.TxRunner;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.stream.Collectors;

/**
 * Whose auctions, items and money are whose: the profile a player is on where RoyalSkyblock runs, the player
 * everywhere else. Keeps gamemodes that block the auction house (Ironman) out of every action, holds money back while
 * a player isn't on the profile it is owed to, and keeps a player from changing profile while an exchange of theirs
 * is unfinished. {@link ProfileScope} moves what is stored when a coop member leaves or a profile is deleted.
 */
public final class SkyblockProfiles implements Listener, Profiles {

    private static final String PLUGIN = "RoyalSkyblock";
    private static final String API = "com.mystipixel.royalskyblock.api.RoyalSkyblockApi";
    private static final String FEATURE = "auctions";
    private static final String TABLE_PREFIX = "ra";

    /** What the plugin does around a profile change. Main thread. */
    public interface Handler {
        /** Why the player must wait before changing profile, or null. */
        String waitReason(Player player);

        /** The player is about to change profile, while the old one is still active. */
        void leaving(Player player);

        /** What the player has here may be shown and paid from now on. {@code join}: they just joined. */
        void entered(Player player, boolean join);

        /** The player has things from before RoyalSkyblock and no profile of their own they may go to. */
        void oldDataWaits(Player player);
    }

    private final Plugin plugin;
    private final Handler handler;
    private ProfileScope scope;
    private AuctionRows rows;

    public SkyblockProfiles(Plugin plugin, Handler handler) {
        this.plugin = plugin;
        this.handler = handler;
    }

    /**
     * Finds out whether this server has profiles and starts listening, once the tables exist. If this throws, the
     * auction house must not open. {@code database} runs what it is given one after the other.
     */
    public void start(TxRunner tx, AuctionTransactions transactions, Executor database, MainThread main, String serverId)
            throws SQLException, IOException {
        start(ProfileScope.builder(plugin), tx, transactions, database, main, serverId,
                player -> Bukkit.getOfflinePlayer(player).getName());
        Plugin skyblock = plugin.getServer().getPluginManager().getPlugin(PLUGIN);
        if (skyblock != null && skyblock.isEnabled()) {
            gate(skyblock.getClass().getClassLoader());
        }
    }

    void start(ProfileScope.Builder builder, TxRunner tx, AuctionTransactions transactions, Executor database,
               MainThread main, String serverId, Function<UUID, String> nameOf) throws SQLException, IOException {
        rows = new AuctionRows(transactions, () -> scope.skyblock().state() != Skyblock.State.ABSENT, nameOf);
        scope = builder.rows(rows, tx, database, TABLE_PREFIX, serverId).mainThread(main).listener(new FromScope()).build();
        scope.start();
    }

    /** Call from onDisable, before the database threads stop. */
    public void stop() {
        if (scope != null) {
            scope.stop();
        }
    }

    /** For the staff commands about old data and a removed RoyalSkyblock. */
    public ProfileScope scope() {
        return scope;
    }

    void gate(ClassLoader loader) {
        try {
            var gate = Class.forName(API, true, loader).getMethod("gate", Class.class, String.class);
            if (Boolean.TRUE.equals(gate.invoke(null, AuctionPreActionEvent.class, FEATURE))) {
                plugin.getLogger().info("RoyalSkyblock gates the auction house by gamemode (feature '" + FEATURE + "').");
            } else {
                plugin.getLogger().warning("RoyalSkyblock refused to gate the auction house; RoyalAuctions asks it"
                        + " before every action instead.");
            }
        } catch (ClassNotFoundException | NoSuchMethodException older) {
            // too old for this plugin, which the console hears about anyway
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            plugin.getLogger().log(Level.WARNING, "Could not register the auction house with RoyalSkyblock's gamemode gate", e);
        }
    }

    @EventHandler
    public void onEnable(PluginEnableEvent event) {
        if (event.getPlugin().getName().equals(PLUGIN)) {
            gate(event.getPlugin().getClass().getClassLoader());
        }
    }

    private final class FromScope implements ProfileListener {

        @Override
        public void loaded(ProfileKey key, boolean join) {
            Player player = Bukkit.getPlayer(key.player());
            if (player != null) {
                handler.entered(player, join);
            }
        }

        @Override
        public void beforeSwitch(Skyblock.BeforeSwitch event) {
            Player player = Bukkit.getPlayer(event.player());
            if (player == null) {
                return;
            }
            String wait = handler.waitReason(player);
            // a forced change happens anyway
            if (wait != null && !event.forced()) {
                event.deny(wait);
                return;
            }
            handler.leaving(player);
        }

        @Override
        public void oldDataWaits(UUID id) {
            Player player = Bukkit.getPlayer(id);
            if (player != null) {
                handler.oldDataWaits(player);
            }
        }

        @Override
        public void oldDataMoved(ProfileKey to) {
            plugin.getLogger().info("Auctions, items and money of " + to.player() + " from before RoyalSkyblock are on"
                    + " their profile " + to.scope() + " now.");
        }

        @Override
        public void moved(ProfileKey from, ProfileKey to, ProfileRows.Why why) {
            if (to != null) {
                plugin.getLogger().info("Auctions, items and money of " + from + " belong to " + to + " now (" + why + ").");
                return;
            }
            String done = rows.deleted(from);
            plugin.getLogger().info("The place of " + from + " in the profile is gone" + (done == null ? "." : ": " + done + "."));
        }
    }

    @Override
    public String wait(UUID player) {
        ProfileAnswer answer = scope.now(player);
        return answer.ready() ? null : answer.reason().passing() ? "exchange.profile-loading" : "exchange.profile-closed";
    }

    @Override
    public boolean blocked(UUID player, Action action) {
        return switch (scope.now(player).mode()) {
            case PER_PLAYER -> false;
            case PER_PROFILE -> scope.skyblock().featureBlocked(player, AuctionPreActionEvent.feature(action));
            case NOT_NOW -> true;
        };
    }

    @Override
    public UUID active(UUID player) {
        ProfileAnswer answer = scope.now(player);
        return answer.mode() == ProfileAnswer.Mode.PER_PROFILE ? UUID.fromString(answer.key().scope()) : null;
    }

    @Override
    public CompletableFuture<Map<UUID, String>> names(UUID player) {
        if (scope.isPerPlayer()) {
            return CompletableFuture.completedFuture(Map.of());
        }
        return scope.skyblock().profilesOf(player).thenApply(list -> list.stream().collect(Collectors.toMap(
                SkyblockProfile::id, profile -> String.valueOf(profile.name()), (first, second) -> first)));
    }

    @Override
    public Map<UUID, UUID> payable() {
        if (scope.isPerPlayer()) {
            return null;
        }
        Map<UUID, UUID> out = new HashMap<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            UUID id = player.getUniqueId();
            if (!blocked(id, Action.COLLECT)) {
                out.put(id, active(id));
            }
        }
        return out;
    }

    @Override
    public boolean payable(UUID player, UUID profile) {
        if (scope.isPerPlayer()) {
            return profile == null && wait(player) == null;
        }
        return profile != null && Bukkit.getPlayer(player) != null && !blocked(player, Action.COLLECT) && reaches(player, profile);
    }
}
