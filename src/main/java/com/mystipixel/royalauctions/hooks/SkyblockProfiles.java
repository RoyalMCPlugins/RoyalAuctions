package com.mystipixel.royalauctions.hooks;

import com.mystipixel.royalauctions.api.AuctionPreActionEvent;
import com.mystipixel.royalauctions.api.AuctionPreActionEvent.Action;
import com.mystipixel.royalauctions.service.Profiles;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Level;

/**
 * RoyalSkyblock's profiles: keeps gamemodes that block the auction house (Ironman) out of every action, holds
 * money back while a player isn't on a profile that may have it, and keeps a player from changing profile
 * while an exchange of theirs is unfinished. What they list, bid and buy belongs to the profile they are on. By reflection, so there is no build-time dependency. Does nothing
 * without RoyalSkyblock, or with one too old to have the gate. While RoyalSkyblock is installed but not running,
 * the auction house stays closed.
 */
public final class SkyblockProfiles implements Listener, Profiles {

    private static final String PLUGIN = "RoyalSkyblock";
    private static final String API = "com.mystipixel.royalskyblock.api.";
    private static final String FEATURE = "auctions";

    private final Plugin plugin;
    // why the player must wait before changing profile, or null
    private final Function<Player, String> waitReason;
    private final Consumer<Player> left;
    private final Changes changes;
    private volatile Method featureBlocked;
    // null with a RoyalSkyblock too old to say; then everything belongs to the player on any profile
    private volatile Method activeProfile;
    private volatile Method profilesOf;
    private boolean askFailed;

    /** What happens to a coop member's things once they are out of the coop. Main thread. */
    public interface Changes {
        /** They were paid out: what they had on {@code from} goes to {@code to}. */
        void moved(UUID player, UUID from, UUID to);

        /** Their things stayed, and {@code heir} claimed them. May repeat. */
        void claimed(UUID former, UUID profile, Player heir);
    }

    /** {@code left}: runs when a player is about to change profile, while the old one is still active. */
    public SkyblockProfiles(Plugin plugin, Function<Player, String> waitReason, Consumer<Player> left,
                            Changes changes) {
        this.plugin = plugin;
        this.left = left;
        this.waitReason = waitReason;
        this.changes = changes;
    }

    /** Hooks into RoyalSkyblock if it is enabled now; {@link #onEnable} catches one that comes later. */
    public void connect() {
        Plugin skyblock = plugin.getServer().getPluginManager().getPlugin(PLUGIN);
        if (skyblock != null && skyblock.isEnabled()) {
            connect(skyblock.getClass().getClassLoader());
        }
    }

    void connect(ClassLoader loader) {
        featureBlocked = null;
        activeProfile = null;
        profilesOf = null;
        try {
            Class<?> api = Class.forName(API + "RoyalSkyblockApi", true, loader);
            // first: it is older than the gate
            activeProfile = api.getMethod("activeProfileId", UUID.class);
            profilesOf = api.getMethod("profilesOf", UUID.class);
            Method gate = api.getMethod("gate", Class.class, String.class);
            // asked before every action as well, so the rule holds even when the gate can't be registered
            featureBlocked = api.getMethod("featureBlocked", UUID.class, String.class);
            if (Boolean.TRUE.equals(gate.invoke(null, AuctionPreActionEvent.class, FEATURE))) {
                plugin.getLogger().info("RoyalSkyblock gates the auction house by gamemode (feature '" + FEATURE + "').");
            } else {
                plugin.getLogger().warning("RoyalSkyblock refused to gate the auction house; RoyalAuctions asks it"
                        + " before every action instead.");
            }
        } catch (ClassNotFoundException | NoSuchMethodException older) {
            plugin.getLogger().info("This RoyalSkyblock gates the auction house by command word only; update it to"
                    + " gate every action.");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            plugin.getLogger().log(Level.WARNING, "Could not register the auction house with RoyalSkyblock's gamemode gate", e);
        }
        listenForSwitches(loader);
        listen(loader, "CoopPayoutEvent", EventPriority.NORMAL, event -> changes.moved(
                ((Player) get(event, "getPlayer")).getUniqueId(), (UUID) get(event, "getFromProfile"), (UUID) get(event, "getToProfile")));
        listen(loader, "CoopForfeitClaimEvent", EventPriority.NORMAL, event -> changes.claimed(
                (UUID) get(event, "getFormerMember"), (UUID) get(event, "getProfileId"), (Player) get(event, "getPlayer")));
    }

    private interface Handler {
        void on(Event event) throws ReflectiveOperationException;
    }

    private static Object get(Event event, String getter) throws ReflectiveOperationException {
        return event.getClass().getMethod(getter).invoke(event);
    }

