package com.mystipixel.royalauctions.service;

import com.mystipixel.royalauctions.category.CategoryManager;
import com.mystipixel.royalauctions.config.PluginConfig;
import com.mystipixel.royalauctions.currency.Currencies;
import com.mystipixel.royalauctions.data.*;
import com.mystipixel.royalauctions.hooks.EconGuardHook;
import com.mystipixel.royalauctions.hooks.VaultHook;
import com.mystipixel.royalauctions.message.MessageManager;
import com.mystipixel.royalauctions.tier.TierManager;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import java.nio.file.Path;
import java.util.*;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

// A Player held across the database hop belongs to a session that may have ended: the same account
// can be back online as a new Player object, and isOnline() is still true on the old one.
class RelogTest {
    @TempDir Path folder;
    JavaPlugin plugin; AuctionDatabase db; VaultHook vault; PluginConfig config;
    AuctionService service; MockedStatic<Bukkit> bukkit; MockedStatic<ItemSerialization> serialization;
    final UUID id = UUID.randomUUID(), sellerId = UUID.randomUUID();
    final byte[] bytes = {1, 2, 3};
    Player held, rejoined, seller; ItemStack item;
    final org.bukkit.plugin.PluginManager manager = mock(org.bukkit.plugin.PluginManager.class);

