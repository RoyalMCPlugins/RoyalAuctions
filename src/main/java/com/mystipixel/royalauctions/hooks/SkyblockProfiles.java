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
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Level;

/**
 * RoyalSkyblock's profiles: keeps gamemodes that block the auction house (Ironman) out of every action, holds
 * money back while a player isn't on a profile that may have it, and keeps a player from changing profile
 * while an exchange of theirs is unfinished. By reflection, so there is no build-time dependency. Does nothing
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
    private volatile Method featureBlocked;
    private boolean askFailed;

    /** {@code left}: runs when a player is about to change profile, while the old one is still active. */
    public SkyblockProfiles(Plugin plugin, Function<Player, String> waitReason, Consumer<Player> left) {
        this.plugin = plugin;
        this.left = left;
        this.waitReason = waitReason;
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
        try {
            Class<?> api = Class.forName(API + "RoyalSkyblockApi", true, loader);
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
    }

    private void listenForSwitches(ClassLoader loader) {
        try {
            Class<? extends Event> type = Class.forName(API + "ProfilePreSwitchEvent", true, loader).asSubclass(Event.class);
            var plugins = plugin.getServer().getPluginManager();
            plugins.registerEvent(type, this, EventPriority.NORMAL, (listener, event) -> {
                if (type.isInstance(event)) {
                    hold(event);
                }
            }, plugin, true);
            // last, once no other plugin can stop the change
            plugins.registerEvent(type, this, EventPriority.MONITOR, (listener, event) -> {
                if (type.isInstance(event)) {
                    leaving(event);
                }
            }, plugin, true);
        } catch (ClassNotFoundException older) {
            // announces no changes
        } catch (RuntimeException | LinkageError e) {
            plugin.getLogger().log(Level.WARNING, "Could not listen to RoyalSkyblock's profile changes", e);
        }
    }

    void hold(Event event) {
        try {
            Class<?> type = event.getClass();
            Player player = (Player) type.getMethod("getPlayer").invoke(event);
            String wait = waitReason.apply(player);
            // a forced change happens anyway
            if (wait != null && !(boolean) type.getMethod("isForced").invoke(event)) {
                ((Cancellable) event).setCancelled(true);
                type.getMethod("setDenyMessage", String.class).invoke(event, wait);
            }
        } catch (ReflectiveOperationException e) {
            plugin.getLogger().log(Level.WARNING, "Could not handle RoyalSkyblock's profile change", e);
        }
    }

    void leaving(Event event) {
        try {
            left.accept((Player) event.getClass().getMethod("getPlayer").invoke(event));
        } catch (ReflectiveOperationException e) {
            plugin.getLogger().log(Level.WARNING, "Could not handle RoyalSkyblock's profile change", e);
        }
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
        }
    }

    @Override
    public boolean blocked(UUID player, Action action) {
        Method ask = featureBlocked;
        if (ask == null) {
            return down();
        }
        try {
            return (boolean) ask.invoke(null, player, AuctionPreActionEvent.feature(action));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            if (!askFailed) {
                askFailed = true;
                plugin.getLogger().log(Level.WARNING, "RoyalSkyblock could not say whether a profile may use the"
                        + " auction house; collecting and payouts wait until it can.", e);
            }
            return true;
        }
    }

    @Override
    public Set<UUID> payable() {
        if (featureBlocked == null) {
            return down() ? Set.of() : null;
        }
        Set<UUID> out = new HashSet<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (!blocked(player.getUniqueId(), Action.COLLECT)) {
                out.add(player.getUniqueId());
            }
        }
        return out;
    }

    @Override
    public boolean payable(UUID player) {
        if (featureBlocked == null) {
            return !down();
        }
        return Bukkit.getPlayer(player) != null && !blocked(player, Action.COLLECT);
    }
}
