package com.mystipixel.royalauctions.hooks;

import com.mystipixel.royalauctions.api.AuctionPreActionEvent;
import com.mystipixel.royalauctions.api.AuctionPreActionEvent.Action;
import com.mystipixel.royalskyblock.api.ProfilePreSwitchEvent;
import com.mystipixel.royalskyblock.api.RoyalSkyblockApi;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SkyblockProfilesTest {

    private final Plugin plugin = mock(Plugin.class);
    private final Player ironman = player(), normal = player();
    private final List<Player> left = new ArrayList<>();
    private MockedStatic<Bukkit> bukkit;
    private String wait;
    private SkyblockProfiles profiles;

    private static Player player() {
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        return player;
    }

    @BeforeEach
    void setUp() {
        Server server = mock(Server.class);
        PluginManager manager = mock(PluginManager.class);
        when(plugin.getServer()).thenReturn(server);
        when(server.getPluginManager()).thenReturn(manager);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(ironman, normal));
        bukkit.when(() -> Bukkit.getPlayer(ironman.getUniqueId())).thenReturn(ironman);
        bukkit.when(() -> Bukkit.getPlayer(normal.getUniqueId())).thenReturn(normal);
        RoyalSkyblockApi.BLOCKED.clear();
        RoyalSkyblockApi.BLOCKED.add(ironman.getUniqueId() + " auctions.collect");
        profiles = new SkyblockProfiles(plugin, player -> wait, left::add);
    }

    @AfterEach
    void close() {
        bukkit.close();
    }

    @Test
    void withoutRoyalSkyblockNothingIsHeldBack() {
        profiles.connect();
        assertNull(profiles.payable());
        assertTrue(profiles.payable(UUID.randomUUID()));
        assertFalse(profiles.blocked(ironman.getUniqueId(), Action.COLLECT));
    }

    @Test
    void theEventIsGatedAndMoneyWaitsForAProfileThatMayHaveIt() {
        profiles.connect(getClass().getClassLoader());
        assertEquals("auctions", RoyalSkyblockApi.GATED.get(AuctionPreActionEvent.class));
        assertTrue(profiles.blocked(ironman.getUniqueId(), Action.COLLECT));
        assertEquals(Set.of(normal.getUniqueId()), profiles.payable());
        assertFalse(profiles.payable(ironman.getUniqueId()));
        assertTrue(profiles.payable(normal.getUniqueId()));
        assertFalse(profiles.payable(UUID.randomUUID()), "someone offline is paid once they are back");
    }

    @Test
    void anUnfinishedExchangeHoldsAProfileChangeUnlessItIsForced() {
        wait = "wait";
        var asked = new ProfilePreSwitchEvent(normal, false);
        profiles.hold(asked);
        assertTrue(asked.isCancelled());
        assertEquals("wait", asked.denyMessage);

        var forced = new ProfilePreSwitchEvent(normal, true);
        profiles.hold(forced);
        profiles.leaving(forced);
        assertFalse(forced.isCancelled());
        assertEquals(List.of(normal), left);
    }

    @Test
    void theFeatureNamesTheAction() {
        assertEquals("auctions.bid", new AuctionPreActionEvent(normal, Action.BID, null, 5).getFeature());
    }

    @Test
    void whileRoyalSkyblockIsInstalledButNotRunningEverythingWaits() {
        Plugin skyblock = mock(Plugin.class);
        when(plugin.getServer().getPluginManager().getPlugin("RoyalSkyblock")).thenReturn(skyblock);
        profiles.connect();
        assertTrue(profiles.blocked(normal.getUniqueId(), Action.BUY));
        assertEquals(Set.of(), profiles.payable());
        assertFalse(profiles.payable(normal.getUniqueId()));
    }
}
