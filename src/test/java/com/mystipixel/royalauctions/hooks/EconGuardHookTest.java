package com.mystipixel.royalauctions.hooks;

import com.mystipixel.econguard.api.EconGuard;
import com.mystipixel.royalauctions.data.AuctionTransactions;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Server;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EconGuardHookTest {
    private final UUID player = UUID.randomUUID();
    private final List<LogRecord> logged = new ArrayList<>();

    private final MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class);

    @AfterEach void reset() { EconGuard.veto = id -> true; EconGuard.reports.clear(); bukkit.close(); }

    private EconGuardHook hook(boolean econGuardEnabled) {
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override public void publish(LogRecord record) { logged.add(record); }
            @Override public void flush() { }
            @Override public void close() { }
        });
        PluginManager plugins = mock(PluginManager.class);
        if (econGuardEnabled) {
            Plugin econGuard = mock(Plugin.class);
            when(econGuard.isEnabled()).thenReturn(true);
            when(plugins.getPlugin("EconGuard")).thenReturn(econGuard);
        }
        bukkit.when(Bukkit::getServer).thenReturn(mock(Server.class));
        bukkit.when(Bukkit::getPluginManager).thenReturn(plugins);
        return new EconGuardHook(logger);
    }

    @Test void reportsNameTheProfiles() {
        EconGuardHook hook = hook(true);
        UUID apple = UUID.randomUUID(), berry = UUID.randomUUID(), other = UUID.randomUUID();
        ItemStack item = mock(ItemStack.class);
        when(item.getType()).thenReturn(Material.STONE);
        hook.report(player, "Ann", "bid", 5, false, other, "Bob", "Stone", apple, berry);
        hook.purchased(player, "Ann", other, "Bob", 5, item, "Stone", apple, berry);
        hook.saleIncome(other, "Bob", "sale", 5, player, "Ann", "Stone", item, berry, apple); // this EconGuard lacks it
        hook.report(player, "Ann", "bid", 5, false, other, "Bob", "Stone", apple, AuctionTransactions.GONE);
        hook.report(player, "Ann", "bid", 5, false, other, "Bob", "Stone", null, null);
        String a = apple.toString(), b = berry.toString();
        assertEquals(List.of(Arrays.asList("record", player, "bid", 5d, a, b), Arrays.asList("purchase", player, "auction", 5d, a, b),
                Arrays.asList("record", other, "sale", 5d, b, a), Arrays.asList("record", player, "bid", 5d, a, null),
                Arrays.asList("record", player, "bid", 5d, null, null)), EconGuard.reports);
    }

    @Test void nothingHappensWithoutEconGuard() {
        EconGuardHook hook = hook(false);
        assertFalse(hook.isPresent());
        hook.report(player, "Ann", "bid", 5, false, null, null, "Stone", UUID.randomUUID(), null);
        hook.purchased(player, "Ann", null, null, 5, mock(ItemStack.class, RETURNS_DEEP_STUBS), "Stone", null, null);
        assertTrue(EconGuard.reports.isEmpty());
        assertTrue(logged.isEmpty());
    }

    @Test void followsEconGuardsAnswer() {
        EconGuardHook hook = hook(true);
        assertTrue(hook.hasVeto());
        EconGuard.veto = id -> !id.equals(player);
        assertFalse(hook.allow(player));
        assertTrue(hook.allow(UUID.randomUUID()));
    }

    @Test void permitsWithoutEconGuard() {
        EconGuardHook hook = hook(false);
        EconGuard.veto = id -> false;
        assertFalse(hook.hasVeto());
        assertTrue(hook.allow(player));
    }

    @Test void aFailingVetoPermitsAndWarnsOnce() {
        EconGuardHook hook = hook(true);
        EconGuard.veto = id -> { throw new IllegalStateException("service gone"); };
        assertTrue(hook.allow(player));
        assertTrue(hook.allow(player));
        assertEquals(1, logged.size());
        assertEquals(Level.WARNING, logged.get(0).getLevel());
    }
}
