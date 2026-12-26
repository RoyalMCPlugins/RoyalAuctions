package com.mystipixel.royalauctions.service;

import com.mystipixel.royalauctions.api.AuctionCurrency;
import com.mystipixel.royalauctions.api.AuctionSoldEvent;
import com.mystipixel.royalauctions.category.CategoryManager;
import com.mystipixel.royalauctions.config.PluginConfig;
import com.mystipixel.royalauctions.currency.Currencies;
import com.mystipixel.royalauctions.data.*;
import com.mystipixel.royalauctions.hooks.EconGuardHook;
import com.mystipixel.royalauctions.hooks.VaultHook;
import com.mystipixel.royalauctions.message.MessageManager;
import com.mystipixel.royalauctions.tier.TierManager;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

// Listings priced in a registered currency other than Vault money, against real SQLite.
class CurrencyExchangeTest {
    @TempDir Path folder;
    JavaPlugin plugin; AuctionDatabase db; VaultHook vault; EconGuardHook guard; PluginConfig config;
    MessageManager messages; Currencies currencies; CategoryManager categories; AuctionService service; MockedStatic<Bukkit> bukkit;
    Player buyer, seller; PluginManager pluginManager;
    final UUID buyerId = UUID.randomUUID(), sellerId = UUID.randomUUID();
    final byte[] bytes = {1, 2, 3};
    final Tokens tokens = new Tokens();

    // Whole tokens. Answers with the next queued future, or at once with true. Like a real provider, a
    // repeat of an operation it applied answers true without moving anything; a refused one may be retried.
    static final class Tokens implements AuctionCurrency {
        final List<String> calls = new ArrayList<>();
        final List<String> attempts = new ArrayList<>();
        final Set<UUID> applied = new HashSet<>();
        final Deque<CompletableFuture<Boolean>> answers = new ArrayDeque<>();
        @Override public String id() { return "tokens"; }
        @Override public String format(double amount) { return (long) amount + " tokens"; }
        @Override public int scale() { return 0; }
        @Override public CompletableFuture<Boolean> withdraw(UUID player, double amount, UUID operation) { return call("withdraw", player, amount, operation); }
        @Override public CompletableFuture<Boolean> deposit(UUID player, double amount, UUID operation) { return call("deposit", player, amount, operation); }
        private CompletableFuture<Boolean> call(String what, UUID player, double amount, UUID operation) {
            attempts.add(what + " " + operation);
            if (applied.contains(operation)) return CompletableFuture.completedFuture(true);
            var answer = answers.isEmpty() ? CompletableFuture.completedFuture(true) : answers.poll();
            return answer.thenApply(moved -> {
                if (moved) { applied.add(operation); calls.add(what + " " + player + " " + amount); }
                return moved;
            });
        }
    }

