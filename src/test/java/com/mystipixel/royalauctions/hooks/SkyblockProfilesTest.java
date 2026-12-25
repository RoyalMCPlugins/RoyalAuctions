package com.mystipixel.royalauctions.hooks;

import com.mystipixel.royalauctions.api.AuctionPreActionEvent;
import com.mystipixel.royalauctions.api.AuctionPreActionEvent.Action;
import com.mystipixel.royalskyblock.api.CoopForfeitClaimEvent;
import com.mystipixel.royalskyblock.api.CoopPayoutEvent;
import com.mystipixel.royalskyblock.api.ProfilePreSwitchEvent;
import com.mystipixel.royalskyblock.api.RoyalSkyblockApi;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.plugin.EventExecutor;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.MockedStatic;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SkyblockProfilesTest {

    private final Plugin plugin = mock(Plugin.class);
    private final Player ironman = player(), normal = player();
    private final List<Player> left = new ArrayList<>();
    private final List<List<UUID>> changes = new ArrayList<>();
    private final UUID profile = UUID.randomUUID();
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
        RoyalSkyblockApi.ACTIVE.clear();
        RoyalSkyblockApi.ACTIVE.put(ironman.getUniqueId(), UUID.randomUUID());
        RoyalSkyblockApi.ACTIVE.put(normal.getUniqueId(), profile);
        RoyalSkyblockApi.BLOCKED.add(ironman.getUniqueId() + " auctions.collect");
        profiles = new SkyblockProfiles(plugin, player -> wait, left::add, new SkyblockProfiles.Changes() {
            @Override
            public void moved(UUID player, UUID from, UUID to) {
                changes.add(List.of(player, from, to));
            }

            @Override
            public void claimed(UUID former, UUID profile, Player heir) {
                changes.add(List.of(former, profile, heir.getUniqueId()));
            }
        });
    }

    @AfterEach
    void close() {
        bukkit.close();
    }

    @Test
    void withoutRoyalSkyblockNothingIsHeldBack() {
        profiles.connect();
        assertNull(profiles.payable());
        assertTrue(profiles.payable(UUID.randomUUID(), null));
        assertFalse(profiles.blocked(ironman.getUniqueId(), Action.COLLECT));
    }

    @Test
    void theEventIsGatedAndMoneyWaitsForAProfileThatMayHaveIt() {
        profiles.connect(getClass().getClassLoader());
        assertEquals("auctions", RoyalSkyblockApi.GATED.get(AuctionPreActionEvent.class));
        assertTrue(profiles.blocked(ironman.getUniqueId(), Action.COLLECT));
        assertEquals(Map.of(normal.getUniqueId(), profile), profiles.payable());
        assertFalse(profiles.payable(ironman.getUniqueId(), null));
        assertTrue(profiles.payable(normal.getUniqueId(), null));
        assertFalse(profiles.payable(UUID.randomUUID(), null), "someone offline is paid once they are back");
    }

    @Test
    void anUnfinishedExchangeHoldsAProfileChangeUnlessItIsForced() throws Exception {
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
        assertEquals(Map.of(), profiles.payable());
        assertFalse(profiles.payable(normal.getUniqueId(), null));
    }

    @Test
    void moneyIsOnlyPaidOnTheProfileItIsFor() {
        assertNull(profiles.active(normal.getUniqueId()), "no profiles without RoyalSkyblock");
        assertTrue(profiles.payable(normal.getUniqueId(), UUID.randomUUID()));
        profiles.connect(getClass().getClassLoader());
        assertEquals(profile, profiles.active(normal.getUniqueId()));
        assertTrue(profiles.payable(normal.getUniqueId(), profile));
        assertFalse(profiles.payable(normal.getUniqueId(), UUID.randomUUID()));
        assertEquals(Map.of(profile, "Apple"), profiles.names(normal.getUniqueId()).join());
    }

    @Test
    void whileAProfileIsLoadingEverythingWaits() {
        profiles.connect(getClass().getClassLoader());
        RoyalSkyblockApi.ACTIVE.remove(normal.getUniqueId());
        assertTrue(profiles.blocked(normal.getUniqueId(), Action.BUY));
        assertFalse(profiles.payable(normal.getUniqueId(), null));
        assertEquals(Map.of(), profiles.payable());
    }

    @Test
    void whatACoopMemberLeavesFollowsRoyalSkyblock() {
        List<EventExecutor> executors = new ArrayList<>();
        List<Class<?>> types = new ArrayList<>();
        PluginManager manager = plugin.getServer().getPluginManager();
        doAnswer(call -> {
            types.add(call.getArgument(0));
            executors.add(call.getArgument(3));
            return null;
        }).when(manager).registerEvent(any(), any(), any(), any(), any(), anyBoolean());
        profiles.connect(getClass().getClassLoader());
        UUID coop = UUID.randomUUID();
        fire(types, executors, new CoopPayoutEvent(normal, coop, profile));
        fire(types, executors, new CoopForfeitClaimEvent(normal, coop, ironman.getUniqueId()));
        assertEquals(List.of(List.of(normal.getUniqueId(), coop, profile),
                List.of(ironman.getUniqueId(), coop, normal.getUniqueId())), changes);
    }

    private void fire(List<Class<?>> types, List<EventExecutor> executors, Event event) {
        for (int i = 0; i < types.size(); i++) {
            if (types.get(i) == event.getClass()) {
                assertDoesNotThrow(callOf(executors.get(i), event));
            }
        }
    }

    private Executable callOf(EventExecutor executor, Event event) {
        return () -> executor.execute(profiles, event);
    }
}
