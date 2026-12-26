package com.mystipixel.royalauctions.hooks;

import com.mystipixel.royalauctions.api.AuctionPreActionEvent.Action;
import com.mystipixel.royalauctions.data.AuctionDatabase;
import com.mystipixel.royalauctions.data.AuctionTransactions;
import com.mystipixel.royalauctions.data.Listing;
import com.mystipixel.royalauctions.data.ListingStatus;
import com.mystipixel.royalauctions.data.ListingType;
import com.mystipixel.royalcommon.profile.ProfileScope;
import com.mystipixel.royalcommon.profile.ProfileScope.Outcome;
import com.mystipixel.royalcommon.profile.Skyblock;
import com.mystipixel.royalcommon.profile.testing.PretendSkyblock;
import com.mystipixel.royalcommon.storage.DbExecutor;
import com.mystipixel.royalcommon.storage.MainQueue;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

// The auction tables behind royal-common's profile helper, with a stand-in for RoyalSkyblock and real SQLite.
class SkyblockProfilesTest {

    private static final byte[] ITEM = {1, 2, 3};

    @TempDir
    Path folder;

    private final Logger logger = Logger.getAnonymousLogger();
    private final MainQueue main = new MainQueue(task -> { }, logger);
    private final DbExecutor worker = new DbExecutor("Test", main, logger);
    private final UUID ann = UUID.randomUUID(), bob = UUID.randomUUID();
    private final List<String> heard = new ArrayList<>();
    private MockedStatic<Bukkit> bukkit;
    private AuctionDatabase db;
    private AuctionTransactions tx;
    private PretendSkyblock skyblock;
    private SkyblockProfiles profiles;
    private String wait;

    @BeforeEach
    void setUp() throws Exception {
        logger.setUseParentHandlers(false);
        bukkit = mockStatic(Bukkit.class);
        List<Player> online = new ArrayList<>();
        for (UUID id : List.of(ann, bob)) {
            Player player = mock(Player.class);
            when(player.getUniqueId()).thenReturn(id);
            bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(player);
            online.add(player);
        }
        bukkit.when(Bukkit::getOnlinePlayers).thenReturn(online);
        db = new AuctionDatabase(folder.toFile(), new YamlConfiguration(), logger);
        db.init();
        tx = db.transactions();
    }

    @AfterEach
    void close() {
        if (profiles != null) {
            profiles.stop();
        }
        worker.shutdown(java.time.Duration.ofSeconds(5));
        db.close();
        bukkit.close();
    }

    private void start(Skyblock.State state) throws Exception {
        if (profiles != null) {
            profiles.stop();
        }
        skyblock = new PretendSkyblock(state);
        Plugin plugin = mock(Plugin.class);
        when(plugin.getLogger()).thenReturn(logger);
        profiles = new SkyblockProfiles(plugin, new SkyblockProfiles.Handler() {
            @Override
            public String waitReason(Player player) {
                return wait;
            }

            @Override
            public void leaving(Player player) {
                heard.add("leaving");
            }

            @Override
            public void entered(Player player, boolean join) {
                heard.add(join ? "joined" : "switched");
            }

            @Override
            public void oldDataWaits(Player player) {
                heard.add("old data waits");
            }
        });
        profiles.start(ProfileScope.builder(folder.resolve("RoyalAuctions").toFile(), logger).skyblock(skyblock), db.tx(), tx,
                task -> worker.submit("test", () -> {
                    task.run();
                    return null;
                }), main, "server", player -> player.equals(bob) ? "Bob" : "Ann");
        settle();
    }

    private void settle() throws Exception {
        for (int quiet = 0; quiet < 12; ) {
            skyblock.settle();
            worker.submit("wait", () -> null).get();
            quiet = main.drain() ? 0 : quiet + 1;
        }
    }

    private Outcome get(CompletableFuture<Outcome> answer) throws Exception {
        settle();
        return answer.getNow(null);
    }

    private void item(UUID player, UUID profile) throws Exception {
        complete(tx.reserveCapture(player, "Name", profile, ITEM, "worker").operation());
    }

    private Listing auction(UUID seller, UUID profile) throws Exception {
        var captured = tx.reserveCapture(seller, "Name", profile, ITEM, "worker").operation();
        complete(captured);
        long now = System.currentTimeMillis();
        Listing listing = new Listing(UUID.randomUUID(), seller, "Name", ITEM, "Item", "misc", null, ListingType.AUCTION, 100, now, now + 600_000,
                ListingStatus.ACTIVE, 0, null, null, 0, null, "money", null, 0, profile, null);
        complete(tx.reserveCreate(listing, captured.collection(), 0, -1, "worker").operation());
        return listing;
    }

    private void bid(Listing listing, UUID bidder, UUID profile, double amount) throws Exception {
        complete(tx.reserveBid(listing.id(), bidder, "Name", profile, amount, amount, 2, old -> 1, 0, "worker").operation());
    }