    @BeforeEach void setup() throws Exception {
        plugin = mock(JavaPlugin.class); vault = mock(VaultHook.class); guard = mock(EconGuardHook.class);
        config = mock(PluginConfig.class); messages = mock(MessageManager.class);
        when(plugin.getDataFolder()).thenReturn(folder.toFile()); when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));
        when(plugin.isEnabled()).thenReturn(true);
        when(config.bidMinIncrement()).thenReturn(10d);
        when(config.enabledCurrencies()).thenReturn(List.of("money", "tokens"));
        when(vault.fractionalDigits()).thenReturn(2);
        when(vault.withdraw(any(), anyDouble())).thenReturn(true); when(vault.deposit(any(), anyDouble())).thenReturn(true);
        when(guard.allow(any())).thenReturn(true);
        when(messages.text("gui.amount-separator")).thenReturn(", ");
        buyer = player(buyerId, "buyer"); seller = player(sellerId, "seller");
        bukkit = mockStatic(Bukkit.class);
        pluginManager = mock(PluginManager.class); bukkit.when(Bukkit::getPluginManager).thenReturn(pluginManager);
        bukkit.when(() -> Bukkit.getOfflinePlayer(buyerId)).thenReturn(buyer);
        bukkit.when(() -> Bukkit.getOfflinePlayer(sellerId)).thenReturn(seller);
        bukkit.when(() -> Bukkit.getPlayer(buyerId)).thenReturn(buyer);
        bukkit.when(() -> Bukkit.getPlayer(sellerId)).thenReturn(seller);
        BukkitScheduler scheduler = mock(BukkitScheduler.class); bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
        when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(i -> { ((Runnable) i.getArgument(1)).run(); return mock(BukkitTask.class); });
        db = new AuctionDatabase(folder.toFile(), new YamlConfiguration(), Logger.getLogger("test")); db.init();
        currencies = new Currencies(vault, config, messages, Logger.getLogger("test")); currencies.refresh(List.of(tokens));
        categories = mock(CategoryManager.class); when(categories.categorize(any())).thenReturn("misc");
        service = new AuctionService(plugin, db, vault, currencies, config, categories, mock(TierManager.class),
                messages, guard, new Workers(plugin, Runnable::run));
    }
    @AfterEach void close() { db.close(); bukkit.close(); }

    Player player(UUID id, String name) {
        Player p = mock(Player.class); when(p.getUniqueId()).thenReturn(id); when(p.getName()).thenReturn(name);
        when(p.isOnline()).thenReturn(true); when(p.hasPermission(anyString())).thenReturn(true); return p;
    }
    void complete(AuctionTransactions.Operation o) throws Exception {
        assertTrue(db.transactions().begin(o.id(), "fixture")); db.transactions().acknowledge(o.id(), true); db.transactions().finish(o.id());
    }
    Listing seed(ListingType type, String currency, double price) throws Exception { return seed(type, currency, price, null); }
    Listing seed(ListingType type, String currency, double price, TaxTerms tax) throws Exception {
        var captured = db.transactions().reserveCapture(sellerId, "seller", bytes, "fixture").operation(); complete(captured);
        var l = new Listing(UUID.randomUUID(), sellerId, "seller", bytes, "test item", "misc", null, type, price,
                System.currentTimeMillis(), System.currentTimeMillis() + 60_000, ListingStatus.ACTIVE, 0, null, null, 0, null, currency);
        complete(db.transactions().reserveCreate(l, captured.collection(), 0, -1, "fixture", tax).operation()); return l;
    }
    void sql(String sql) throws Exception {
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + folder.resolve("auctions.db")); var s = c.createStatement()) { s.executeUpdate(sql); }
    }
    AuctionTransactions.Operation sale() throws Exception {
        return db.transactions().pending(50).stream().filter(o -> "SOLD".equals(o.note())).findFirst().orElseThrow();
    }
    void noMoney() { verify(vault, never()).withdraw(any(), anyDouble()); verify(vault, never()).deposit(any(), anyDouble()); }

    @Test void tokenListingIsChargedAndPaidInTokens() throws Exception {
        service.purchase(buyer, seed(ListingType.BIN, "tokens", 15), () -> {});
        var sale = sale();
        assertEquals("tokens", sale.currency()); assertEquals(15, sale.amount());
        sql("UPDATE ra_operations SET updated_at=0 WHERE state='READY'"); service.recover(); service.recover();
        assertEquals(List.of("withdraw " + buyerId + " 15.0", "deposit " + sellerId + " 15.0"), tokens.calls);
        assertTrue(db.transactions().pending(50).isEmpty());
        noMoney();
        verify(guard, never()).report(any(), any(), any(), anyDouble(), anyBoolean(), any(), any(), any(), any(), any());
    }

    List<AuctionSoldEvent> sales() {
        var captor = ArgumentCaptor.forClass(AuctionSoldEvent.class);
        verify(pluginManager, atLeast(0)).callEvent(captor.capture());
        return captor.getAllValues();
    }

    @Test void theTaxComesOffThePayoutAndIsReportedOnItsOwn() throws Exception {
        service.purchase(buyer, seed(ListingType.BIN, "money", 99.99, new TaxTerms(0.01, 0, 1, 2)), () -> {});
        verify(vault).withdraw(buyer, 99.99);
        assertEquals(98.99, sale().amount(), "1% of 99.99 rounds up to 1.00");
        assertEquals(1.0, sales().getFirst().tax()); assertEquals(99.99, sales().getFirst().price());
        sql("UPDATE ra_operations SET updated_at=0 WHERE state='READY'"); service.recover();
        verify(vault).deposit(seller, 98.99);
        verify(guard).saleIncome(eq(sellerId), eq("seller"), eq("sale"), eq(99.99), eq(buyerId), any(), any(), any(), any(), any());
        verify(guard).report(sellerId, "seller", "sale-tax", 1.0, false, null, null, "test item", null, null);
    }

    @Test void anAuctionIsTaxedOnItsWinningBid() throws Exception {
        Listing l = seed(ListingType.AUCTION, "tokens", 50, new TaxTerms(0.05, 0, 0.5, 0));
        service.placeBid(buyer, l, 200, () -> {});
        sql("UPDATE ra_listings SET expires_at=0"); service.sweepExpired();
        assertEquals(195, sale().amount());
        assertEquals(5.0, sales().getFirst().tax());
    }

    @Test void aTaxAsHighAsThePriceLeavesNoPayoutButIsStillReported() throws Exception {
        service.purchase(buyer, seed(ListingType.BIN, "money", 5, new TaxTerms(0, 20, 1, 2)), () -> {});
        assertTrue(db.transactions().pending(50).isEmpty());
        verify(guard).saleIncome(eq(sellerId), eq("seller"), eq("sale"), eq(5.0), eq(buyerId), any(), any(), any(), any(), any());
        verify(guard).report(sellerId, "seller", "sale-tax", 5.0, false, null, null, "test item", null, null);
    }

    @Test void taxTermsFollowTheConfigAndTheMayorWithinBounds() {
        assertNull(service.taxTerms(seller, "money"), "off by default");
        when(config.taxEnabled()).thenReturn(true); when(config.taxPercent()).thenReturn(0.02);
        when(config.taxMayorMin()).thenReturn(0.25); when(config.taxMayorMax()).thenReturn(1.0);
        assertEquals(new TaxTerms(0.02, 0, 1, 2), service.taxTerms(seller, "money"));
        service.taxModifier(id -> 0.5);
        assertEquals(1.0, service.saleTax(seller, "money", 100));
        service.taxModifier(id -> 0.01);
        assertEquals(0.25, service.taxTerms(seller, "money").multiplier());
    }

    @Test void aPurchaseIsAnnouncedOnceWithItsBuyerPriceAndCurrency() throws Exception {
        Listing l = seed(ListingType.BIN, "tokens", 15);
        service.purchase(buyer, l, () -> {});
        sql("UPDATE ra_operations SET updated_at=0 WHERE state='READY'"); service.recover(); service.recover();
        var sale = sales().getFirst();
        assertEquals(1, sales().size(), "the seller's payout is not another sale");
        assertEquals(List.of(l.id(), sellerId, "seller", buyerId, "buyer", 15.0, "tokens", "test item", false),
                List.of(sale.listingId(), sale.sellerId(), sale.sellerName(), sale.buyerId(), sale.buyerName(), sale.price(), sale.currency(), sale.itemName(), sale.auction()));
    }

    @Test void anAuctionIsAnnouncedWhenItEndsWithABidAndNotBefore() throws Exception {
        Listing won = seed(ListingType.AUCTION, "tokens", 50), unsold = seed(ListingType.AUCTION, "tokens", 50);
        service.placeBid(buyer, won, 60, () -> {});
        assertTrue(sales().isEmpty(), "a bid is not a sale");
        sql("UPDATE ra_listings SET expires_at=0"); service.sweepExpired(); service.sweepExpired();
        assertEquals(1, sales().size(), "an auction without a bid sold nothing");
        var sale = sales().getFirst();
        assertEquals(List.of(won.id(), buyerId, 60.0, true), List.of(sale.listingId(), sale.buyerId(), sale.price(), sale.auction()));
        assertEquals(ListingStatus.EXPIRED, db.getListing(unsold.id()).orElseThrow().status());
    }

    @Test void aPurchaseWhoseAcknowledgementWasInterruptedIsAnnouncedByRecovery() throws Exception {
        Listing l = seed(ListingType.BIN, "tokens", 15);
        var buy = db.transactions().reserveBuy(l.id(), buyerId, "buyer", 15, "fixture").operation();
        assertTrue(db.transactions().begin(buy.id(), "fixture")); db.transactions().acknowledge(buy.id(), true);
        sql("UPDATE ra_operations SET updated_at=0 WHERE id='" + buy.id() + "'");
        service.recover(); service.recover();
        assertEquals(List.of(l.id()), sales().stream().map(AuctionSoldEvent::listingId).toList());
    }

    @Test void aPurchaseResolvedAsAppliedFromTheConsoleIsAnnounced() throws Exception {
        Listing l = seed(ListingType.BIN, "tokens", 15);
        var buy = db.transactions().reserveBuy(l.id(), buyerId, "buyer", 15, "fixture").operation();
        assertTrue(db.transactions().begin(buy.id(), "fixture"));
        sql("UPDATE ra_operations SET updated_at=0 WHERE id='" + buy.id() + "'");
        var console = mock(org.bukkit.command.ConsoleCommandSender.class); when(console.getName()).thenReturn("CONSOLE");
        service.recoveryCommand(console, new String[] {"recovery", "resolve", buy.id().toString(), "applied", "confirm"});
        assertEquals(List.of(l.id()), sales().stream().map(AuctionSoldEvent::listingId).toList());
    }

    @Test void aNameOnlyTheDatabaseHasIsForLookingOnly() throws Exception {
        var console = mock(org.bukkit.command.ConsoleCommandSender.class);
        List<UUID> found = new ArrayList<>();
        Listing l = seed(ListingType.BIN, "tokens", 15);
        service.adminFind(console, l.sellerName().toUpperCase(java.util.Locale.ROOT), found::add);
        assertEquals(List.of(l.sellerId()), found);
        service.adminFind(console, l.sellerName(), null);
        verify(messages).send(console, "admin.name-from-database", "player", l.sellerName(), "ids", l.sellerId().toString());
        sql("INSERT INTO ra_bids(listing_id,bidder_id,bidder_name,amount,created_at) VALUES ('" + l.id() + "','"
                + UUID.randomUUID() + "','" + l.sellerName() + "',5,1)");
        service.adminFind(console, l.sellerName(), found::add);
        service.adminFind(console, "nobody", found::add);
        assertEquals(1, found.size());
        verify(messages).send(eq(console), eq("admin.name-from-database"), eq("player"), eq(l.sellerName()), eq("ids"), contains(", "));
        verify(messages).send(console, "general.unknown-player", "player", "nobody");
    }

    @Test void slowCurrencyHoldsTheExchangeUntilItAnswers() throws Exception {
        var answer = new CompletableFuture<Boolean>(); tokens.answers.add(answer);
        Listing l = seed(ListingType.BIN, "tokens", 15);
        List<String> done = new ArrayList<>();
        service.purchase(buyer, l, () -> done.add("reopen"));
        assertEquals(AuctionTransactions.State.APPLYING, db.transactions().pending(50).getFirst().state());
        assertEquals(ListingStatus.ACTIVE, db.getListing(l.id()).orElseThrow().status()); assertTrue(done.isEmpty());
        answer.complete(true);
        assertEquals(ListingStatus.SOLD, db.getListing(l.id()).orElseThrow().status());
        assertEquals(1, db.collectionItems(buyerId, null).size()); assertEquals(List.of("reopen"), done);
    }

    @Test void currencyRefusingTheDebitDeclinesTheBid() throws Exception {
        tokens.answers.add(CompletableFuture.completedFuture(false));
        Listing l = seed(ListingType.AUCTION, "tokens", 50);
        service.placeBid(buyer, l, 50, () -> {});
        verify(messages).send(buyer, "exchange.declined", new String[0]);
        assertFalse(db.getListing(l.id()).orElseThrow().hasBids()); assertTrue(db.transactions().pending(50).isEmpty());
    }

    @Test void refusedDepositIsRetriedWithTheSameOperationAndCreditedOnce() throws Exception {
        service.purchase(buyer, seed(ListingType.BIN, "tokens", 15), () -> {});
        var sale = sale();
        tokens.answers.add(CompletableFuture.completedFuture(false));
        sql("UPDATE ra_operations SET updated_at=0 WHERE state='READY'"); service.recover();
        assertEquals(AuctionTransactions.State.READY, db.transactions().get(sale.id()).state(), "a refused deposit waits");
        sql("UPDATE ra_operations SET updated_at=0 WHERE state='READY'"); service.recover();
        assertEquals(AuctionTransactions.State.DONE, db.transactions().get(sale.id()).state());
        assertEquals(List.of("deposit " + sale.id(), "deposit " + sale.id()),
                tokens.attempts.stream().filter(a -> a.startsWith("deposit")).toList());
        assertEquals(List.of("withdraw " + buyerId + " 15.0", "deposit " + sellerId + " 15.0"), tokens.calls);
    }

    @Test void unregisteredCurrencyRefusesExchangesAndKeepsPayoutsOwedUntilItReturns() throws Exception {
        Listing bin = seed(ListingType.BIN, "tokens", 15), auction = seed(ListingType.AUCTION, "tokens", 50);
        service.purchase(buyer, bin, () -> {});
        currencies.refresh(List.of());
        List<String> done = new ArrayList<>();
        service.purchase(buyer, seed(ListingType.BIN, "tokens", 20), () -> done.add("buy"));
        service.placeBid(buyer, auction, 50, () -> done.add("bid"));
        assertEquals(List.of("buy", "bid"), done);
        verify(messages, times(2)).send(buyer, "exchange.currency-unavailable", new String[0]);
        assertEquals(1, db.transactions().pending(50).size(), "only the owed payout, no new reservation");

        sql("UPDATE ra_operations SET updated_at=0 WHERE state='READY'"); service.recover();
        assertEquals(AuctionTransactions.State.READY, sale().state());
        assertEquals(List.of("withdraw " + buyerId + " 15.0"), tokens.calls, "no deposit while tokens is gone");
        noMoney();

        currencies.refresh(List.of(tokens));
        sql("UPDATE ra_operations SET updated_at=0 WHERE state='READY'"); service.recover();
        assertEquals(List.of("withdraw " + buyerId + " 15.0", "deposit " + sellerId + " 15.0"), tokens.calls);
        assertTrue(db.transactions().pending(50).isEmpty());
    }

    // A purchase paid in tokens whose settlement was interrupted, then tokens left, behind a full batch of rows that keep failing.
    @Test void rowsThatKeepFailingDoNotStarveRecovery() throws Exception {
        Listing l = seed(ListingType.BIN, "tokens", 15);
        var buy = db.transactions().reserveBuy(l.id(), buyerId, "buyer", 15, "fixture").operation();
        assertTrue(db.transactions().begin(buy.id(), "fixture")); db.transactions().acknowledge(buy.id(), true);
        sql("UPDATE ra_operations SET updated_at=1000 WHERE id='" + buy.id() + "'");
        for (int i = 0; i < 50; i++)
            sql("INSERT INTO ra_operations(id,kind,state,listing_id,player_id,amount,expiry,created_at,updated_at,note,currency) "
                    + "VALUES ('" + UUID.randomUUID() + "','BID','APPLIED','" + UUID.randomUUID() + "','" + buyerId + "',5,0,0," + i + ",'','tokens')");
        currencies.refresh(List.of());

        service.recover();
        assertEquals(ListingStatus.ACTIVE, db.getListing(l.id()).orElseThrow().status(), "the first batch is all broken rows");
        service.recover();
        assertEquals(ListingStatus.SOLD, db.getListing(l.id()).orElseThrow().status());
        var sale = db.transactions().pending(100).stream().filter(o -> "SOLD".equals(o.note())).findFirst().orElseThrow();
        assertEquals(15, sale.amount());
        assertEquals(50, db.transactions().pending(100).stream().filter(o -> o.state() == AuctionTransactions.State.APPLIED).count(),
                "the broken rows are set aside, never changed");
        assertTrue(tokens.calls.isEmpty(), "settling never calls the currency");
    }

    @Test void earningsAreTotalledAndPaidPerCurrency() throws Exception {
        when(config.manualEarnings()).thenReturn(true);
        service.purchase(buyer, seed(ListingType.BIN, "money", 50), () -> {});
        service.purchase(buyer, seed(ListingType.BIN, "tokens", 15), () -> {});
        service.purchase(buyer, seed(ListingType.BIN, "tokens", 30), () -> {});
        List<Map<String, Double>> loaded = new ArrayList<>();
        service.loadEarnings(sellerId, loaded::add);
        assertEquals(Map.of("money", 50.0, "tokens", 45.0), loaded.getFirst());
        assertEquals("$50.00, 45 tokens", currenciesFormatted(loaded.getFirst()));

        service.claimEarnings(seller, () -> {});
        verify(vault).deposit(seller, 50);
        assertEquals(List.of("deposit " + sellerId + " 15.0", "deposit " + sellerId + " 30.0"),
                tokens.calls.stream().filter(c -> c.startsWith("deposit")).toList());
        verify(messages).send(eq(seller), eq("collection.earnings-claimed"), any(net.kyori.adventure.text.Component.class), eq("amount"), eq("15 tokens"));
        assertTrue(db.transactions().unclaimedEarnings(sellerId, null).isEmpty());
    }

    String currenciesFormatted(Map<String, Double> totals) {
        when(vault.format(anyDouble())).thenAnswer(i -> String.format(Locale.ROOT, "$%.2f", (double) i.getArgument(0)));
        return service.formatTotals(totals);
    }

    @Test void amountsFinerThanTheCurrencyAreRefused() throws Exception {
        Listing auction = seed(ListingType.AUCTION, "tokens", 50);
        service.placeBid(buyer, auction, 60.5, () -> {});
        verify(messages).send(buyer, "general.whole-number", new String[0]);
        ItemStack item = mock(ItemStack.class); when(item.getType()).thenReturn(Material.STONE);
        List<Boolean> listed = new ArrayList<>();
        service.createListing(seller, UUID.randomUUID(), item, 10.5, ListingType.BIN, 60_000, "tokens", listed::add);
        assertEquals(List.of(false), listed);
        verify(messages).send(seller, "general.whole-number", new String[0]);
        assertTrue(tokens.calls.isEmpty()); assertTrue(db.transactions().pending(50).isEmpty());
    }

    // the menu and /ah sell refuse it before capture; this covers one captured before the check existed
    @Test void anUntradeableItemIsNotListed() throws Exception {
        ItemStack item = mock(ItemStack.class); when(item.getType()).thenReturn(Material.STONE);
        when(config.isUntradeable(item)).thenReturn(true);
        List<Boolean> listed = new ArrayList<>();
        service.createListing(seller, UUID.randomUUID(), item, 10, ListingType.BIN, 60_000, "tokens", listed::add);
        assertEquals(List.of(false), listed);
        verify(messages).send(seller, "sell.untradeable", new String[0]);
        assertTrue(tokens.calls.isEmpty());
    }

    @Test void bidIncrementsAreRoundedUpToTheCurrency() {
        when(config.bidIncrementPercent()).thenReturn(0.05);
        assertEquals(62, service.bidIncrement("tokens", 1234));
        assertEquals(61.71, service.bidIncrement("money", 1234.1));
        assertEquals(10, service.bidIncrement("tokens", 100), "the flat increment when it is larger");
    }

    // 100 * 0.07 is 7.000000000000001 in double, which rounded up to whole tokens became 8.
    @Test void percentagesOfRoundAmountsAreNotRoundedUpAnExtraUnit() throws Exception {
        when(config.bidIncrementPercent()).thenReturn(0.07);
        when(config.bidMinIncrement()).thenReturn(1d);
        assertEquals(7, service.bidIncrement("money", 100), "money keeps 7.00, not 7.01");
        Listing auction = seed(ListingType.AUCTION, "tokens", 100);
        service.placeBid(buyer, auction, 100, () -> {});
        assertEquals(107, service.minimumBid(db.getListing(auction.id()).orElseThrow()));
        Player rival = player(UUID.randomUUID(), "rival");
        service.placeBid(rival, db.getListing(auction.id()).orElseThrow(), 107, () -> {});
        assertEquals(107, db.getListing(auction.id()).orElseThrow().currentBid(), "107 is accepted as the minimum raise");

        when(config.feePercent()).thenReturn(0.07); when(config.canSellCategory(any())).thenReturn(true);
        assertEquals(7, service.listingFee("money", 100));
        assertEquals(0.71, service.listingFee("money", 10.1), "a real fraction of a cent still rounds up");
        var captured = db.transactions().reserveCapture(sellerId, "seller", bytes, "fixture").operation(); complete(captured);
        ItemStack item = mock(ItemStack.class); when(item.getType()).thenReturn(Material.STONE);
        List<Boolean> listed = new ArrayList<>();
        // byte serialization needs a running server; the Base64 helpers stay real
        try (var serialization = mockStatic(ItemSerialization.class,
                call -> call.getMethod().getName().equals("serialize") ? bytes : call.callRealMethod())) {
            service.createListing(seller, captured.collection(), item, 100, ListingType.BIN, 60_000, "tokens", listed::add);
        }
        assertEquals(List.of(true), listed);
        assertEquals("withdraw " + sellerId + " 7.0", tokens.calls.getLast());
    }

    @Test void mayorFeeMultiplierIsClampedAndExactlyOneWithoutAPerk() {
        assertEquals(1.0, AuctionService.clampFeeMultiplier(1.0, 1.5, 2.0), "no perk ignores the clamp");
        assertEquals(1.0, AuctionService.clampFeeMultiplier(Double.NaN, 0.25, 1.0));
        assertEquals(0.25, AuctionService.clampFeeMultiplier(0.05, 0.25, 1.0));
        assertEquals(1.0, AuctionService.clampFeeMultiplier(3.0, 0.25, 1.0));
        assertEquals(0.5, AuctionService.clampFeeMultiplier(0.5, 0.25, 1.0));
    }

    // the confirm screen reads the multiplier; the charge uses that value even if the perk has changed since
    @Test void aListingChargesTheFeeMultiplierItWasShownWith() throws Exception {
        when(config.feePercent()).thenReturn(0.07); when(config.canSellCategory(any())).thenReturn(true);
        when(config.feeMayorMin()).thenReturn(0.25); when(config.feeMayorMax()).thenReturn(1.0);
        service.feeModifier(player -> 0.5);
        double shown = service.feeMultiplier(seller);
        assertEquals(0.5, shown);
        assertEquals(3.5, service.listingFee("money", 100, shown));
        assertEquals(7, service.listingFee("money", 100), "the old call has no player and no discount");
        service.feeModifier(player -> 0.1);
        var captured = db.transactions().reserveCapture(sellerId, "seller", bytes, "fixture").operation(); complete(captured);
        ItemStack item = mock(ItemStack.class); when(item.getType()).thenReturn(Material.STONE);
        List<Boolean> listed = new ArrayList<>();
        try (var serialization = mockStatic(ItemSerialization.class,
                call -> call.getMethod().getName().equals("serialize") ? bytes : call.callRealMethod())) {
            service.createListing(seller, captured.collection(), item, 100, ListingType.BIN, 60_000, "tokens", shown, null, listed::add);
        }
        assertEquals(List.of(true), listed);
        assertEquals("withdraw " + sellerId + " 4.0", tokens.calls.getLast(), "3.5 rounded up to whole tokens");
    }

    // Vault's fractionalDigits() is -1 when the economy does not round: nothing is refused or rounded, and still no binary noise.
    @Test void moneyFromAnEconomyThatDoesNotRoundKeepsEveryDigit() throws Exception {
        when(vault.fractionalDigits()).thenReturn(-1); currencies.refresh(List.of(tokens));
        when(config.bidIncrementPercent()).thenReturn(0.05); when(config.bidMinIncrement()).thenReturn(0d);
        assertEquals(61.705, service.bidIncrement("money", 1234.1));
        when(config.feePercent()).thenReturn(0.07); when(config.canSellCategory(any())).thenReturn(true);
        assertEquals(7, service.listingFee("money", 100), "7% of 100 is 7, not 7.000000000000001");
        assertEquals(0.707, service.listingFee("money", 10.1));
        var captured = db.transactions().reserveCapture(sellerId, "seller", bytes, "fixture").operation(); complete(captured);
        ItemStack item = mock(ItemStack.class); when(item.getType()).thenReturn(Material.STONE);
        List<Boolean> listed = new ArrayList<>();
        try (var serialization = mockStatic(ItemSerialization.class,
                call -> call.getMethod().getName().equals("serialize") ? bytes : call.callRealMethod())) {
            service.createListing(seller, captured.collection(), item, 1.001, ListingType.BIN, 60_000, "money", listed::add);
        }
        assertEquals(List.of(true), listed, "a price finer than cents is accepted");
        verify(vault).withdraw(seller, 0.07007);
        verify(messages, never()).send(eq(seller), eq("general.too-many-decimals"), any(String[].class));
    }

    @Test void econGuardOnlyWatchesMoney() throws Exception {
        when(guard.allow(buyerId)).thenReturn(false);
        Listing l = seed(ListingType.BIN, "tokens", 15);
        service.purchase(buyer, l, () -> {});
        assertEquals(ListingStatus.SOLD, db.getListing(l.id()).orElseThrow().status());
        verify(messages, never()).send(buyer, "exchange.restricted-self", new String[0]);
        verify(guard, never()).report(any(), any(), any(), anyDouble(), anyBoolean(), any(), any(), any(), any(), any());
    }

    <E> List<E> fired(Class<E> type) {
        var captor = ArgumentCaptor.forClass(org.bukkit.event.Event.class);
        verify(pluginManager, atLeast(0)).callEvent(captor.capture());
        return captor.getAllValues().stream().filter(type::isInstance).map(type::cast).toList();
    }

    @Test void raisingYourOwnBidTakesOnlyTheDifference() throws Exception {
        Listing l = seed(ListingType.AUCTION, "money", 50);
        service.placeBid(buyer, l, 100, () -> {});
        Listing shown = db.getListing(l.id()).orElseThrow();
        assertEquals(50.25, service.bidCharge(shown, buyerId, 150.25));
        assertEquals(150.25, service.bidCharge(shown, sellerId, 150.25), "anyone else pays it all");
        service.placeBid(buyer, shown, 150.25, () -> {});
        verify(vault).withdraw(buyer, 100); verify(vault).withdraw(buyer, 50.25);
        verify(vault, never()).deposit(any(), anyDouble());
        assertTrue(db.transactions().pending(50).isEmpty());
        verify(guard).report(buyerId, "buyer", "bid", 50.25, false, sellerId, "seller", "test item", null, null);
        assertEquals(List.of(100d, 150.25), fired(com.mystipixel.royalauctions.api.AuctionBidEvent.class).stream().map(e -> e.amount()).toList());
        assertEquals(List.of(100d, 50.25), fired(com.mystipixel.royalauctions.api.AuctionBidEvent.class).stream().map(e -> e.paid()).toList());
    }

    @Test void aRaiseOnAnOldScreenDoesNotChargeTheWholeBid() throws Exception {
        Listing l = seed(ListingType.AUCTION, "tokens", 50);
        service.placeBid(buyer, l, 100, () -> {});
        Listing shown = db.getListing(l.id()).orElseThrow();
        Player rival = player(UUID.randomUUID(), "rival");
        service.placeBid(rival, shown, 110, () -> {});
        tokens.calls.clear();
        service.placeBid(buyer, shown, 150, () -> {});
        assertTrue(tokens.calls.stream().noneMatch(c -> c.startsWith("withdraw " + buyerId)), tokens.calls.toString());
        assertEquals(110, db.getListing(l.id()).orElseThrow().currentBid());
    }

    @Test void anExpiredListingIsAnnouncedOnceAndASaleCarriesItsListing() throws Exception {
        Listing unsold = seed(ListingType.BIN, "money", 5);
        sql("UPDATE ra_listings SET expires_at=0"); service.sweepExpired(); service.sweepExpired();
        var expired = fired(com.mystipixel.royalauctions.api.AuctionExpiredEvent.class);
        assertEquals(1, expired.size()); assertEquals(unsold.id(), expired.getFirst().listing().id());
        Listing sold = seed(ListingType.BIN, "money", 5);
        service.purchase(buyer, sold, () -> {});
        assertEquals(sold.id(), sales().getFirst().listing().id());
    }

    // -- Profiles

    // Everyone may do everything; who is on which profile is up to the test.
    static final class OnProfile implements Profiles {
        final Map<UUID, UUID> active = new HashMap<>();
        String wait;
        @Override public String wait(UUID player) { return wait; }
        @Override public boolean blocked(UUID player, com.mystipixel.royalauctions.api.AuctionPreActionEvent.Action action) { return false; }
        @Override public UUID active(UUID player) { return active.get(player); }
        @Override public Map<UUID, UUID> payable() { return new HashMap<>(active); }
        @Override public boolean payable(UUID player, UUID profile) { return reaches(player, profile); }
        @Override public CompletableFuture<Map<UUID, String>> names(UUID player) { return CompletableFuture.completedFuture(Map.of(apple, "Apple")); }
        static final UUID apple = UUID.randomUUID(), berry = UUID.randomUUID();
    }
    OnProfile onProfile() {
        var profiles = new OnProfile(); profiles.active.put(buyerId, OnProfile.apple); profiles.active.put(sellerId, OnProfile.apple);
        service.profiles(profiles); return profiles;
    }

    @Test void moneyWaitsForTheProfileThatIsOwed() throws Exception {
        var profiles = onProfile(); var auction = seed(ListingType.AUCTION, "tokens", 100);
        service.placeBid(buyer, auction, 100, () -> {});
        profiles.active.put(sellerId, OnProfile.berry);
        Player other = player(UUID.randomUUID(), "other"); profiles.active.put(other.getUniqueId(), OnProfile.berry);
        profiles.active.put(buyerId, OnProfile.berry);
        service.placeBid(other, db.getListing(auction.id()).orElseThrow(), 200, () -> {});
        service.recover(profiles.payable());
        assertTrue(tokens.calls.stream().noneMatch(c -> c.startsWith("deposit")), tokens.calls.toString());
        service.tellElsewhere(buyer);
        verify(messages).send(eq(buyer), eq("collection.other-profile"), eq("profile"), eq("Apple"), eq("items"), eq("0"), eq("earnings"), any());
        profiles.active.put(buyerId, OnProfile.apple); due();
        service.recover(profiles.payable());
        assertEquals("deposit " + buyerId + " 100.0", tokens.calls.getLast());
    }

    @Test void aPaymentRefusesAProfileThatIsNotOwed() throws Exception {
        var profiles = onProfile(); var bin = seed(ListingType.BIN, "tokens", 100);
        service.purchase(buyer, bin, () -> {});
        owedTo(OnProfile.berry);
        service.recover(Map.of(sellerId, OnProfile.berry)); // as if they changed profile after the list was read
        assertTrue(tokens.calls.stream().noneMatch(c -> c.startsWith("deposit")));
        assertEquals(AuctionTransactions.State.READY, db.transactions().pending(50).getFirst().state());
    }

    @Test void anotherProfileOfTheLeaderPaysTheWholeBid() throws Exception {
        var profiles = onProfile(); var auction = seed(ListingType.AUCTION, "tokens", 100);
        service.placeBid(buyer, auction, 100, () -> {});
        var led = db.getListing(auction.id()).orElseThrow();
        assertEquals(50, service.bidCharge(led, buyerId, 150));
        profiles.active.put(buyerId, OnProfile.berry);
        assertEquals(150, service.bidCharge(led, buyerId, 150));
        service.placeBid(buyer, led, 150, () -> {});
        assertEquals("withdraw " + buyerId + " 150.0", tokens.calls.getLast());
        assertEquals(OnProfile.berry, db.getListing(auction.id()).orElseThrow().bidderProfile());
    }

    @Test void aForcedProfileChangeStopsThePurchaseBeforeTheCharge() throws Exception {
        var profiles = onProfile(); var bin = seed(ListingType.BIN, "tokens", 100);
        var moving = spy(profiles); service.profiles(moving);
        when(moving.active(buyerId)).thenReturn(OnProfile.apple, OnProfile.berry);
        service.purchase(buyer, bin, () -> {});
        assertTrue(tokens.calls.isEmpty()); assertTrue(db.getListing(bin.id()).orElseThrow().isOpen());
        assertTrue(db.collectionItems(buyerId, OnProfile.apple).isEmpty()); assertTrue(db.collectionItems(buyerId, OnProfile.berry).isEmpty());
    }
    @Test void aPayoutUnderWayHoldsAProfileChange() throws Exception {
        var profiles = onProfile(); service.purchase(buyer, seed(ListingType.BIN, "tokens", 100), () -> {});
        owedTo(OnProfile.apple);
        var answer = new CompletableFuture<Boolean>(); tokens.answers.add(answer);
        service.recover(profiles.payable());
        assertTrue(service.busy(sellerId));
        answer.complete(true);
        assertFalse(service.busy(sellerId));
    }
    @Test void nothingIsShownOrDoneWhileTheProfileIsNotKnown() throws Exception {
        var profiles = onProfile(); var bin = seed(ListingType.BIN, "tokens", 100);
        profiles.wait = "exchange.profile-loading";
        assertFalse(service.ready(buyer));
        service.purchase(buyer, bin, () -> {});
        assertTrue(tokens.calls.isEmpty()); assertTrue(db.getListing(bin.id()).orElseThrow().isOpen());
        verify(messages, times(2)).send((org.bukkit.command.CommandSender) buyer, "exchange.profile-loading", new String[0]);
        List<Object> shown = new ArrayList<>();
        service.loadCollection(buyerId, shown::addAll); service.loadBidListings(buyerId, shown::addAll);
        assertTrue(shown.isEmpty()); assertFalse(service.isOn(buyerId, null));
    }
    @Test void econGuardHearsWhichProfilesTookPart() throws Exception {
        var profiles = onProfile(); profiles.active.put(sellerId, OnProfile.berry);
        UUID a = OnProfile.apple, b = OnProfile.berry;
        for (ListingType type : ListingType.values()) {
            var l = seed(type, "money", 100);
            try (var c = DriverManager.getConnection("jdbc:sqlite:" + folder.resolve("auctions.db")); var s = c.createStatement()) {
                s.executeUpdate("UPDATE ra_listings SET seller_profile='" + b + "'");
            }
            if (type == ListingType.BIN) {
                service.purchase(buyer, db.getListing(l.id()).orElseThrow(), () -> {});
                verify(guard).report(buyerId, "buyer", "buy", 100, false, sellerId, "seller", "test item", a, b);
            } else {
                service.placeBid(buyer, db.getListing(l.id()).orElseThrow(), 100, () -> {});
                verify(guard).report(buyerId, "buyer", "bid", 100, false, sellerId, "seller", "test item", a, b);
                try (var c = DriverManager.getConnection("jdbc:sqlite:" + folder.resolve("auctions.db")); var s = c.createStatement()) {
                    s.executeUpdate("UPDATE ra_listings SET expires_at=0 WHERE id='" + l.id() + "'");
                }
                assertTrue(db.transactions().expire(l.id()));
            }
            assertEquals(a, db.transactions().paymentContext(l.id()).buyerProfile());
            service.recover(profiles.payable());
            verify(guard).saleIncome(eq(sellerId), eq("seller"), eq(type == ListingType.BIN ? "sale" : "auction-sale"), eq(100d), eq(buyerId),
                    any(), any(), any(), eq(b), eq(a));
        }
    }
    @Test void theSellerHearsOfASaleWhileOnAnotherProfile() throws Exception {
        onProfile(); var l = seed(ListingType.BIN, "tokens", 100);
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + folder.resolve("auctions.db")); var s = c.createStatement()) {
            s.executeUpdate("UPDATE ra_listings SET seller_profile='" + OnProfile.berry + "'");
        }
        List<UUID> told = new ArrayList<>(); service.eventNotifier(told::add);
        service.purchase(buyer, db.getListing(l.id()).orElseThrow(), () -> {});
        assertEquals(List.of(sellerId), told); assertTrue(tokens.calls.stream().noneMatch(c -> c.startsWith("deposit")));
    }
    @Test void econGuardHearsWhichProfileWasRefunded() throws Exception {
        var profiles = onProfile(); var l = seed(ListingType.AUCTION, "money", 100);
        service.placeBid(buyer, l, 100, () -> {});
        Player other = player(UUID.randomUUID(), "other"); profiles.active.put(other.getUniqueId(), OnProfile.berry);
        bukkit.when(() -> Bukkit.getOfflinePlayer(other.getUniqueId())).thenReturn(other);
        service.placeBid(other, db.getListing(l.id()).orElseThrow(), 200, () -> {});
        service.recover(profiles.payable());
        verify(guard).report(eq(buyerId), any(), eq("bid-refund"), eq(100d), eq(true), any(), any(), any(), eq(OnProfile.apple), isNull());
    }
    void owedTo(UUID profile) throws Exception {
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + folder.resolve("auctions.db")); var s = c.createStatement()) {
            s.executeUpdate("UPDATE ra_operations SET profile_id='" + profile + "',updated_at=0 WHERE state='READY'");
        }
    }
    void due() throws Exception {
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + folder.resolve("auctions.db")); var s = c.createStatement()) {
            s.executeUpdate("UPDATE ra_operations SET updated_at=0 WHERE state='READY'");
        }
    }
}