    @BeforeEach void setup() throws Exception {
        plugin = mock(JavaPlugin.class); vault = mock(VaultHook.class); config = mock(PluginConfig.class);
        EconGuardHook guard = mock(EconGuardHook.class); when(guard.allow(any())).thenReturn(true);
        when(plugin.getDataFolder()).thenReturn(folder.toFile()); when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));
        when(plugin.isEnabled()).thenReturn(true);
        when(vault.withdraw(any(), anyDouble())).thenReturn(true);
        when(config.bidMinIncrement()).thenReturn(10d);
        item = mock(ItemStack.class); when(item.getAmount()).thenReturn(1); when(item.getMaxStackSize()).thenReturn(64);
        when(item.clone()).thenReturn(item); when(item.getType()).thenReturn(org.bukkit.Material.STONE);
        held = player(id); rejoined = player(id); seller = player(sellerId);
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(Bukkit::getPluginManager).thenReturn(manager);
        bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(held);
        bukkit.when(() -> Bukkit.getOfflinePlayer(id)).thenReturn(held);
        bukkit.when(() -> Bukkit.getPlayer(sellerId)).thenReturn(seller);
        BukkitScheduler scheduler = mock(BukkitScheduler.class); bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
        when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(i -> { ((Runnable) i.getArgument(1)).run(); return mock(BukkitTask.class); });
        // ItemStack byte serialization needs a running server; the Base64 helpers stay real
        serialization = mockStatic(ItemSerialization.class, call -> switch (call.getMethod().getName()) {
            case "serialize" -> bytes;
            case "deserialize" -> item;
            default -> call.callRealMethod();
        });
        db = new AuctionDatabase(folder.toFile(), new YamlConfiguration(), Logger.getLogger("test")); db.init();
        Currencies currencies = new Currencies(vault, config, mock(MessageManager.class), Logger.getLogger("test")); currencies.refresh(List.of());
        service = new AuctionService(plugin, db, vault, currencies, config, mock(CategoryManager.class), mock(TierManager.class),
                mock(MessageManager.class), guard, new Workers(plugin, Runnable::run));
    }
    @AfterEach void close() { db.close(); serialization.close(); bukkit.close(); }

    Player player(UUID uuid) {
        Player p = mock(Player.class); when(p.getUniqueId()).thenReturn(uuid); when(p.getName()).thenReturn("name");
        when(p.isOnline()).thenReturn(true);
        PlayerInventory inventory = mock(PlayerInventory.class);
        when(inventory.getMaxStackSize()).thenReturn(64);
        when(inventory.getStorageContents()).thenReturn(new ItemStack[36]);
        when(inventory.addItem(any(ItemStack[].class))).thenReturn(new HashMap<>());
        when(p.getInventory()).thenReturn(inventory);
        return p;
    }
    // the account's live Player is now the new session's; Bukkit.getOfflinePlayer answers with it too
    void relog() { bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(rejoined); bukkit.when(() -> Bukkit.getOfflinePlayer(id)).thenReturn(rejoined); }
    void complete(AuctionTransactions.Operation o) throws Exception {
        assertTrue(db.transactions().begin(o.id(), "fixture")); db.transactions().acknowledge(o.id(), true); db.transactions().finish(o.id());
    }
    UUID stored(UUID owner) throws Exception {
        var captured = db.transactions().reserveCapture(owner, "name", bytes, "fixture").operation();
        complete(captured);
        return captured.collection();
    }
    Listing listed(ListingType type) throws Exception {
        UUID collection = stored(sellerId);
        var l = new Listing(UUID.randomUUID(), sellerId, "seller", bytes, "test item", "misc", null, type, 50,
                System.currentTimeMillis(), System.currentTimeMillis() + 60_000, ListingStatus.ACTIVE, 0, null, null, 0);
        complete(db.transactions().reserveCreate(l, collection, 0, -1, "fixture").operation());
        return l;
    }

    @Test void captureTakesTheItemFromTheCurrentPlayer() throws Exception {
        when(held.getInventory().getItem(4)).thenReturn(item);
        List<UUID> done = new ArrayList<>();
        service.capture(held, 4, item, done::add);
        assertNotNull(done.get(0));
        verify(held.getInventory()).setItem(4, null);
        assertEquals(1, db.collectionItems(id, null).size());
    }

    @Test void captureAfterRelogLeavesTheItemAndStoresNothing() throws Exception {
        when(held.getInventory().getItem(4)).thenReturn(item);
        relog();
        List<UUID> done = new ArrayList<>();
        service.capture(held, 4, item, done::add);
        assertEquals(Collections.singletonList(null), done);
        verify(held.getInventory(), never()).setItem(anyInt(), any());
        verify(held, never()).saveData();
        assertTrue(db.collectionItems(id, null).isEmpty(), "the rejoined player still has the item, so a stored copy would be a duplicate");
    }

    @Test void claimGivesTheItemToTheCurrentPlayer() throws Exception {
        UUID collection = stored(id);
        List<String> done = new ArrayList<>();
        service.claimById(held, collection, () -> done.add("reopen"));
        verify(held.getInventory()).addItem(item);
        assertTrue(db.collectionItems(id, null).isEmpty());
        assertEquals(List.of("reopen"), done);
    }

    @Test void claimAfterRelogKeepsTheItemInTheCollection() throws Exception {
        UUID collection = stored(id);
        relog();
        List<String> done = new ArrayList<>();
        service.claimById(held, collection, () -> done.add("reopen"));
        verify(held.getInventory(), never()).addItem(any(ItemStack[].class));
        verify(rejoined.getInventory(), never()).addItem(any(ItemStack[].class));
        assertEquals(1, db.collectionItems(id, null).size());
        assertTrue(done.isEmpty(), "no menu is reopened for the old session");
        assertTrue(db.transactions().pending(50).isEmpty(), "the declined claim is closed cleanly, not held for recovery");
    }

    @Test void instantDeliveryAfterRelogLeavesThePurchaseInTheCollection() throws Exception {
        when(config.instantDeliver()).thenReturn(true);
        Listing listing = listed(ListingType.BIN);
        relog();
        List<String> done = new ArrayList<>();
        service.purchase(held, listing, () -> done.add("reopen"));
        verify(vault).withdraw(rejoined, 50);
        verify(held.getInventory(), never()).addItem(any(ItemStack[].class));
        assertEquals(1, db.collectionItems(id, null).size());
        assertTrue(done.isEmpty());
    }

    @Test void bidAfterRelogStillChargesTheAccountButReopensNothing() throws Exception {
        Listing listing = listed(ListingType.AUCTION);
        relog();
        List<String> done = new ArrayList<>();
        service.placeBid(held, listing, 60, () -> done.add("reopen"));
        verify(vault).withdraw(rejoined, 60);
        assertEquals(id, db.getListing(listing.id()).orElseThrow().topBidderId());
        assertTrue(done.isEmpty());
    }

    @Test void cancelAfterRelogReopensNothing() throws Exception {
        Player sellerRejoined = player(sellerId);
        bukkit.when(() -> Bukkit.getPlayer(sellerId)).thenReturn(sellerRejoined);
        List<String> done = new ArrayList<>();
        service.cancelListing(seller, listed(ListingType.BIN), () -> done.add("reopen"));
        assertTrue(done.isEmpty());
        assertEquals(1, db.collectionItems(sellerId, null).size());
    }

    @Test void aCapturedItemOnlyCountsOnceTheInventoryIsSaved() throws Exception {
        var save = new java.util.concurrent.CompletableFuture<Boolean>();
        service.saver(player -> save);
        when(held.getInventory().getItem(4)).thenReturn(item);
        List<UUID> done = new ArrayList<>();
        service.capture(held, 4, item, done::add);
        assertTrue(done.isEmpty());
        assertTrue(service.busy(id), "a profile change waits for it");
        assertEquals(AuctionTransactions.State.APPLYING, db.transactions().pending(50).getFirst().state());
        save.complete(true);
        assertNotNull(done.getFirst());
        assertFalse(service.busy(id));
    }

    @Test void shutdownDoesNotWaitForASaveConfirmedOnTheMainThread() throws Exception {
        service.saver(player -> new java.util.concurrent.CompletableFuture<>());
        UUID collection = stored(id);
        service.claimById(held, collection, () -> {});
        assertEquals(1, db.transactions().pending(50).size());
        service.finishSaves();
        assertTrue(db.transactions().pending(50).isEmpty());
        assertTrue(db.collectionItems(id, null).isEmpty());
    }

    // an Ironman profile, which may do nothing here
    void refuseAll() {
        doAnswer(i -> { ((org.bukkit.event.Cancellable) i.getArgument(0)).setCancelled(true); return null; })
                .when(manager).callEvent(any(com.mystipixel.royalauctions.api.AuctionPreActionEvent.class));
    }

    @Test void aRefusedActionMovesNothing() throws Exception {
        UUID collection = stored(id);
        Listing bin = listed(ListingType.BIN), auction = listed(ListingType.AUCTION);
        refuseAll();
        List<String> done = new ArrayList<>();
        service.purchase(held, bin, () -> done.add("buy"));
        service.placeBid(held, auction, 60, () -> done.add("bid"));
        service.claimById(held, collection, () -> done.add("claim"));
        service.claimEarnings(held, () -> done.add("earnings"));
        assertEquals(List.of("buy", "bid", "claim", "earnings"), done);
        verify(vault, never()).withdraw(any(), anyDouble());
        assertEquals(1, db.collectionItems(id, null).size());
        assertFalse(service.busy(id));
    }

    private void sql(String sql) throws Exception {
        try (var c = java.sql.DriverManager.getConnection("jdbc:sqlite:" + folder.resolve("auctions.db")); var s = c.createStatement()) { s.executeUpdate(sql); }
    }

    @Test void moneyWaitsUntilTheSellerIsOnAProfileThatMayHaveIt() throws Exception {
        when(vault.deposit(any(), anyDouble())).thenReturn(true);
        UUID profile = UUID.randomUUID();
        service.purchase(held, listed(ListingType.BIN), () -> {});
        sql("UPDATE ra_operations SET profile_id='" + profile + "',updated_at=0 WHERE state='READY'");
        service.recover(null);
        service.recover(Map.of());
        service.recover(Map.of(id, profile));
        service.recover(Map.of(sellerId, UUID.randomUUID()));
        verify(vault, never()).deposit(any(), anyDouble());
        // they changed profile between the check and the payment
        Profiles blocked = mock(Profiles.class);
        service.profiles(blocked);
        service.recover(Map.of(sellerId, profile));
        verify(vault, never()).deposit(any(), anyDouble());
        when(blocked.payable(sellerId, profile)).thenReturn(true);
        sql("UPDATE ra_operations SET updated_at=0 WHERE state='READY'");
        service.recover(Map.of(sellerId, profile));
        verify(vault).deposit(any(), eq(50.0));
    }

    @Test void aProfileThatMayNotCollectKeepsADeliveryInTheCollection() throws Exception {
        UUID collection = stored(id);
        Profiles blocked = mock(Profiles.class);
        when(blocked.blocked(id, com.mystipixel.royalauctions.api.AuctionPreActionEvent.Action.COLLECT)).thenReturn(true);
        service.profiles(blocked);
        service.deliver(held, collection, () -> {});
        verify(held.getInventory(), never()).addItem(any(ItemStack[].class));
        assertEquals(1, db.collectionItems(id, null).size());
    }

    @Test void collectAllTakesWhatFitsAndKeepsTheRest() throws Exception {
        for (int i = 0; i < 3; i++) stored(id);
        ItemStack[] slots = new ItemStack[2];
        when(held.getInventory().getStorageContents()).thenReturn(slots);
        when(held.getInventory().addItem(any(ItemStack[].class))).thenAnswer(i -> {
            slots[slots[0] == null ? 0 : 1] = item; return new HashMap<>();
        });
        List<String> done = new ArrayList<>();
        service.claimAll(held, () -> done.add("reopen"));
        assertEquals(1, db.collectionItems(id, null).size());
        assertEquals(List.of("reopen"), done);
        assertFalse(service.busy(id));
    }

    @Test void aClaimWhoseSaveFailedIsTakenBack() throws Exception {
        service.saver(player -> java.util.concurrent.CompletableFuture.completedFuture(false));
        UUID collection = stored(id);
        when(held.getInventory().containsAtLeast(any(), anyInt())).thenReturn(true);
        when(held.getInventory().removeItem(any(ItemStack[].class))).thenReturn(new HashMap<>());
        service.claimById(held, collection, () -> {});
        verify(held.getInventory()).removeItem(item);
        assertEquals(1, db.collectionItems(id, null).size());
        assertTrue(db.transactions().pending(50).isEmpty());
        assertFalse(service.busy(id));
    }
    @Test void aClaimThatCannotBeTakenBackIsHeld() throws Exception {
        service.saver(player -> java.util.concurrent.CompletableFuture.completedFuture(false));
        service.claimById(held, stored(id), () -> {});
        assertEquals(AuctionTransactions.State.APPLYING, db.transactions().pending(50).getFirst().state());
        assertFalse(service.busy(id));
    }
    @Test void aCaptureWhoseSaveFailedGivesTheItemBack() throws Exception {
        service.saver(player -> java.util.concurrent.CompletableFuture.completedFuture(false));
        when(held.getInventory().getItem(4)).thenReturn(item, (ItemStack) null);
        List<UUID> done = new ArrayList<>();
        service.capture(held, 4, item, done::add);
        verify(held.getInventory()).setItem(4, item);
        assertEquals(Collections.singletonList(null), done);
        assertTrue(db.collectionItems(id, null).isEmpty());
        assertTrue(db.transactions().pending(50).isEmpty());
    }
    // The save fails once the player was moved to another profile: that inventory isn't touched, staff decide.
    private UUID onAnotherProfileWhenTheSaveFails() {
        UUID apple = UUID.randomUUID(), berry = UUID.randomUUID(); UUID[] active = {apple};
        Profiles profiles = mock(Profiles.class); service.profiles(profiles);
        when(profiles.active(id)).thenAnswer(i -> active[0]);
        service.saver(player -> { active[0] = berry; return java.util.concurrent.CompletableFuture.completedFuture(false); });
        return apple;
    }
    @Test void aFailedSaveNeverTakesAClaimBackFromAnotherProfile() throws Exception {
        UUID profile = onAnotherProfileWhenTheSaveFails(), item = stored(id);
        sql("UPDATE ra_collection SET profile_id='" + profile + "'");
        service.claimById(held, item, () -> {});
        verify(held.getInventory(), never()).removeItem(any(ItemStack[].class));
        assertEquals(AuctionTransactions.State.APPLYING, db.transactions().pending(50).getFirst().state());
    }
    @Test void aFailedSaveNeverGivesACaptureBackToAnotherProfile() throws Exception {
        onAnotherProfileWhenTheSaveFails();
        when(held.getInventory().getItem(4)).thenReturn(item, (ItemStack) null);
        service.capture(held, 4, item, collection -> {});
        verify(held.getInventory(), never()).setItem(4, item);
        assertEquals(AuctionTransactions.State.APPLYING, db.transactions().pending(50).getFirst().state());
    }
    @Test void movedMoneyAsksForAProfileSave() throws Exception {
        List<UUID> saves = new ArrayList<>(); service.balanceSaver(saves::add);
        when(vault.deposit(any(), anyDouble())).thenReturn(true);
        service.purchase(held, listed(ListingType.BIN), () -> {});
        service.recover();
        assertEquals(List.of(id, sellerId), saves);
    }
    @Test void aProfileThatMayNotBuyIsNeverCharged() throws Exception {
        Profiles blocked = mock(Profiles.class); service.profiles(blocked);
        // allowed when asked, changed by force before the charge
        when(blocked.blocked(id, com.mystipixel.royalauctions.api.AuctionPreActionEvent.Action.BUY)).thenReturn(false, true);
        service.purchase(held, listed(ListingType.BIN), () -> {});
        verify(vault, never()).withdraw(any(), anyDouble());
        assertFalse(service.busy(id));
    }
    @Test void anErrorInAnEconomyPluginDoesNotBlockProfileChanges() throws Exception {
        when(vault.withdraw(any(), anyDouble())).thenThrow(new NoSuchMethodError("gone"));
        service.purchase(held, listed(ListingType.BIN), () -> {});
        assertFalse(service.busy(id));
        assertEquals(AuctionTransactions.State.APPLYING, db.transactions().pending(50).getFirst().state());
    }
    @Test void collectAllWithoutRoomWritesNothing() throws Exception {
        stored(id);
        when(held.getInventory().getStorageContents()).thenReturn(new ItemStack[0]);
        List<String> done = new ArrayList<>();
        service.claimAll(held, () -> done.add("a")); service.claimAll(held, () -> done.add("b"));
        assertEquals(List.of("a", "b"), done);
        verify(held.getInventory(), never()).addItem(any(ItemStack[].class));
    }

    // a stack whose copies have an amount of their own, as real ones do
    ItemStack stack(int amount) {
        ItemStack stack = mock(ItemStack.class);
        int[] now = {amount};
        when(stack.getAmount()).thenAnswer(i -> now[0]);
        when(stack.getMaxStackSize()).thenReturn(64);
        doAnswer(i -> now[0] = i.getArgument(0)).when(stack).setAmount(anyInt());
        when(stack.clone()).thenAnswer(i -> stack(now[0]));
        return stack;
    }
    @Test void takingAClaimBackRemovesTheWholeStack() throws Exception {
        service.saver(player -> java.util.concurrent.CompletableFuture.completedFuture(false));
        UUID collection = stored(id);
        item = stack(64);
        // Bukkit lowers the amount of the stack it is given when part of it tops up another stack
        when(held.getInventory().addItem(any(ItemStack[].class))).thenAnswer(i -> {
            ((ItemStack) i.getArgument(0)).setAmount(1); return new HashMap<>();
        });
        when(held.getInventory().containsAtLeast(any(), anyInt())).thenReturn(true);
        List<Integer> removed = new ArrayList<>();
        when(held.getInventory().removeItem(any(ItemStack[].class))).thenAnswer(i -> {
            removed.add(((ItemStack) i.getArgument(0)).getAmount()); return new HashMap<>();
        });
        service.claimById(held, collection, () -> {});
        assertEquals(List.of(64), removed);
        assertEquals(1, db.collectionItems(id, null).size());
    }
}