    private void listenForSwitches(ClassLoader loader) {
        listen(loader, "ProfilePreSwitchEvent", EventPriority.NORMAL, this::hold);
        // last, once no other plugin can stop the change
        listen(loader, "ProfilePreSwitchEvent", EventPriority.MONITOR, this::leaving);
    }

    private void listen(ClassLoader loader, String name, EventPriority priority, Handler handler) {
        try {
            Class<? extends Event> type = Class.forName(API + name, true, loader).asSubclass(Event.class);
            plugin.getServer().getPluginManager().registerEvent(type, this, priority, (listener, event) -> {
                if (!type.isInstance(event)) {
                    return;
                }
                try {
                    handler.on(event);
                } catch (ReflectiveOperationException e) {
                    plugin.getLogger().log(Level.WARNING, "Could not handle RoyalSkyblock's " + name, e);
                }
            }, plugin, true);
        } catch (ClassNotFoundException older) {
            // doesn't announce it
        } catch (RuntimeException | LinkageError e) {
            plugin.getLogger().log(Level.WARNING, "Could not listen to RoyalSkyblock's " + name, e);
        }
    }

    void hold(Event event) throws ReflectiveOperationException {
        String wait = waitReason.apply((Player) get(event, "getPlayer"));
        // a forced change happens anyway
        if (wait != null && !(boolean) get(event, "isForced")) {
            ((Cancellable) event).setCancelled(true);
            event.getClass().getMethod("setDenyMessage", String.class).invoke(event, wait);
        }
    }

    void leaving(Event event) throws ReflectiveOperationException {
        left.accept((Player) get(event, "getPlayer"));
    }

    // Installed but not running: nobody's profile can be told, and inventories and balances are not the ones
    // players get back once it runs. Everything waits until then.
    private boolean down() {
        Plugin skyblock = plugin.getServer().getPluginManager().getPlugin(PLUGIN);
        return skyblock != null && !skyblock.isEnabled();
    }

    @EventHandler
    public void onEnable(PluginEnableEvent event) {
        if (event.getPlugin().getName().equals(PLUGIN)) {
            connect(event.getPlugin().getClass().getClassLoader());
        }
    }

    @EventHandler
    public void onDisable(PluginDisableEvent event) {
        if (event.getPlugin().getName().equals(PLUGIN)) {
            featureBlocked = null;
            activeProfile = null;
            profilesOf = null;
        }
    }

    @Override
    public boolean blocked(UUID player, Action action) {
        // Also a profile not loaded yet, which RoyalSkyblock doesn't block for those who bypass its gate: nobody
        // could tell which profile they are acting for.
        if (activeProfile != null && active(player) == null) {
            return true;
        }
        Method ask = featureBlocked;
        if (ask == null) {
            return down();
        }
        try {
            return (boolean) ask.invoke(null, player, AuctionPreActionEvent.feature(action));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            askFailed(e);
            return true;
        }
    }

    private void askFailed(Throwable e) {
        if (!askFailed) {
            askFailed = true;
            plugin.getLogger().log(Level.WARNING, "RoyalSkyblock could not say whether a profile may use the"
                    + " auction house; collecting and payouts wait until it can.", e);
        }
    }

    @Override
    public UUID active(UUID player) {
        Method ask = activeProfile;
        if (ask == null) {
            return null;
        }
        try {
            return (UUID) ask.invoke(null, player);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            askFailed(e);
            return null;
        }
    }

    @Override
    public CompletableFuture<Map<UUID, String>> names(UUID player) {
        Method ask = profilesOf;
        if (ask == null) {
            return CompletableFuture.completedFuture(Map.of());
        }
        try {
            return ((CompletableFuture<?>) ask.invoke(null, player)).thenApply(found -> {
                Map<UUID, String> names = new HashMap<>();
                try {
                    for (Object profile : (List<?>) found) {
                        names.put((UUID) profile.getClass().getMethod("id").invoke(profile),
                                (String) profile.getClass().getMethod("name").invoke(profile));
                    }
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
                return names;
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    @Override
    public Map<UUID, UUID> payable() {
        if (featureBlocked == null && activeProfile == null) {
            return down() ? Map.of() : null;
        }
        Map<UUID, UUID> out = new HashMap<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (!blocked(player.getUniqueId(), Action.COLLECT)) {
                out.put(player.getUniqueId(), active(player.getUniqueId()));
            }
        }
        return out;
    }

    @Override
    public boolean payable(UUID player, UUID profile) {
        if (featureBlocked == null && activeProfile == null) {
            return !down();
        }
        return Bukkit.getPlayer(player) != null && !blocked(player, Action.COLLECT) && reaches(player, profile);
    }
}