    private void complete(AuctionTransactions.Operation operation) throws Exception {
        assertTrue(tx.begin(operation.id(), "worker"));
        tx.acknowledge(operation.id(), true);
        tx.finish(operation.id());
    }

    private int items(UUID player, UUID profile) throws Exception {
        return db.countCollectionItems(player, profile);
    }

    @Test
    void withoutRoyalSkyblockEverythingIsPerPlayer() throws Exception {
        start(Skyblock.State.ABSENT);
        skyblock.serverStarted();
        skyblock.joinWithoutProfile(ann);
        settle();
        assertNull(profiles.wait(ann));
        assertNull(profiles.active(ann));
        assertNull(profiles.payable());
        assertTrue(profiles.payable(UUID.randomUUID(), null), "also someone who is offline");
        assertFalse(profiles.payable(ann, UUID.randomUUID()));
        for (Action action : Action.values()) {
            assertFalse(profiles.blocked(ann, action));
        }
        assertTrue(profiles.reaches(ann, null));
        assertEquals(Map.of(), profiles.names(ann).get());
    }

    @Test
    void theActiveProfileDecides() throws Exception {
        start(Skyblock.State.RUNNING);
        UUID apple = skyblock.create(ann, "normal"), iron = skyblock.create(ann, "ironman");
        skyblock.block("ironman", "auctions.collect");
        skyblock.startJoining(ann);
        settle();
        assertEquals("exchange.profile-loading", profiles.wait(ann));
        assertNull(profiles.active(ann));
        assertTrue(profiles.blocked(ann, Action.COLLECT));
        assertFalse(profiles.payable(ann, null));
        skyblock.join(ann, apple);
        settle();
        assertNull(profiles.wait(ann));
        assertEquals(apple, profiles.active(ann));
        assertEquals(Map.of(ann, apple), profiles.payable());
        assertTrue(profiles.payable(ann, apple));
        assertFalse(profiles.payable(ann, iron));
        assertFalse(profiles.payable(ann, null), "from before there were profiles, so not theirs yet");
        assertTrue(skyblock.switchTo(ann, iron));
        settle();
        assertEquals(Map.of(), profiles.payable());
        assertFalse(profiles.payable(ann, iron));
        assertFalse(profiles.payable(ann, apple));
        assertEquals(List.of("joined", "leaving", "switched"), heard);
    }

    @Test
    void anUnfinishedExchangeHoldsAnOrdinaryChangeOnly() throws Exception {
        start(Skyblock.State.RUNNING);
        UUID apple = skyblock.create(ann, "normal"), berry = skyblock.create(ann, "normal");
        skyblock.join(ann, apple);
        settle();
        wait = "finish first";
        assertFalse(skyblock.switchTo(ann, berry));
        assertEquals("finish first", skyblock.lastDenyMessage());
        assertEquals(apple, profiles.active(ann));
        skyblock.forceSwitch(ann, berry);
        settle();
        assertEquals(berry, profiles.active(ann));
        assertEquals(List.of("joined", "leaving", "switched"), heard);
    }

    @Test
    void whatIsOlderGoesToTheOldestProfileThatMayHaveIt() throws Exception {
        Listing listing = auction(ann, null);
        item(ann, null);
        UUID others = UUID.randomUUID();
        item(bob, others); // 2026.52.2 already stored profiles
        start(Skyblock.State.RUNNING);
        UUID iron = skyblock.create(ann, "ironman"), apple = skyblock.create(ann, "normal"), berry = skyblock.create(ann, "normal");
        skyblock.join(ann, berry);
        settle();
        assertEquals(1, items(ann, apple));
        assertEquals(0, items(ann, null) + items(ann, iron) + items(ann, berry));
        assertEquals(apple, db.getListing(listing.id()).orElseThrow().sellerProfile());
        assertEquals(1, items(bob, others));
    }

    @Test
    void withOnlyIronmanItWaits() throws Exception {
        item(ann, null);
        start(Skyblock.State.RUNNING);
        skyblock.join(ann, skyblock.create(ann, "ironman"));
        settle();
        assertEquals(1, items(ann, null));
        assertTrue(heard.contains("old data waits"));
        assertEquals(List.of(ann), profiles.scope().oldData(10).get());
    }

    @Test
    void aDeletedProfileTakesItsThingsAlongAndBiddersAreRefunded() throws Exception {
        start(Skyblock.State.RUNNING);
        UUID apple = skyblock.create(ann, "normal"), berry = skyblock.create(ann, "normal"), bobs = skyblock.create(bob, "normal");
        skyblock.join(ann, berry);
        Listing listing = auction(ann, apple), kept = auction(ann, berry);
        bid(listing, bob, bobs, 100);
        item(ann, apple);
        item(ann, berry);
        settle();
        skyblock.delete(apple);
        settle();
        assertEquals(ListingStatus.CANCELLED, db.getListing(listing.id()).orElseThrow().status());
        assertEquals(ListingStatus.ACTIVE, db.getListing(kept.id()).orElseThrow().status());
        assertEquals(0, items(ann, apple));
        assertEquals(1, items(ann, berry));
        var refund = tx.pending(10);
        assertEquals(1, refund.size());
        assertEquals(bob, refund.getFirst().player());
        assertEquals(bobs, refund.getFirst().profile());
        assertEquals(100, refund.getFirst().amount());
    }

    @Test
    void aPaidOutCoopMemberTakesTheirThingsAlong() throws Exception {
        start(Skyblock.State.RUNNING);
        UUID coop = skyblock.create(bob, "normal"), apple = skyblock.create(ann, "normal");
        skyblock.addMember(coop, ann);
        skyblock.join(ann, coop);
        settle();
        Listing listing = auction(ann, coop);
        item(ann, coop);
        item(bob, coop);
        skyblock.kick(coop, ann, apple);
        settle();
        skyblock.payOut(ann, coop);
        settle();
        assertEquals(1, items(ann, apple));
        assertEquals(1, items(bob, coop));
        assertEquals(apple, db.getListing(listing.id()).orElseThrow().sellerProfile());
    }

    @Test
    void aForfeitGoesToTheMemberWhoClaimsIt() throws Exception {
        start(Skyblock.State.RUNNING);
        UUID coop = skyblock.create(bob, "normal"), apple = skyblock.create(ann, "normal");
        skyblock.addMember(coop, ann);
        skyblock.join(bob, coop);
        skyblock.join(ann, apple);
        Listing listing = auction(ann, coop);
        item(ann, coop);
        skyblock.removeMember(coop, ann, true);
        settle();
        assertEquals(1, items(ann, coop));
        skyblock.claim(coop, ann, bob);
        settle();
        assertEquals(1, items(bob, coop));
        assertEquals(0, items(ann, coop) + items(ann, apple));
        assertEquals("Bob", db.getListing(listing.id()).orElseThrow().sellerName());
    }

    @Test
    void aForfeitNobodyClaimsIsGone() throws Exception {
        start(Skyblock.State.RUNNING);
        UUID coop = skyblock.create(bob, "normal"), apple = skyblock.create(ann, "normal");
        skyblock.addMember(coop, ann);
        skyblock.join(ann, apple);
        Listing listing = auction(ann, coop);
        item(ann, coop);
        skyblock.removeMember(coop, ann, true);
        settle();
        skyblock.expire(coop, ann);
        settle();
        assertEquals(0, items(ann, coop) + items(bob, coop) + items(ann, apple));
        assertEquals(ListingStatus.CANCELLED, db.getListing(listing.id()).orElseThrow().status());
    }

    @Test
    void profilesAreOnlyHandedBackAfterTheRemovalWasConfirmed() throws Exception {
        UUID apple = UUID.randomUUID();
        item(ann, apple); // stored by another server on this database
        start(Skyblock.State.ABSENT);
        skyblock.serverStarted();
        settle();
        assertTrue(profiles.scope().isPerPlayer());
        assertEquals(Outcome.NOT_NOW, get(profiles.scope().handBack(ann, apple)));
        assertEquals(1, items(ann, apple));
        assertTrue(profiles.scope().confirmRemoval("staff"));
        assertEquals(Outcome.MOVED, get(profiles.scope().handBack(ann, apple)));
        assertEquals(1, items(ann, null));
    }

    @Test
    void aStartWithoutRoyalSkyblockKeepsEverythingClosedUntilStaffAct() throws Exception {
        start(Skyblock.State.RUNNING);
        UUID apple = skyblock.create(ann, "normal");
        skyblock.join(ann, apple);
        item(ann, apple);
        settle();
        start(Skyblock.State.ABSENT);
        skyblock.serverStarted();
        skyblock.joinWithoutProfile(ann);
        settle();
        assertEquals("exchange.profile-closed", profiles.wait(ann));
        assertTrue(profiles.blocked(ann, Action.COLLECT));
        assertFalse(profiles.payable(ann, null));
        assertFalse(profiles.payable(ann, apple));
        assertEquals(Outcome.NOT_NOW, get(profiles.scope().handBack(ann, apple)));
        assertTrue(profiles.scope().confirmRemoval("staff"));
        start(Skyblock.State.ABSENT);
        skyblock.serverStarted();
        skyblock.joinWithoutProfile(ann);
        settle();
        assertNull(profiles.wait(ann));
        assertEquals(0, items(ann, null), "what is on a profile isn't handed out by itself");
        assertEquals(Outcome.MOVED, get(profiles.scope().handBack(ann, apple)));
        assertEquals(1, items(ann, null));
    }
}
