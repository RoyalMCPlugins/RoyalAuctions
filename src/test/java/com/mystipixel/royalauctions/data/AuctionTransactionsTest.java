package com.mystipixel.royalauctions.data;

import com.mystipixel.royalauctions.service.ExternalEffectRunner;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static com.mystipixel.royalauctions.data.AuctionTransactions.State.*;
import static org.junit.jupiter.api.Assertions.*;

// Real JDBC transactions; queued executors let tests stop at each external-effect boundary.
class AuctionTransactionsTest {
    @TempDir Path folder;
    AuctionDatabase db;
    AuctionTransactions tx;
    final UUID seller = UUID.randomUUID(), alice = UUID.randomUUID(), bob = UUID.randomUUID();
    final String worker = UUID.randomUUID().toString();
    final byte[] bytes = {1, 2, 3}; // Serialized data is opaque to the transaction layer.

    @BeforeEach void open() throws Exception {
        db = new AuctionDatabase(folder.toFile(), config(), Logger.getAnonymousLogger());
        db.init(); tx = db.transactions();
    }
    YamlConfiguration config() { return new YamlConfiguration(); }
    @AfterEach void close() { db.close(); }
    Connection connection() throws SQLException { return DriverManager.getConnection("jdbc:sqlite:" + folder.resolve("auctions.db")); }
    void sql(String sql, Object... args) throws SQLException {
        try (var c = connection(); var ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i] instanceof UUID ? args[i].toString() : args[i]);
            ps.executeUpdate();
        }
    }
    long count(String table) throws SQLException {
        try (var c = connection(); var s = c.createStatement(); var rs = s.executeQuery("SELECT COUNT(*) FROM " + table)) { rs.next(); return rs.getLong(1); }
    }
    Listing make(ListingType type) {
        return new Listing(UUID.randomUUID(), seller, "Seller", bytes, "Test item", "misc", null, type,
                100, System.currentTimeMillis(), System.currentTimeMillis() + 600_000, ListingStatus.ACTIVE, 0, null, null, 0);
    }
    Listing seed(ListingType type) throws SQLException {
        Listing l = make(type);
        try (var c = connection()) { AuctionDatabase.insertListing(c, l, ListingStatus.ACTIVE); }
        return l;
    }
    Listing seedIn(ListingType type, String currency, double price) throws SQLException {
        Listing l = new Listing(UUID.randomUUID(), seller, "Seller", bytes, "Test item", "misc", null, type, price,
                System.currentTimeMillis(), System.currentTimeMillis() + 600_000, ListingStatus.ACTIVE, 0, null, null, 0, null, currency);
        try (var c = connection()) { AuctionDatabase.insertListing(c, l, ListingStatus.ACTIVE); }
        return l;
    }
    @Test void playersAreFoundByTheNameTheDatabaseHas() throws Exception {
        Listing l = seed(ListingType.AUCTION);
        sql("INSERT INTO ra_bids(listing_id,bidder_id,bidder_name,amount,created_at) VALUES (?,?,?,?,?)", l.id(), alice, "Alice", 5, 1);
        tx.reserveCapture(bob, "Bob", bytes, worker);
        assertEquals(new AuctionDatabase.KnownPlayer(seller, "Seller"), db.activeSellerNamed("SELLER"));
        assertNull(db.activeSellerNamed("Alice"));
        assertEquals(java.util.Set.of(seller), db.playersNamed("seller"));
        assertEquals(java.util.Set.of(alice), db.playersNamed("alice"));
        assertEquals(java.util.Set.of(bob), db.playersNamed("bob"));
    }
    AuctionTransactions.Operation payout() throws SQLException {
        return tx.pending(50).stream().filter(o -> o.kind() == AuctionTransactions.Kind.PAYOUT).findFirst().orElseThrow();
    }
    Listing current(Listing l) throws SQLException { return db.getListing(l.id()).orElseThrow(); }
    AuctionTransactions.Operation bid(Listing l, UUID bidder, double amount) throws SQLException {
        return tx.reserveBid(l.id(), bidder, "Bidder", amount, previous -> 10, 60_000, worker).operation();
    }
    void complete(AuctionTransactions.Operation o, boolean success) throws SQLException {
        assertTrue(tx.begin(o.id(), worker)); tx.acknowledge(o.id(), success); tx.finish(o.id());
    }
    void expireNow(Listing l) throws SQLException { sql("UPDATE ra_listings SET expires_at=0 WHERE id=?", l.id()); }
    AuctionTransactions.Operation capture() throws SQLException {
        var o = tx.reserveCapture(seller, "Seller", bytes, worker).operation(); complete(o, true); return o;
    }
    void restart() throws Exception { db.close(); open(); }
    void failInserts() throws SQLException {
        sql("CREATE TRIGGER fail_delivery BEFORE INSERT ON ra_collection BEGIN SELECT RAISE(ABORT, 'injected'); END");
    }
    void failBegin() throws SQLException {
        sql("CREATE TRIGGER fail_begin BEFORE UPDATE ON ra_operations BEGIN SELECT RAISE(ABORT, 'injected'); END");
    }

    @Test void unpaidBidCannotBecomeLeaderOrRaceExpiryOrCancellation() throws Exception {
        var l = seed(ListingType.AUCTION); var first = bid(l, alice, 100);
        assertFalse(current(l).hasBids());
        assertThrows(AuctionTransactions.Rejected.class, () -> bid(l, bob, 110));
        assertThrows(AuctionTransactions.Rejected.class, () -> tx.cancel(l.id(), seller));
        expireNow(l); assertFalse(tx.expire(l.id()));
        complete(first, true);
        assertEquals(alice, current(l).topBidderId());
        assertFalse(tx.expire(l.id()), "The funded bid's extension invalidates the sweep's old deadline");
        expireNow(l); assertTrue(tx.expire(l.id())); assertFalse(tx.expire(l.id()));
        assertEquals(ListingStatus.SOLD, current(l).status());
        assertEquals(alice, db.collectionItems(alice, null).getFirst().ownerId());
        assertEquals(1, count("ra_collection"));
        assertEquals(1, tx.pending(50).stream().filter(o -> o.kind() == AuctionTransactions.Kind.PAYOUT).count());
    }

    @Test void declinedBidPreservesPreviousFundedLeaderWithoutRefund() throws Exception {
        var l = seed(ListingType.AUCTION); complete(bid(l, alice, 100), true);
        var second = bid(l, bob, 110); complete(second, false); tx.finish(second.id());
        assertEquals(alice, current(l).topBidderId()); assertEquals(1, current(l).bidCount());
        assertEquals(1, count("ra_bids")); assertTrue(tx.pending(50).isEmpty());
        assertEquals(0, count("ra_operation_locks"));
    }

    @Test void staleMinimumAndInvalidMoneyAreRejectedAgainstFreshState() throws Exception {
        var l = seed(ListingType.AUCTION); complete(bid(l, alice, 100), true);
        for (double amount : new double[]{100, 109, Double.NaN, Double.POSITIVE_INFINITY, -5, 0})
            assertThrows(AuctionTransactions.Rejected.class, () -> bid(l, bob, amount));
        assertThrows(AuctionTransactions.Rejected.class, () -> bid(l, seller, 110));
        assertEquals(0, count("ra_operation_locks"));
        var o = bid(l, bob, 110); complete(o, true); tx.finish(o.id());
        assertEquals(2, count("ra_bids"));
        var payout = tx.pending(50).getFirst();
        assertEquals(alice, payout.player()); assertEquals(100, payout.amount()); assertEquals(READY, payout.state());
    }

    @Test void twoIndependentDatabasePoolsPermitOnlyOneReservation() throws Exception {
        var l = seed(ListingType.BIN);
        var other = new AuctionDatabase(folder.toFile(), config(), Logger.getAnonymousLogger()); other.init();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            Callable<Boolean> first = () -> { start.await(); try { tx.reserveBuy(l.id(), alice, "Alice", 100, worker); return true; } catch (AuctionTransactions.Rejected e) { return false; } };
            Callable<Boolean> second = () -> { start.await(); try { other.transactions().reserveBuy(l.id(), bob, "Bob", 100, "other"); return true; } catch (AuctionTransactions.Rejected e) { return false; } };
            var a = executor.submit(first); var b = executor.submit(second); start.countDown();
            assertNotEquals(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
            assertEquals(1, tx.pending(50).size()); assertEquals(1, count("ra_operation_locks"));
        } finally { other.close(); }
    }

    @Test void settlementFailureRollsBackStatusCollectionPayoutAndLockTogether() throws Exception {
        var l = seed(ListingType.AUCTION); complete(bid(l, alice, 100), true); expireNow(l);
        failInserts();
        assertThrows(SQLException.class, () -> tx.expire(l.id()));
        assertEquals(ListingStatus.ACTIVE, current(l).status()); assertEquals(0, count("ra_collection"));
        assertTrue(tx.pending(50).isEmpty()); assertEquals(0, count("ra_operation_locks"));
        sql("DROP TRIGGER fail_delivery"); assertTrue(tx.expire(l.id())); assertFalse(tx.expire(l.id()));
        assertEquals(1, count("ra_collection")); assertEquals(1, tx.pending(50).size());
    }

    @Test void paidPurchaseCanFinishAfterRestartWithoutChargingAgain() throws Exception {
        var l = seed(ListingType.BIN); var o = tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation();
        assertTrue(tx.begin(o.id(), worker)); tx.acknowledge(o.id(), true);
        restart(); assertTrue(tx.recoverable(50).stream().anyMatch(r -> r.id().equals(o.id())));
        tx.finish(o.id()); tx.finish(o.id());
        assertFalse(tx.begin(o.id(), worker)); assertEquals(ListingStatus.SOLD, current(l).status());
        assertEquals(1, db.collectionItems(alice, null).size()); assertEquals(1, tx.pending(50).size());
    }

    @Test void unacknowledgedChargeRemainsHeldAfterRestartAndIsNeverRecoverableAutomatically() throws Exception {
        var l = seed(ListingType.BIN); var o = tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation();
        assertTrue(tx.begin(o.id(), worker)); restart();
        assertEquals(APPLYING, tx.get(o.id()).state()); assertTrue(tx.recoverable(50).isEmpty());
        assertFalse(tx.begin(o.id(), worker)); tx.abandon(o.id());
        assertEquals(APPLYING, tx.get(o.id()).state());
        assertThrows(AuctionTransactions.Rejected.class, () -> tx.reserveBuy(l.id(), bob, "Bob", 100, worker));
        expireNow(l); assertFalse(tx.expire(l.id())); assertEquals(0, count("ra_collection"));
    }

    @Test void preparedAbandonPreventsLateQueuedEffect() throws Exception {
        var l = seed(ListingType.BIN); var o = tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation();
        tx.abandon(o.id());
        AtomicInteger calls = new AtomicInteger(); List<ExternalEffectRunner.Result> results = new ArrayList<>();
        new ExternalEffectRunner(tx, Runnable::run, Runnable::run, worker, e -> fail(e))
                .execute(o.id(), () -> { calls.incrementAndGet(); return true; }, results::add);
        assertEquals(0, calls.get()); assertEquals(List.of(ExternalEffectRunner.Result.PENDING), results);
        assertEquals(ListingStatus.ACTIVE, current(l).status()); assertEquals(0, count("ra_operation_locks"));
    }

    @Test void closingRunnerDeclinesEffectsThatHaveNotStarted() throws Exception {
        // On shutdown, a durable intent whose effect has not run is recorded as not applied.
        var r = tx.reserveCapture(seller, "Seller", bytes, worker);
        AtomicInteger calls = new AtomicInteger(); List<ExternalEffectRunner.Result> results = new ArrayList<>();
        new ExternalEffectRunner(tx, Runnable::run, Runnable::run, worker, e -> fail(e), () -> true)
                .execute(r.operation().id(), () -> { calls.incrementAndGet(); return true; }, results::add);
        assertEquals(0, calls.get()); assertEquals(List.of(ExternalEffectRunner.Result.DECLINED), results);
        assertEquals(DONE, tx.get(r.operation().id()).state());
        assertEquals(0, count("ra_collection")); assertEquals(0, count("ra_operation_locks"));
    }

    @Test void closingRunnerLeavesSellerPayoutOwed() throws Exception {
        var l = seed(ListingType.BIN); complete(tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation(), true);
        var payout = tx.pending(50).getFirst(); assertEquals(READY, payout.state());
        List<ExternalEffectRunner.Result> results = new ArrayList<>();
        new ExternalEffectRunner(tx, Runnable::run, Runnable::run, worker, e -> fail(e), () -> true)
                .execute(payout.id(), () -> { throw new AssertionError("must not pay during shutdown"); }, results::add);
        assertEquals(List.of(ExternalEffectRunner.Result.DECLINED), results);
        assertEquals(READY, tx.get(payout.id()).state());
    }

    @Test void aListingsCurrencyCarriesToItsOperationsPayoutsAndNotices() throws Exception {
        var l = seedIn(ListingType.BIN, "tokens", 15);
        assertEquals("tokens", current(l).currency());
        var buy = tx.reserveBuy(l.id(), alice, "Alice", 15, worker).operation();
        assertEquals("tokens", buy.currency());
        complete(buy, true);
        var payout = payout();
        assertEquals("tokens", payout.currency()); assertEquals(15, payout.amount());
        complete(payout, true);
        var sold = db.peekEvents(seller).values().iterator().next();
        assertEquals(OfflineEvent.SOLD, sold.type()); assertEquals("tokens", sold.currency()); assertEquals(15, sold.amount());
    }

    @Test void outbidRefundIsInTheListingsCurrency() throws Exception {
        var l = seedIn(ListingType.AUCTION, "tokens", 100);
        complete(bid(l, alice, 100), true); complete(bid(l, bob, 110), true);
        var refund = payout();
        assertEquals(alice, refund.player()); assertEquals("tokens", refund.currency()); assertEquals(100, refund.amount());
    }

    @Test void deferredAppliedOperationStepsAsideWithoutChangingState() throws Exception {
        var l = seed(ListingType.BIN); var o = tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation();
        assertTrue(tx.begin(o.id(), worker)); tx.acknowledge(o.id(), true);
        assertEquals(List.of(o.id()), tx.recoverable(50).stream().map(AuctionTransactions.Operation::id).toList());
        tx.defer(o.id());
        assertTrue(tx.recoverable(50).isEmpty()); assertEquals(APPLIED, tx.get(o.id()).state());
        assertEquals(1, count("ra_operation_locks"), "the listing stays reserved");
        sql("UPDATE ra_operations SET updated_at=updated_at-60000 WHERE id=?", o.id());
        assertEquals(1, tx.recoverable(50).size(), "back after a minute");
    }

    @Test void deferredPayoutMovesBehindTheRestOfTheQueue() throws Exception {
        var l = seed(ListingType.BIN); complete(tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation(), true);
        var payout = payout(); sql("UPDATE ra_operations SET updated_at=0 WHERE id=?", payout.id());
        assertEquals(List.of(payout.id()), tx.recoverable(50).stream().map(AuctionTransactions.Operation::id).toList());
        tx.defer(payout.id());
        assertTrue(tx.recoverable(50).isEmpty()); assertEquals(READY, tx.get(payout.id()).state());
    }

    // An asynchronous currency answers later, from its own thread.
    @Test void asyncEffectIsAcknowledgedOnlyOnceItsAnswerArrives() throws Exception {
        var l = seed(ListingType.BIN); var o = tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation();
        var answer = new CompletableFuture<Boolean>(); List<ExternalEffectRunner.Result> results = new CopyOnWriteArrayList<>();
        new ExternalEffectRunner(tx, Runnable::run, Runnable::run, worker, e -> fail(e)).executeAsync(o.id(), () -> answer, results::add);
        assertEquals(APPLYING, tx.get(o.id()).state()); assertTrue(results.isEmpty());
        assertTrue(tx.recoverable(50).isEmpty(), "an unanswered effect is never retried");
        CompletableFuture.runAsync(() -> answer.complete(true)).get(10, TimeUnit.SECONDS);
        assertEquals(List.of(ExternalEffectRunner.Result.COMPLETED), results);
        assertEquals(DONE, tx.get(o.id()).state()); assertEquals(ListingStatus.SOLD, current(l).status());
    }

    @Test void asyncEffectAnsweringFalseIsDeclinedAndReleased() throws Exception {
        var l = seed(ListingType.BIN); var o = tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation();
        List<ExternalEffectRunner.Result> results = new CopyOnWriteArrayList<>();
        new ExternalEffectRunner(tx, Runnable::run, Runnable::run, worker, e -> fail(e))
                .executeAsync(o.id(), () -> CompletableFuture.supplyAsync(() -> false), results::add);
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> { while (results.isEmpty()) Thread.onSpinWait(); });
        assertEquals(List.of(ExternalEffectRunner.Result.DECLINED), results);
        assertEquals(DONE, tx.get(o.id()).state()); assertEquals(ListingStatus.ACTIVE, current(l).status());
        assertEquals(0, count("ra_operation_locks"));
    }

    @Test void asyncEffectFailingIsHeldAsUnknownAndNeverRetried() throws Exception {
        var l = seed(ListingType.BIN); var o = tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation();
        List<ExternalEffectRunner.Result> results = new CopyOnWriteArrayList<>(); List<Exception> errors = new CopyOnWriteArrayList<>();
        var answer = new CompletableFuture<Boolean>();
        new ExternalEffectRunner(tx, Runnable::run, Runnable::run, worker, errors::add).executeAsync(o.id(), () -> answer, results::add);
        answer.completeExceptionally(new IllegalStateException("ledger timed out after the debit"));
        assertEquals(List.of(ExternalEffectRunner.Result.PENDING), results);
        assertEquals(1, errors.size()); assertInstanceOf(IllegalStateException.class, errors.getFirst());
        assertEquals(APPLYING, tx.get(o.id()).state()); assertTrue(tx.recoverable(50).isEmpty());
        assertEquals(ListingStatus.ACTIVE, current(l).status()); assertEquals(1, count("ra_operation_locks"));
    }

    @Test void closingRunnerNeverStartsAnAsyncEffect() throws Exception {
        var l = seed(ListingType.BIN); var o = tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation();
        AtomicInteger calls = new AtomicInteger(); List<ExternalEffectRunner.Result> results = new ArrayList<>();
        new ExternalEffectRunner(tx, Runnable::run, Runnable::run, worker, e -> fail(e), () -> true)
                .executeAsync(o.id(), () -> { calls.incrementAndGet(); return CompletableFuture.completedFuture(true); }, results::add);
        assertEquals(0, calls.get()); assertEquals(List.of(ExternalEffectRunner.Result.DECLINED), results);
        assertEquals(DONE, tx.get(o.id()).state()); assertEquals(ListingStatus.ACTIVE, current(l).status());
    }

    @Test void deliveredEventsAreRemovedOnlyAfterDelivery() throws Exception {
        db.addEvent(alice, OfflineEvent.SOLD, "Item", 5, 1); db.addEvent(alice, OfflineEvent.OUTBID, "Item", 6, 2);
        var first = db.peekEvents(alice);
        assertEquals(2, first.size()); assertEquals(2, db.peekEvents(alice).size(), "peeking removes nothing");
        db.addEvent(alice, OfflineEvent.WON, "Item", 7, 3);
        db.deleteEvents(first.keySet());
        var left = db.peekEvents(alice);
        assertEquals(1, left.size()); assertEquals(OfflineEvent.WON, left.values().iterator().next().type());
    }

    @Test void captureAndClaimKeepCustodyUntilEachExternalAcknowledgement() throws Exception {
        var r = tx.reserveCapture(seller, "Seller", bytes, worker); var o = r.operation();
        assertEquals(1, db.collectionItems(seller, null).size());
        assertThrows(AuctionTransactions.Rejected.class, () -> tx.reserveClaim(o.collection(), seller, "Seller", worker));
        complete(o, true); restart();
        var claim = tx.reserveClaim(o.collection(), seller, "Seller", worker).operation();
        assertTrue(tx.begin(claim.id(), worker)); restart();
        assertEquals(1, db.collectionItems(seller, null).size()); assertTrue(tx.recoverable(50).isEmpty());
        tx.acknowledge(claim.id(), true); tx.finish(claim.id()); tx.finish(claim.id());
        assertEquals(0, count("ra_collection")); assertEquals(0, count("ra_operation_locks"));
    }

    @Test void failedCaptureDiscardsBackupAndFailedClaimRetainsItem() throws Exception {
        var first = tx.reserveCapture(seller, "Seller", bytes, worker).operation(); tx.abandon(first.id());
        assertEquals(0, count("ra_collection"));
        var captured = capture(); var claim = tx.reserveClaim(captured.collection(), seller, "Seller", worker).operation();
        complete(claim, false); assertEquals(1, count("ra_collection"));
        assertThrows(AuctionTransactions.Rejected.class, () -> tx.reserveClaim(captured.collection(), bob, "Bob", worker));
        assertEquals(0, count("ra_operation_locks"));
    }

    @Test void createKeepsDraftHiddenAndSerializesSellerLimitUntilFeeOutcome() throws Exception {
        var captured = capture(); var l = make(ListingType.BIN);
        var o = tx.reserveCreate(l, captured.collection(), 5, 1, worker).operation();
        assertEquals(ListingStatus.DRAFT, current(l).status()); assertEquals(0, db.countActive());
        assertEquals(1, count("ra_collection"));
        var second = capture();
        assertThrows(AuctionTransactions.Rejected.class, () -> tx.reserveCreate(make(ListingType.BIN), second.collection(), 5, 1, worker));
        complete(o, true); assertEquals(ListingStatus.ACTIVE, current(l).status());
        assertEquals(1, count("ra_collection"));
        assertThrows(AuctionTransactions.Rejected.class, () -> tx.reserveCreate(make(ListingType.BIN), second.collection(), 5, 1, worker));
        assertEquals(0, count("ra_operation_locks"));
    }

    @Test void failedCreationRestoresCollectionWithoutActivatingDraft() throws Exception {
        var captured = capture(); var l = make(ListingType.BIN);
        var o = tx.reserveCreate(l, captured.collection(), 5, 1, worker).operation(); complete(o, false);
        assertTrue(db.getListing(l.id()).isEmpty()); assertEquals(1, count("ra_collection"));
        assertEquals(0, count("ra_operation_locks"));
    }

    @Test void heldSaleEarningsWaitForTheSellerAndPayOnce() throws Exception {
        var l = seed(ListingType.BIN); complete(tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation(), true);
        var payout = tx.pending(50).getFirst();
        assertEquals(1, tx.recoverable(50).size(), "Paid automatically by default");
        assertTrue(tx.recoverable(50, true).isEmpty(), "Held for the seller to collect");
        assertEquals(java.util.List.of(payout.id()), tx.unclaimedEarnings(seller, null).stream().map(AuctionTransactions.Operation::id).toList());
        assertTrue(tx.unclaimedEarnings(alice, null).isEmpty());
        complete(payout, true);
        assertFalse(tx.begin(payout.id(), worker), "A second collect cannot pay again");
        assertTrue(tx.unclaimedEarnings(seller, null).isEmpty());
    }

    @Test void hubCountsBidsLeadsAndOwnListings() throws Exception {
        var l = seed(ListingType.AUCTION); seed(ListingType.BIN);
        complete(bid(l, alice, 100), true); complete(bid(l, bob, 120), true);
        assertEquals(new AuctionDatabase.HubCounts(1, 0, 0), db.hubCounts(alice, null));
        assertEquals(new AuctionDatabase.HubCounts(1, 1, 0), db.hubCounts(bob, null));
        assertEquals(new AuctionDatabase.HubCounts(0, 0, 2), db.hubCounts(seller, null));
    }

    @Test void bidRefundsAreNotHeld() throws Exception {
        var l = seed(ListingType.AUCTION);
        complete(bid(l, alice, 100), true); complete(bid(l, bob, 120), true);
        assertEquals(1, tx.recoverable(50, true).size());
        assertTrue(tx.unclaimedEarnings(alice, null).isEmpty());
    }

    @Test void explicitPayoutFailureRemainsOwedAndRetryIsNotDuplicated() throws Exception {
        var l = seed(ListingType.BIN); complete(tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation(), true);
        var payout = tx.pending(50).getFirst(); complete(payout, false);
        assertEquals(READY, tx.get(payout.id()).state()); assertTrue(tx.recoverable(50).isEmpty(), "Back off known failed payments");
        sql("UPDATE ra_operations SET updated_at=0 WHERE id=?", payout.id());
        assertEquals(1, tx.recoverable(50).size()); complete(payout, true); tx.finish(payout.id());
        assertEquals(DONE, tx.get(payout.id()).state()); assertFalse(tx.begin(payout.id(), worker));
        assertEquals(1, count("ra_events"));
    }

    @Test void recoveryRefusesLiveOrRecentOriginAndRecordsPermanentOperatorDecision() throws Exception {
        var l = seed(ListingType.BIN); var o = tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation();
        assertTrue(tx.begin(o.id(), worker));
        assertThrows(AuctionTransactions.Rejected.class, () -> tx.resolve(o.id(), true, "console"));
        sql("UPDATE ra_operations SET updated_at=0 WHERE id=?", o.id()); tx.heartbeat(worker); tx.heartbeat(worker);
        assertThrows(AuctionTransactions.Rejected.class, () -> tx.resolve(o.id(), true, "console"));
        sql("UPDATE ra_workers SET heartbeat=0"); tx.resolve(o.id(), true, "console");
        assertEquals(DONE, tx.get(o.id()).state()); assertEquals(ListingStatus.SOLD, current(l).status());
        assertEquals(1, count("ra_reconciliations"));
        assertThrows(AuctionTransactions.Rejected.class, () -> tx.resolve(o.id(), false, "console"));
        assertEquals(1, count("ra_reconciliations"));
    }

    @Test void unpaidOperatorDecisionReleasesReservationWithoutSale() throws Exception {
        var l = seed(ListingType.BIN); var o = tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation();
        assertTrue(tx.begin(o.id(), worker)); sql("UPDATE ra_operations SET updated_at=0 WHERE id=?", o.id());
        tx.resolve(o.id(), false, "console");
        assertEquals(ListingStatus.ACTIVE, current(l).status()); assertEquals(0, count("ra_collection"));
        assertEquals(0, count("ra_operation_locks"));
    }

    @Test void effectThrowingAfterMovingMoneyIsNeverRetried() throws Exception {
        var l = seed(ListingType.BIN); var o = tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation();
        AtomicInteger payments = new AtomicInteger(); List<Exception> errors = new ArrayList<>();
        var runner = new ExternalEffectRunner(tx, Runnable::run, Runnable::run, worker, errors::add);
        ExternalEffectRunner.Effect ambiguous = () -> { payments.incrementAndGet(); throw new IllegalStateException("provider failed after debit"); };
        runner.execute(o.id(), ambiguous, result -> assertEquals(ExternalEffectRunner.Result.PENDING, result));
        restart();
        new ExternalEffectRunner(tx, Runnable::run, Runnable::run, worker, errors::add)
                .execute(o.id(), ambiguous, result -> assertEquals(ExternalEffectRunner.Result.PENDING, result));
        assertEquals(1, payments.get()); assertEquals(1, errors.size()); assertEquals(APPLYING, tx.get(o.id()).state());
    }

    @Test void runnerPersistsIntentBeforeEffectAndRetainsAmbiguityIfAcknowledgementIsLost() throws Exception {
        var l = seed(ListingType.BIN); var o = tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation();
        Queue<Runnable> database = new ArrayDeque<>(), main = new ArrayDeque<>(); AtomicInteger calls = new AtomicInteger();
        var runner = new ExternalEffectRunner(tx, database::add, main::add, worker, e -> fail(e));
        runner.execute(o.id(), () -> { assertEquals(APPLYING, tx.get(o.id()).state()); calls.incrementAndGet(); return true; }, r -> fail("Callback must not run before acknowledgement"));
        assertEquals(PREPARED, tx.get(o.id()).state()); assertEquals(0, calls.get());
        database.remove().run(); assertEquals(APPLYING, tx.get(o.id()).state()); assertEquals(0, calls.get());
        main.remove().run(); assertEquals(1, calls.get()); assertEquals(APPLYING, tx.get(o.id()).state());
        database.clear(); restart(); // Simulate process death before queued acknowledgement.
        assertTrue(tx.recoverable(50).isEmpty()); assertEquals(ListingStatus.ACTIVE, current(l).status());
        assertEquals(1, count("ra_operation_locks"));
    }

    @Test void runnerDoesNotCallProviderIfDurableBeginFails() throws Exception {
        var l = seed(ListingType.BIN); var o = tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation();
        failBegin();
        AtomicInteger calls = new AtomicInteger(); List<Exception> errors = new ArrayList<>();
        new ExternalEffectRunner(tx, Runnable::run, Runnable::run, worker, errors::add)
                .execute(o.id(), () -> { calls.incrementAndGet(); return true; }, r -> assertEquals(ExternalEffectRunner.Result.PENDING, r));
        assertEquals(0, calls.get()); assertEquals(1, errors.size()); assertEquals(PREPARED, tx.get(o.id()).state());
    }

    @Test void finalizingPaidPurchaseFailureCanResumeDatabaseWorkOnly() throws Exception {
        var l = seed(ListingType.BIN); var o = tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation();
        assertTrue(tx.begin(o.id(), worker)); tx.acknowledge(o.id(), true); failInserts();
        assertThrows(SQLException.class, () -> tx.finish(o.id()));
        assertEquals(APPLIED, tx.get(o.id()).state()); assertEquals(ListingStatus.ACTIVE, current(l).status());
        assertEquals(0, count("ra_collection")); assertEquals(1, count("ra_operation_locks"));
        sql("DROP TRIGGER fail_delivery"); restart(); tx.finish(o.id());
        assertEquals(ListingStatus.SOLD, current(l).status()); assertEquals(1, count("ra_collection"));
        var context = tx.paymentContext(l.id()); assertEquals(alice, context.buyer()); assertFalse(context.auction());
    }

    @Test void combinedCompletionKeepsTheAcknowledgementWhenFinishingFails() throws Exception {
        var l = seed(ListingType.BIN); var o = tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation();
        assertTrue(tx.begin(o.id(), worker)); failInserts();
        assertThrows(SQLException.class, () -> tx.complete(o.id(), true));
        assertEquals(APPLIED, tx.get(o.id()).state(), "a known payment is not left looking interrupted");
        sql("DROP TRIGGER fail_delivery"); tx.finish(o.id());
        assertEquals(DONE, tx.get(o.id()).state()); assertEquals(ListingStatus.SOLD, current(l).status());
    }

    @Test void pruningPreservesUnfinishedSellerPaymentAndDraftCustody() throws Exception {
        var l = seed(ListingType.BIN); complete(tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation(), true);
        var payout = tx.pending(50).getFirst();
        var captured = capture(); var draft = make(ListingType.BIN);
        tx.reserveCreate(draft, captured.collection(), 5, 2, worker);
        assertEquals(0, db.pruneClosed(Long.MAX_VALUE));
        assertTrue(db.getListing(l.id()).isPresent()); assertTrue(db.getListing(draft.id()).isPresent());
        complete(payout, true); assertEquals(1, db.pruneClosed(Long.MAX_VALUE));
        assertTrue(db.getListing(draft.id()).isPresent()); assertEquals(2, count("ra_collection"));
    }

    @Test void pruningDropsFinishedOperationsButKeepsOpenAndReconciledOnes() throws Exception {
        var l = seed(ListingType.BIN); complete(tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation(), true);
        var payout = tx.pending(50).getFirst();
        var held = seed(ListingType.BIN); var o = tx.reserveBuy(held.id(), bob, "Bob", 100, worker).operation();
        assertTrue(tx.begin(o.id(), worker)); sql("UPDATE ra_operations SET updated_at=0 WHERE id=?", o.id());
        tx.heartbeat(worker); sql("UPDATE ra_workers SET heartbeat=0"); tx.resolve(o.id(), true, "console");
        db.pruneClosed(Long.MAX_VALUE);
        assertEquals(READY, tx.get(payout.id()).state());
        assertEquals(DONE, tx.get(o.id()).state(), "reconciled operations stay with their audit record");
        assertEquals(3, count("ra_operations"), "only the finished purchase went");
        assertEquals(0, count("ra_workers"));
    }

    @Test void twoFinalizersCannotRepeatRefundOrBidHistory() throws Exception {
        var l = seed(ListingType.AUCTION); complete(bid(l, alice, 100), true);
        var o = bid(l, bob, 110); assertTrue(tx.begin(o.id(), worker)); tx.acknowledge(o.id(), true);
        var other = new AuctionDatabase(folder.toFile(), config(), Logger.getAnonymousLogger()); other.init();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var a = executor.submit(() -> { start.await(); tx.finish(o.id()); return true; });
            var b = executor.submit(() -> { start.await(); other.transactions().finish(o.id()); return true; });
            start.countDown(); assertTrue(a.get(10, TimeUnit.SECONDS)); assertTrue(b.get(10, TimeUnit.SECONDS));
            assertEquals(2, count("ra_bids")); assertEquals(1, tx.pending(50).size());
        } finally { other.close(); }
    }

    @Test void twoExpiryWorkersSettleTheSameWinnerOnce() throws Exception {
        var l = seed(ListingType.AUCTION); complete(bid(l, alice, 100), true); expireNow(l);
        var other = new AuctionDatabase(folder.toFile(), config(), Logger.getAnonymousLogger()); other.init();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var a = executor.submit(() -> { start.await(); return tx.expire(l.id()); });
            var b = executor.submit(() -> { start.await(); return other.transactions().expire(l.id()); });
            start.countDown(); assertNotEquals(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
            assertEquals(1, count("ra_collection")); assertEquals(1, tx.pending(50).size());
            assertEquals(alice, tx.paymentContext(l.id()).buyer());
        } finally { other.close(); }
    }

    @Test void concurrentNotificationDrainsDeliverEachSavedEventOnlyOnce() throws Exception {
        for (int i = 0; i < 20; i++) db.addEvent(alice, "SOLD", "Item " + i, i + 1, 1);
        db.addEvent(bob, "SOLD", "Bob's item", 100, 1);
        var other = new AuctionDatabase(folder.toFile(), config(), Logger.getAnonymousLogger()); other.init();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var a = executor.submit(() -> { start.await(); return db.drainEvents(alice); });
            var b = executor.submit(() -> { start.await(); return other.drainEvents(alice); });
            start.countDown(); var delivered = new ArrayList<>(a.get(10, TimeUnit.SECONDS)); delivered.addAll(b.get(10, TimeUnit.SECONDS));
            assertEquals(20, delivered.size()); assertEquals(20, delivered.stream().map(OfflineEvent::item).distinct().count());
            assertTrue(db.drainEvents(alice).isEmpty()); assertEquals(1, db.drainEvents(bob).size());
        } finally { other.close(); }
    }

    @Test void biddersOnTwoServersLeaveOneFundedLeaderAndRefundEveryoneElse() throws Exception {
        var l = seed(ListingType.AUCTION);
        var other = new AuctionDatabase(folder.toFile(), config(), Logger.getAnonymousLogger()); other.init();
        var next = new AtomicInteger(100);
        var accepted = new ConcurrentLinkedQueue<Integer>();
        var charged = new ConcurrentLinkedQueue<Double>(); var raises = new AtomicInteger();
        try (var executor = Executors.newFixedThreadPool(4)) {
            var start = new CountDownLatch(1);
            List<Future<?>> runs = new ArrayList<>();
            for (int t = 0; t < 4; t++) {
                var server = t % 2 == 0 ? tx : other.transactions();
                UUID bidder = UUID.randomUUID();
                runs.add(executor.submit(() -> {
                    start.await();
                    for (int i = 0; i < 10; i++) {
                        int amount = next.addAndGet(10);
                        try {
                            var o = server.reserveBid(l.id(), bidder, "Bidder", amount, previous -> 10, 0, worker).operation();
                            assertTrue(server.begin(o.id(), worker)); server.acknowledge(o.id(), true); server.finish(o.id());
                            accepted.add(amount); charged.add(o.charge()); if (o.raise() != null) raises.incrementAndGet();
                        } catch (AuctionTransactions.Rejected busyOrOutbid) {
                            // another server's bid holds the listing, or already beat this one
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (var run : runs) run.get(60, TimeUnit.SECONDS);
        } finally { other.close(); }
        assertFalse(accepted.isEmpty());
        int top = accepted.stream().mapToInt(Integer::intValue).max().orElseThrow();
        assertEquals(top, current(l).currentBid()); assertEquals(accepted.size(), current(l).bidCount());
        assertEquals(accepted.size(), count("ra_bids")); assertEquals(0, count("ra_operation_locks"));
        var refunds = tx.pending(500);
        assertEquals(accepted.size() - 1 - raises.get(), refunds.size(), "every bid but the last and the raised ones");
        assertEquals(charged.stream().mapToDouble(Double::doubleValue).sum() - top,
                refunds.stream().mapToDouble(AuctionTransactions.Operation::amount).sum(), 0.0001);
    }

    @Test void onlyOneServerHoldsAJobLeaseUntilItLetsGo() throws Exception {
        var other = new AuctionDatabase(folder.toFile(), config(), Logger.getAnonymousLogger()); other.init();
        try {
            var here = db.lease("server-a"); var there = other.lease("server-b");
            assertTrue(here.tryAcquireOrRenew("expiry", java.time.Duration.ofMinutes(10)));
            assertFalse(there.tryAcquireOrRenew("expiry", java.time.Duration.ofMinutes(10)));
            assertTrue(there.tryAcquireOrRenew("prune", java.time.Duration.ofMinutes(10)), "each job has its own lease");
            here.release("expiry");
            assertTrue(there.tryAcquireOrRenew("expiry", java.time.Duration.ofMinutes(10)));
        } finally { other.close(); }
    }

    @Test void findsOnlinePlayersWithEventsFromAnotherServer() throws Exception {
        var other = new AuctionDatabase(folder.toFile(), config(), Logger.getAnonymousLogger()); other.init();
        try {
            other.addEvent(alice, "SOLD", "Item", 10, 1);
            assertEquals(Set.of(alice), db.playersWithEvents(List.of(alice, bob)));
            assertTrue(db.playersWithEvents(List.of(bob)).isEmpty());
        } finally { other.close(); }
    }

    // Schema upgrades with rows in flight, on every dialect: back to an older shape, fill it, reopen twice.
    void dropIndex(String name, String table) throws SQLException { sql("DROP INDEX " + name); }
    void downgradeTo(int version) throws SQLException {
        db.close();
        if (version < 9) {
            dropIndex("idx_ra_listings_top_bidder", "ra_listings");
            sql("ALTER TABLE ra_bids DROP COLUMN profile_id"); sql("ALTER TABLE ra_events DROP COLUMN profile_id");
        }
        if (version < 8) {
            sql("ALTER TABLE ra_listings DROP COLUMN seller_profile"); sql("ALTER TABLE ra_listings DROP COLUMN bidder_profile");
            sql("ALTER TABLE ra_collection DROP COLUMN profile_id"); sql("ALTER TABLE ra_operations DROP COLUMN profile_id");
        }
        if (version < 7) {
            dropIndex("idx_ra_listings_price_key", "ra_listings");
            sql("ALTER TABLE ra_listings DROP COLUMN price_key"); sql("ALTER TABLE ra_listings DROP COLUMN quantity");
            sql("ALTER TABLE ra_operations DROP COLUMN raise_paid");
        }
        if (version < 4) {
            dropIndex("idx_ra_listings_status_currency_sort", "ra_listings");
            dropIndex("idx_ra_listings_status_category_currency_sort", "ra_listings");
            sql("ALTER TABLE ra_listings DROP COLUMN sort_price");
        }
        if (version < 3) {
            dropIndex("idx_ra_listings_status_currency_price", "ra_listings");
            dropIndex("idx_ra_listings_status_category_currency_price", "ra_listings");
            for (String table : List.of("ra_listings", "ra_operations", "ra_events")) sql("ALTER TABLE " + table + " DROP COLUMN currency");
        }
        sql("UPDATE ra_schema_version SET version=? WHERE id=1", version);
    }
    int schemaVersion() throws SQLException {
        try (var c = connection(); var s = c.createStatement(); var rs = s.executeQuery("SELECT version FROM ra_schema_version WHERE id=1")) {
            assertTrue(rs.next()); return rs.getInt(1);
        }
    }

    @Test void versionTwoRowsBecomeMoneyAndKeepTheirAmounts() throws Exception {
        downgradeTo(2);
        UUID bin = UUID.randomUUID(), auction = UUID.randomUUID(), sold = UUID.randomUUID(), payout = UUID.randomUUID(), held = UUID.randomUUID();
        long now = System.currentTimeMillis();
        String listing = "INSERT INTO ra_listings (id,seller_id,seller_name,item_data,display_name,category,type,price,current_bid,"
                + "top_bidder_id,top_bidder_name,bid_count,created_at,expires_at,status) VALUES (?,?,'Seller','AQID','Old item','misc',?,?,?,?,?,?,?,?,?)";
        sql(listing, bin, seller, "BIN", 12.345, null, null, null, 0, now, now + 600_000, "ACTIVE");
        sql(listing, auction, seller, "AUCTION", 10, 20.5, alice, "Alice", 1, now, now + 600_000, "ACTIVE");
        sql(listing, sold, seller, "BIN", 9.99, null, null, null, 0, now, now, "SOLD");
        String operation = "INSERT INTO ra_operations (id,kind,state,listing_id,player_id,player_name,amount,expiry,created_at,updated_at,worker,note)"
                + " VALUES (?,?,?,?,?,?,?,0,?,?,?,?)";
        sql(operation, payout, "PAYOUT", "READY", sold, seller, "Seller", 9.99, now, 0, null, "SOLD");
        sql(operation, held, "BID", "APPLYING", auction, alice, "Alice", 20.5, now, now, "gone", "");
        sql("INSERT INTO ra_events (player_id,type,item,amount,created_at) VALUES (?,'SOLD','Old item',9.99,?)", seller, now);

        for (int reopen = 0; reopen < 2; reopen++) {
            open();
            assertEquals(AuctionDatabase.SCHEMA_VERSION, schemaVersion());
            Listing listed = db.getListing(bin).orElseThrow();
            assertEquals("money", listed.currency()); assertEquals(12.345, listed.price());
            Listing bids = db.getListing(auction).orElseThrow();
            assertEquals("money", bids.currency()); assertEquals(20.5, bids.currentBid()); assertEquals(alice, bids.topBidderId()); assertEquals(1, bids.bidCount());
            var owed = tx.get(payout);
            assertEquals(READY, owed.state()); assertEquals("money", owed.currency()); assertEquals(9.99, owed.amount());
            var applying = tx.get(held);
            assertEquals(APPLYING, applying.state()); assertEquals("money", applying.currency()); assertEquals(20.5, applying.amount());
            var event = db.peekEvents(seller).values().iterator().next();
            assertEquals("money", event.currency()); assertEquals(9.99, event.amount());
            assertEquals(1, db.peekEvents(seller).size());
            if (reopen == 0) db.close();
        }
        complete(tx.get(payout), true);
        assertEquals(DONE, tx.get(payout).state());
    }

    // Price sorts order an auction with bids by its current bid, not its starting price.
    java.util.List<UUID> byPrice(SortOrder sort) throws SQLException {
        return db.browse(new ListingQuery(null, null, null, null, sort), 0, 50)
                .rows().stream().map(Listing::id).toList();
    }

    @Test void priceSortUsesTheCurrentBid() throws Exception {
        var cheapStart = seedIn(ListingType.AUCTION, "money", 1);
        var bin = seedIn(ListingType.BIN, "money", 50);
        complete(bid(cheapStart, alice, 1000), true);
        assertEquals(List.of(bin.id(), cheapStart.id()), byPrice(SortOrder.PRICE_LOW));
        assertEquals(List.of(cheapStart.id(), bin.id()), byPrice(SortOrder.PRICE_HIGH));
        var noBids = seedIn(ListingType.AUCTION, "money", 10);
        assertEquals(List.of(noBids.id(), bin.id(), cheapStart.id()), byPrice(SortOrder.PRICE_LOW),
                "an auction without bids sorts by its starting bid");
    }

    @Test void versionThreeRowsGetASortPrice() throws Exception {
        downgradeTo(3);
        long now = System.currentTimeMillis();
        UUID bin = UUID.randomUUID(), auction = UUID.randomUUID();
        String listing = "INSERT INTO ra_listings (id,seller_id,seller_name,item_data,display_name,category,type,price,current_bid,"
                + "top_bidder_id,top_bidder_name,bid_count,created_at,expires_at,status) VALUES (?,?,'Seller','AQID','Old item','misc',?,?,?,?,?,?,?,?,'ACTIVE')";
        sql(listing, bin, seller, "BIN", 50, 0, null, null, 0, now, now + 600_000);
        sql(listing, auction, seller, "AUCTION", 1, 500, alice, "Alice", 1, now, now + 600_000);
        open();
        assertEquals(AuctionDatabase.SCHEMA_VERSION, schemaVersion());
        assertEquals(List.of(bin, auction), byPrice(SortOrder.PRICE_LOW));
    }

    @Test void endedListingsLeaveBrowseBeforeTheSweep() throws Exception {
        var ended = seed(ListingType.BIN); var live = seed(ListingType.BIN);
        expireNow(ended);
        assertEquals(List.of(live.id()), byPrice(SortOrder.NEWEST));
        assertEquals(ListingStatus.ACTIVE, current(ended).status(), "still waiting for the sweep");
    }

    @Test void endedListingsAreRefusedAsEnded() throws Exception {
        var bin = seed(ListingType.BIN); var auction = seed(ListingType.AUCTION);
        expireNow(bin); expireNow(auction);
        var buy = assertThrows(AuctionTransactions.Rejected.class, () -> tx.reserveBuy(bin.id(), alice, "Alice", 100, worker));
        assertEquals("ended", buy.key);
        var bidding = assertThrows(AuctionTransactions.Rejected.class, () -> bid(auction, alice, 200));
        assertEquals("ended", bidding.key);
        assertEquals(0, count("ra_operation_locks"));
    }

    @Test void expirySweepReadsInBatches() throws Exception {
        for (int i = 0; i < 5; i++) expireNow(seed(ListingType.BIN));
        long now = System.currentTimeMillis();
        var first = db.dueExpirations(now, 3);
        assertEquals(3, first.size());
        var last = first.getLast();
        var rest = db.dueExpirations(now, last.expiresAt(), last.id().toString(), 3);
        assertEquals(2, rest.size(), "the next batch starts after the last one read");
        var seen = first.stream().map(Listing::id).toList();
        assertTrue(rest.stream().map(Listing::id).noneMatch(seen::contains));
    }

    @Test void missingSortPricesAreFilledIn() throws Exception {
        var auction = seedIn(ListingType.AUCTION, "money", 1); var bin = seedIn(ListingType.BIN, "money", 50);
        complete(bid(auction, alice, 500), true);
        sql("UPDATE ra_listings SET sort_price=NULL");
        db.fillMissingSortPrices();
        assertEquals(List.of(bin.id(), auction.id()), byPrice(SortOrder.PRICE_LOW));
    }

    @Test void heldSalesTellTheSellerWhenTheySellNotWhenCollected() throws Exception {
        tx.announceHeldSales(() -> true);
        var l = seed(ListingType.BIN); complete(tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation(), true);
        var events = db.peekEvents(seller).values();
        assertEquals(List.of(OfflineEvent.SOLD_WAITING), events.stream().map(OfflineEvent::type).toList());
        assertEquals(100, events.iterator().next().amount());
        db.deleteEvents(List.copyOf(db.peekEvents(seller).keySet()));
        complete(tx.unclaimedEarnings(seller, null).getFirst(), true);
        assertTrue(db.peekEvents(seller).isEmpty(), "collecting is not a second sale notice");
    }

    @Test void wonAuctionWithHeldEarningsTellsTheSeller() throws Exception {
        tx.announceHeldSales(() -> true);
        var l = seed(ListingType.AUCTION); complete(bid(l, alice, 150), true);
        expireNow(l);
        assertTrue(tx.expire(l.id()));
        assertEquals(List.of(OfflineEvent.SOLD_WAITING),
                db.peekEvents(seller).values().stream().map(OfflineEvent::type).toList());
    }

    @Test void automaticPayoutsStillAnnounceOnPayment() throws Exception {
        var l = seed(ListingType.BIN); complete(tx.reserveBuy(l.id(), alice, "Alice", 100, worker).operation(), true);
        assertTrue(db.peekEvents(seller).isEmpty(), "nothing until the money moves");
        complete(payout(), true);
        assertEquals(List.of(OfflineEvent.SOLD), db.peekEvents(seller).values().stream().map(OfflineEvent::type).toList());
    }

    // -- A leader raising their own bid

    AuctionTransactions.Operation raise(Listing l, double amount, double agreed) throws SQLException {
        return tx.reserveBid(l.id(), alice, "Alice", null, amount, agreed, 2, previous -> 10, 0, worker).operation();
    }
    List<AuctionTransactions.Operation> payouts() throws SQLException {
        return tx.pending(50).stream().filter(o -> o.kind() == AuctionTransactions.Kind.PAYOUT).toList();
    }

    @Test void raisingYourOwnBidPaysTheDifferenceAndRefundsNothing() throws Exception {
        var l = seed(ListingType.AUCTION); complete(bid(l, alice, 100), true);
        var raise = raise(l, 150, 50);
        assertEquals(150, raise.amount()); assertEquals(50, raise.charge());
        assertEquals(50, tx.get(raise.id()).charge(), "read back from the database");
        complete(raise, true);
        assertEquals(150, current(l).currentBid()); assertEquals(alice, current(l).topBidderId());
        assertEquals(2, current(l).bidCount()); assertTrue(payouts().isEmpty());
        assertEquals(0, count("ra_operation_locks"));
    }

    @Test void outbiddingARaisedBidRefundsAllOfIt() throws Exception {
        var l = seed(ListingType.AUCTION); complete(bid(l, alice, 100), true);
        complete(raise(l, 150, 50), true); complete(raise(l, 200, 50), true);
        var next = bid(l, bob, 210); assertEquals(210, next.charge()); complete(next, true);
        assertEquals(1, payouts().size());
        assertEquals(alice, payouts().getFirst().player()); assertEquals(200, payouts().getFirst().amount());
    }

    @Test void takingDownARaisedAuctionRefundsAllOfIt() throws Exception {
        var l = seed(ListingType.AUCTION); complete(bid(l, alice, 100), true); complete(raise(l, 150, 50), true);
        tx.remove(l.id(), false);
        assertEquals(1, payouts().size());
        assertEquals(alice, payouts().getFirst().player()); assertEquals(150, payouts().getFirst().amount());
    }

    @Test void aRaisedAuctionPaysTheSellerTheWholeBid() throws Exception {
        var l = seed(ListingType.AUCTION); complete(bid(l, alice, 100), true); complete(raise(l, 150, 50), true);
        expireNow(l); assertTrue(tx.expire(l.id()));
        assertEquals(1, payouts().size());
        assertEquals(seller, payouts().getFirst().player()); assertEquals(150, payouts().getFirst().amount());
    }

    @Test void aRefusedRaiseLeavesTheEarlierBidAsItWas() throws Exception {
        var l = seed(ListingType.AUCTION); complete(bid(l, alice, 100), true); complete(raise(l, 150, 50), false);
        assertEquals(100, current(l).currentBid()); assertEquals(1, current(l).bidCount());
        assertEquals(1, count("ra_bids")); assertTrue(payouts().isEmpty()); assertEquals(0, count("ra_operation_locks"));
        complete(bid(l, bob, 110), true);
        assertEquals(100, payouts().getFirst().amount());
    }

    @Test void aPaidRaiseFinishesOnceAfterARestart() throws Exception {
        var l = seed(ListingType.AUCTION); complete(bid(l, alice, 100), true);
        var raise = raise(l, 150, 50);
        assertTrue(tx.begin(raise.id(), worker)); tx.acknowledge(raise.id(), true); restart();
        tx.finish(raise.id()); tx.finish(raise.id());
        assertEquals(150, current(l).currentBid()); assertEquals(2, current(l).bidCount()); assertTrue(payouts().isEmpty());
    }

    @Test void aRaiseHeldByACrashKeepsTheAuctionAndTheFirstBid() throws Exception {
        var l = seed(ListingType.AUCTION); complete(bid(l, alice, 100), true);
        var raise = raise(l, 150, 50); assertTrue(tx.begin(raise.id(), worker)); restart();
        assertEquals(APPLYING, tx.get(raise.id()).state()); assertEquals(50, tx.get(raise.id()).charge());
        assertThrows(AuctionTransactions.Rejected.class, () -> bid(l, bob, 500));
        expireNow(l); assertFalse(tx.expire(l.id()));
        assertEquals(100, current(l).currentBid()); assertTrue(payouts().isEmpty());
    }

    @Test void aRaiseIsRefusedWhenSomeoneElseLeadsMeanwhile() throws Exception {
        var l = seed(ListingType.AUCTION); complete(bid(l, alice, 100), true); complete(bid(l, bob, 110), true);
        var refused = assertThrows(AuctionTransactions.Rejected.class, () -> raise(l, 150, 50));
        assertEquals("outbid-meanwhile", refused.key);
        assertEquals(0, count("ra_operation_locks")); assertEquals(bob, current(l).topBidderId());
        assertEquals(150, raise(l, 150, 150).charge(), "agreeing to the whole bid is fine");
    }

    @Test void aRaiseCostsLessWhenTheirOwnBidWentUpMeanwhile() throws Exception {
        var l = seed(ListingType.AUCTION); complete(bid(l, alice, 100), true); complete(raise(l, 150, 50), true);
        assertEquals(50, raise(l, 200, 100).charge());
    }

    @Test void aDifferenceTheCurrencyCannotMoveIsPaidInFullAndRefunded() throws Exception {
        var l = seed(ListingType.AUCTION); complete(bid(l, alice, 100.555), true);
        assertEquals("outbid-meanwhile", assertThrows(AuctionTransactions.Rejected.class, () -> raise(l, 150, 49.45)).key);
        var full = raise(l, 150, 150); assertNull(full.raise()); assertEquals(150, full.charge());
        complete(full, true);
        assertEquals(alice, payouts().getFirst().player()); assertEquals(100.555, payouts().getFirst().amount());
    }

    @Test void theDifferenceIsExact() throws Exception {
        var l = seedIn(ListingType.AUCTION, "money", 0.1); complete(bid(l, alice, 100.1), true);
        assertEquals(50.2, raise(l, 150.3, 50.2).charge());
    }

    @Test void aBidFromBeforeRaisesStillRefundsTheOneBeforeIt() throws Exception {
        var l = seed(ListingType.AUCTION); complete(bid(l, alice, 100), true);
        var old = bid(l, alice, 150); assertTrue(tx.begin(old.id(), worker)); tx.acknowledge(old.id(), true);
        downgradeTo(6); open();
        assertEquals(AuctionDatabase.SCHEMA_VERSION, schemaVersion());
        assertNull(tx.get(old.id()).raise()); assertEquals(150, tx.get(old.id()).charge());
        tx.finish(old.id());
        assertEquals(1, payouts().size()); assertEquals(100, payouts().getFirst().amount());
    }

    // -- What open menus and price hints read

    @Test void bidHistoryIsNewestFirstAndLimited() throws Exception {
        var l = seed(ListingType.AUCTION); var quiet = seed(ListingType.AUCTION);
        complete(bid(l, alice, 100), true); complete(bid(l, bob, 110), true); complete(bid(l, alice, 120), true);
        var bids = db.recentBids(List.of(l.id(), quiet.id()), 2);
        assertEquals(Set.of(l.id()), bids.keySet());
        assertEquals(List.of(120d, 110d), bids.get(l.id()).stream().map(PlacedBid::amount).toList());
        assertEquals(alice, bids.get(l.id()).getFirst().bidderId());
    }

    @Test void bidStatesFollowTheListing() throws Exception {
        var l = seed(ListingType.AUCTION); var bin = seed(ListingType.BIN);
        assertSame(l, l.with(null));
        complete(bid(l, alice, 100), true);
        var states = db.bidStates(List.of(l.id(), bin.id(), UUID.randomUUID()));
        assertEquals(Set.of(l.id(), bin.id()), states.keySet());
        Listing fresh = l.with(states.get(l.id()));
        assertEquals(100, fresh.currentBid()); assertEquals(alice, fresh.topBidderId()); assertTrue(fresh.isOpen());
        assertSame(fresh, fresh.with(states.get(l.id())), "nothing changed");
        assertTrue(db.bidStates(List.of()).isEmpty());
        complete(tx.reserveBuy(bin.id(), bob, "Bob", 100, worker).operation(), true);
        assertFalse(bin.with(db.bidStates(List.of(bin.id())).get(bin.id())).isOpen());
    }

    Listing priced(ListingType type, String currency, double price, String key, int quantity) throws SQLException {
        Listing l = new Listing(UUID.randomUUID(), seller, "Seller", bytes, "Test item", "misc", null, type, price,
                System.currentTimeMillis(), System.currentTimeMillis() + 600_000, ListingStatus.ACTIVE, 0, null, null, 0, "", currency, key, quantity);
        try (var c = connection()) { AuctionDatabase.insertListing(c, l, ListingStatus.ACTIVE); }
        return l;
    }

    @Test void pricesArePerItemAndPerCurrency() throws Exception {
        assertEquals(ItemPrices.NONE, db.prices("diamond", "money"));
        priced(ListingType.BIN, "money", 640, "diamond", 64); var single = priced(ListingType.BIN, "money", 12, "diamond", 1);
        priced(ListingType.BIN, "money", 1, "dirt", 1); priced(ListingType.BIN, "tokens", 2, "diamond", 1);
        priced(ListingType.BIN, "money", 1, "", 1); priced(ListingType.AUCTION, "money", 1, "diamond", 1);
        expireNow(priced(ListingType.BIN, "money", 3, "diamond", 1));
        var prices = db.prices("diamond", "money");
        assertEquals(10, prices.lowest().orElseThrow()); assertTrue(prices.lastSold().isEmpty());
        complete(tx.reserveBuy(single.id(), alice, "Alice", 12, worker).operation(), true);
        assertEquals(12, db.prices("diamond", "money").lastSold().orElseThrow());
        var auction = priced(ListingType.AUCTION, "money", 10, "diamond", 4);
        complete(bid(auction, alice, 100), true); expireNow(auction); assertTrue(tx.expire(auction.id()));
        sql("UPDATE ra_listings SET sold_at=sold_at+1000 WHERE id=?", auction.id());
        prices = db.prices("diamond", "money");
        assertEquals(25, prices.lastSold().orElseThrow(), "the winning bid, per item");
        assertTrue(prices.lastSoldAt() > 0);
        assertEquals(ItemPrices.NONE, db.prices("", "money")); assertEquals(ItemPrices.NONE, db.prices(null, "money"));
    }

    @Test void priceKeysOfOldListingsAreFilledInOnce() throws Exception {
        int amount = com.mystipixel.royalauctions.search.PriceKeyBackfill.BATCH_SIZE + 3;
        for (int i = 0; i < amount; i++) seed(ListingType.BIN);
        var sold = seed(ListingType.BIN); complete(tx.reserveBuy(sold.id(), alice, "Alice", 100, worker).operation(), true);
        var cancelled = seed(ListingType.BIN); tx.cancel(cancelled.id(), seller);
        var known = priced(ListingType.BIN, "money", 5, "known", 1);
        sql("UPDATE ra_listings SET item_data='not base64!' WHERE id=?", seed(ListingType.BIN).id());
        var reads = new AtomicInteger(); var finished = new AtomicInteger();
        var backfill = new com.mystipixel.royalauctions.search.PriceKeyBackfill(db, data -> {
            if (reads.getAndIncrement() == 0) throw new IllegalStateException("unreadable");
            return new PriceKey("diamond", 2);
        }, Runnable::run, Runnable::run, () -> false, finished::incrementAndGet, Logger.getAnonymousLogger());
        backfill.start();
        assertEquals(1, finished.get());
        assertEquals(amount + 1, reads.get(), "active and sold, not cancelled or known");
        assertEquals(50, db.prices("diamond", "money").lowest().orElseThrow());
        assertEquals("known", current(known).priceKey());
        backfill.start();
        assertEquals(amount + 1, reads.get()); assertEquals(2, finished.get());
        assertTrue(db.listingsWithoutPriceKey().isEmpty(), "unreadable ones are not tried again");
    }

    @Test void sellerAndPriceFiltersUseTheShownPrice() throws Exception {
        var cheap = seedIn(ListingType.BIN, "money", 10); var auction = seedIn(ListingType.AUCTION, "money", 5);
        complete(bid(auction, alice, 500), true);
        java.util.function.Function<String, List<UUID>> search = text -> {
            try {
                return db.browse(com.mystipixel.royalauctions.search.SearchRequest.parse(text, new com.mystipixel.royalauctions.search.SearchTerms())
                        .query(null, null, null, SortOrder.PRICE_LOW), 0, 50).rows().stream().map(Listing::id).toList();
            } catch (SQLException e) { throw new IllegalStateException(e); }
        };
        assertEquals(List.of(cheap.id(), auction.id()), search.apply("seller:sELLER"));
        assertEquals(List.of(), search.apply("seller:Sell"));
        assertEquals(List.of(auction.id()), search.apply("min:0.5k"));
        assertEquals(List.of(cheap.id()), search.apply("test max:10"));
        assertEquals(List.of(cheap.id(), auction.id()), search.apply("min:10 max:500 item"));
        assertEquals(List.of(), search.apply("max:cheap"));
        assertEquals(List.of(), search.apply("seller:' OR 1=1 --"));
    }

    // -- What belongs to a profile

    final UUID apple = UUID.randomUUID(), berry = UUID.randomUUID();

    AuctionTransactions.Operation bidOn(Listing l, UUID bidder, UUID profile, double amount, double agreed) throws SQLException {
        return tx.reserveBid(l.id(), bidder, "Bidder", profile, amount, agreed, 2, previous -> 10, 60_000, worker).operation();
    }
    /** Listed by the seller on {@code profile}, through the journal. */
    Listing listOn(UUID profile, ListingType type) throws SQLException {
        var captured = tx.reserveCapture(seller, "Seller", profile, bytes, worker).operation(); complete(captured, true);
        var l = new Listing(UUID.randomUUID(), seller, "Seller", bytes, "Test item", "misc", null, type, 100, System.currentTimeMillis(),
                System.currentTimeMillis() + 600_000, ListingStatus.ACTIVE, 0, null, null, 0, null, "money", null, 0, profile, null);
        complete(tx.reserveCreate(l, captured.collection(), 0, -1, worker).operation(), true);
        return current(l);
    }
    static Map<UUID, UUID> on(Object... playersAndProfiles) {
        Map<UUID, UUID> out = new HashMap<>();
        for (int i = 0; i < playersAndProfiles.length; i += 2) out.put((UUID) playersAndProfiles[i], (UUID) playersAndProfiles[i + 1]);
        return out;
    }

    @Test void aPurchaseBelongsToTheProfileThatBoughtAndTheMoneyToTheOneThatListed() throws Exception {
        var l = listOn(apple, ListingType.BIN);
        assertEquals(apple, l.sellerProfile());
        complete(tx.reserveBuy(l.id(), alice, "Alice", berry, 100, worker).operation(), true);
        assertTrue(db.collectionItems(alice, apple).isEmpty()); assertEquals(0, db.countCollectionItems(alice, apple));
        assertEquals(1, db.collectionItems(alice, berry).size()); assertEquals(1, db.countCollectionItems(alice, berry));
        UUID item = db.collectionItems(alice, berry).getFirst().id();
        var refused = assertThrows(AuctionTransactions.Rejected.class, () -> tx.reserveClaim(item, alice, "Alice", apple, worker));
        assertEquals("other-profile", refused.key); assertEquals(0, count("ra_operation_locks"));
        // nor can it be listed again from there
        var again = new Listing(UUID.randomUUID(), alice, "Alice", bytes, "Test item", "misc", null, ListingType.BIN, 100, 0,
                System.currentTimeMillis() + 600_000, ListingStatus.DRAFT, 0, null, null, 0, null, "money", null, 0, apple, null);
        assertThrows(AuctionTransactions.Rejected.class, () -> tx.reserveCreate(again, item, 0, -1, worker));
        assertTrue(tx.unclaimedEarnings(seller, berry).isEmpty()); assertEquals(1, tx.unclaimedEarnings(seller, apple).size());
        assertTrue(tx.recoverable(50, false, on(seller, berry)).isEmpty());
        assertEquals(1, tx.recoverable(50, false, on(seller, apple)).size());
        assertEquals(Map.of(berry, new AuctionTransactions.Waiting(1, Map.of())), tx.waitingElsewhere(alice, apple));
        assertEquals(Map.of(apple, new AuctionTransactions.Waiting(0, Map.of("money", 100d))), tx.waitingElsewhere(seller, berry));
        assertTrue(tx.waitingElsewhere(seller, apple).isEmpty());
        complete(tx.reserveClaim(item, alice, "Alice", berry, worker).operation(), true);
        assertTrue(db.collectionItems(alice, berry).isEmpty());
    }

    @Test void refundsAndReturnsGoBackToTheirProfile() throws Exception {
        var outbid = listOn(apple, ListingType.AUCTION);
        complete(bidOn(outbid, alice, berry, 100, 100), true);
        assertEquals(berry, current(outbid).bidderProfile());
        complete(bidOn(outbid, bob, null, 120, 120), true);
        assertEquals(List.of(OfflineEvent.OUTBID_WAITING), db.peekEvents(alice).values().stream().map(OfflineEvent::type).toList());
        complete(payout(), true); assertEquals(1, db.peekEvents(alice).size(), "told once");
        assertNull(current(outbid).bidderProfile());
        tx.remove(outbid.id(), true);
        assertEquals(1, db.collectionItems(seller, apple).size()); assertTrue(db.collectionItems(seller, berry).isEmpty());
        assertNull(tx.pending(50).stream().filter(o -> o.player().equals(bob)).findFirst().orElseThrow().profile());

        var expired = listOn(berry, ListingType.BIN); expireNow(expired); assertTrue(tx.expire(expired.id()));
        var cancelled = listOn(berry, ListingType.BIN); tx.cancel(cancelled.id(), seller);
        assertEquals(2, db.collectionItems(seller, berry).size());
        var won = listOn(berry, ListingType.AUCTION);
        complete(bidOn(won, alice, apple, 100, 100), true); expireNow(won); tx.expire(won.id());
        assertEquals(1, db.collectionItems(alice, apple).size()); assertTrue(db.collectionItems(alice, berry).isEmpty());
        assertEquals(1, tx.unclaimedEarnings(seller, berry).size());
    }

    @Test void onlyTheProfileThatLeadsRaisesForTheDifference() throws Exception {
        var l = listOn(apple, ListingType.AUCTION);
        complete(bidOn(l, alice, apple, 100, 100), true);
        assertEquals(50, bidOn(seedAuctionLedBy(alice, apple), alice, apple, 150, 50).charge());
        assertThrows(AuctionTransactions.Rejected.class, () -> bidOn(l, alice, berry, 150, 50));
        var whole = bidOn(l, alice, berry, 150, 150);
        assertNull(whole.raise()); assertEquals(150, whole.charge()); complete(whole, true);
        assertEquals(berry, current(l).bidderProfile());
        assertEquals(100, payout().amount()); assertEquals(apple, payout().profile());
        complete(bidOn(l, bob, null, 200, 200), true); // still refunds berry
        assertEquals(Set.of(apple, berry), payouts().stream().map(AuctionTransactions.Operation::profile).collect(java.util.stream.Collectors.toSet()));
    }
    Listing seedAuctionLedBy(UUID bidder, UUID profile) throws SQLException {
        var l = listOn(null, ListingType.AUCTION); complete(bidOn(l, bidder, profile, 100, 100), true); return l;
    }

    @Test void whatBelongsToAProfileIsNotHandedOutWithoutProfiles() throws Exception {
        var l = seedAuctionLedBy(alice, apple);
        assertThrows(AuctionTransactions.Rejected.class, () -> bidOn(l, alice, null, 150, 50));
        var sold = listOn(apple, ListingType.BIN); complete(tx.reserveBuy(sold.id(), alice, "Alice", apple, 100, worker).operation(), true);
        assertTrue(db.collectionItems(alice, null).isEmpty()); assertTrue(tx.unclaimedEarnings(seller, null).isEmpty());
        assertTrue(tx.recoverable(50, false, null).isEmpty()); assertTrue(tx.recoverable(50, false, Map.of()).isEmpty());
        UUID item = db.collectionItems(alice, apple).getFirst().id();
        assertThrows(AuctionTransactions.Rejected.class, () -> tx.reserveClaim(item, alice, "Alice", null, worker));
    }

    /** Alice bought one and leads two auctions, bob's higher bid on the last is under way and an item of the seller is stored. */
    record Old(Listing sold, Listing led, Listing open, AuctionTransactions.Operation stored, AuctionTransactions.Operation interrupted) { }
    Old old() throws Exception {
        var sold = seed(ListingType.BIN); var led = seed(ListingType.AUCTION); var open = seed(ListingType.AUCTION); var stored = capture();
        complete(tx.reserveBuy(sold.id(), alice, "Alice", 100, worker).operation(), true);
        complete(bid(led, alice, 100), true); complete(bid(open, alice, 100), true);
        var interrupted = bid(open, bob, 200); assertTrue(tx.begin(interrupted.id(), worker)); tx.acknowledge(interrupted.id(), true);
        return new Old(sold, led, open, stored, interrupted);
    }

    @Test void whatIsOlderThanProfilesGoesToOneOfThemAsAWhole() throws Exception {
        var old = old();
        downgradeTo(6); open();
        assertEquals(AuctionDatabase.SCHEMA_VERSION, schemaVersion());
        assertTrue(db.collectionItems(alice, apple).isEmpty()); assertTrue(tx.unclaimedEarnings(seller, apple).isEmpty());
        assertEquals(1, tx.waitingElsewhere(alice, apple).get(null).items());
        assertEquals(Set.of(alice, seller, bob), Set.copyOf(withoutProfile()));
        for (int repeat = 0; repeat < 2; repeat++) {
            move(alice, null, alice, apple, null); move(seller, null, seller, berry, null); move(bob, null, bob, apple, null);
        }
        assertTrue(withoutProfile().isEmpty());
        assertEquals(1, db.collectionItems(alice, apple).size()); assertEquals(1, tx.unclaimedEarnings(seller, berry).size());
        assertEquals(new AuctionDatabase.HubCounts(2, 2, 0), db.hubCounts(alice, apple));
        assertEquals(new AuctionDatabase.HubCounts(0, 0, 2), db.hubCounts(seller, berry));
        tx.finish(old.interrupted.id()); // its refund goes to a leader who moved meanwhile
        assertEquals(apple, current(old.open).bidderProfile());
        assertEquals(List.of(100d), tx.recoverable(50, false, on(alice, apple)).stream().map(AuctionTransactions.Operation::amount).toList());
        complete(tx.reserveClaim(old.stored.collection(), seller, "Seller", berry, worker).operation(), true);
        complete(bidOn(old.led, alice, apple, 150, 50), true);
        assertEquals(150, current(old.led).currentBid());
    }

    @Test void theProfileOfALeadingBidIsFilledInFromVersionEight() throws Exception {
        var l = listOn(berry, ListingType.AUCTION); complete(bidOn(l, alice, apple, 100, 100), true);
        db.addEvent(alice, "SOLD", "Item", 10, 1);
        downgradeTo(8); open();
        assertEquals(List.of(l.id()), db.activeListingsBidOnBy(alice, apple).stream().map(Listing::id).toList());
        assertTrue(db.activeListingsBidOnBy(alice, berry).isEmpty());
        assertNull(db.peekEvents(alice).values().iterator().next().profile());
    }

    @Test void theLimitCountsOneProfile() throws Exception {
        listOn(apple, ListingType.BIN); listOn(null, ListingType.BIN);
        assertThrows(AuctionTransactions.Rejected.class, () -> list(apple, 1));
        list(berry, 1);
        assertThrows(AuctionTransactions.Rejected.class, () -> list(null, 1));
        list(apple, 2);
        assertEquals(4, db.countActiveBySeller(seller));
    }
    void list(UUID profile, int limit) throws SQLException {
        var captured = tx.reserveCapture(seller, "Seller", profile, bytes, worker).operation(); complete(captured, true);
        var l = new Listing(UUID.randomUUID(), seller, "Seller", bytes, "Test item", "misc", null, ListingType.BIN, 100, System.currentTimeMillis(),
                System.currentTimeMillis() + 600_000, ListingStatus.ACTIVE, 0, null, null, 0, null, "money", null, 0, profile, null);
        complete(tx.reserveCreate(l, captured.collection(), 0, limit, worker).operation(), true);
    }
    void move(UUID from, UUID profile, UUID to, UUID target, String name) throws SQLException {
        db.tx().inTransaction(c -> { tx.move(c.connection(), from, profile, to, target, name); return null; });
    }
    List<UUID> withoutProfile() throws SQLException {
        try (var c = connection()) { return tx.withoutProfile(c, 10); }
    }
    AuctionTransactions.Deleted delete(UUID player, UUID profile) throws SQLException {
        return db.tx().inTransaction(c -> tx.delete(c.connection(), player, profile));
    }

    @Test void coopMembersOnDifferentProfilesDoNotLoseTheirPlace() throws Exception {
        var l = listOn(apple, ListingType.BIN);
        complete(tx.reserveBuy(l.id(), alice, "Alice", berry, 100, worker).operation(), true);
        // the seller's money is for apple, which only bob is on: it may come back here, and the caller asks again
        for (var o : tx.recoverable(50, false, on(seller, berry, bob, apple)))
            assertFalse(AuctionTransactions.reaches(on(seller, berry, bob, apple).get(o.player()), o.profile()));
    }

    @Test void aCoopMemberWhoIsPaidOutTakesEverythingAlong() throws Exception {
        var sold = listOn(apple, ListingType.BIN); complete(tx.reserveBuy(sold.id(), alice, "Alice", apple, 100, worker).operation(), true);
        var listed = listOn(apple, ListingType.BIN); var led = listOn(null, ListingType.AUCTION);
        complete(bidOn(led, alice, apple, 100, 100), true);
        for (int repeat = 0; repeat < 2; repeat++) { tx.moveProfile(seller, apple, berry); tx.moveProfile(alice, apple, berry); }
        assertEquals(berry, current(listed).sellerProfile()); assertEquals(berry, current(led).bidderProfile());
        assertEquals(1, db.collectionItems(alice, berry).size()); assertEquals(1, tx.unclaimedEarnings(seller, berry).size());
        assertTrue(db.collectionItems(alice, apple).isEmpty()); assertTrue(tx.unclaimedEarnings(seller, apple).isEmpty());
    }

    @Test void aBidUnderWayFollowsAPaidOutMember() throws Exception {
        var l = listOn(null, ListingType.AUCTION); var o = bidOn(l, alice, apple, 100, 100);
        assertTrue(tx.begin(o.id(), worker)); tx.moveProfile(alice, apple, berry); tx.acknowledge(o.id(), true); tx.finish(o.id());
        assertEquals(berry, current(l).bidderProfile());
    }

    @Test void aCoopThatKeepsAMembersThingsGetsThemAll() throws Exception {
        var sold = listOn(apple, ListingType.BIN); complete(tx.reserveBuy(sold.id(), alice, "Alice", apple, 100, worker).operation(), true);
        var other = listOn(berry, ListingType.BIN); var listed = listOn(apple, ListingType.BIN); var led = listOn(null, ListingType.AUCTION);
        complete(bidOn(led, alice, apple, 100, 100), true);
        for (int repeat = 0; repeat < 2; repeat++) { move(seller, apple, bob, apple, "Bob"); move(alice, apple, bob, apple, "Bob"); }
        assertEquals(1, db.collectionItems(bob, apple).size()); assertTrue(db.collectionItems(alice, apple).isEmpty());
        assertEquals(1, tx.unclaimedEarnings(bob, apple).size()); assertTrue(tx.unclaimedEarnings(seller, apple).isEmpty());
        assertEquals(bob, current(listed).sellerId()); assertEquals("Bob", current(listed).sellerName());
        assertEquals(List.of(led.id()), db.activeListingsBidOnBy(bob, apple).stream().map(Listing::id).toList());
        assertEquals(new AuctionDatabase.HubCounts(1, 1, 1), db.hubCounts(bob, apple));
        assertEquals(bob, current(led).topBidderId()); assertEquals(seller, current(other).sellerId());
    }

    @Test void anItemBeingHandedOutIsNotLeftForTheNewOwner() throws Exception {
        var l = listOn(null, ListingType.BIN); complete(tx.reserveBuy(l.id(), alice, "Alice", apple, 100, worker).operation(), true);
        UUID item = db.collectionItems(alice, apple).getFirst().id();
        var claim = tx.reserveClaim(item, alice, "Alice", apple, worker).operation();
        assertTrue(tx.begin(claim.id(), worker));
        move(alice, apple, bob, apple, "Bob");
        assertThrows(AuctionTransactions.Rejected.class, () -> tx.reserveClaim(item, bob, "Bob", apple, worker));
        tx.acknowledge(claim.id(), true); tx.finish(claim.id());
        assertEquals(0, count("ra_collection"));
    }

    @Test void aPaymentUnderWayIsNotPaidAgainToTheNewOwner() throws Exception {
        var l = listOn(apple, ListingType.BIN); complete(tx.reserveBuy(l.id(), alice, "Alice", apple, 100, worker).operation(), true);
        var paying = payout(); assertTrue(tx.begin(paying.id(), worker));
        move(seller, apple, bob, apple, "Bob");
        assertTrue(tx.unclaimedEarnings(bob, apple).isEmpty());
        tx.acknowledge(paying.id(), true); tx.finish(paying.id());
        assertTrue(tx.pending(50).isEmpty());
        assertTrue(tx.unclaimedEarnings(bob, apple).isEmpty());
    }

    @Test void staffCanMoveWhatIsLeftOnAProfile() throws Exception {
        var sold = listOn(apple, ListingType.BIN); listOn(apple, ListingType.BIN);
        complete(tx.reserveBuy(sold.id(), alice, "Alice", apple, 100, worker).operation(), true);
        assertEquals(Set.of(apple), tx.profilesOf(seller)); assertEquals(Set.of(apple), tx.profilesOf(alice)); assertEquals(Set.of(), tx.profilesOf(bob));
        tx.moveProfile(seller, apple, berry);
        assertEquals(Set.of(berry), tx.profilesOf(seller)); assertEquals(1, tx.unclaimedEarnings(seller, berry).size());
    }

    // -- A deleted profile

    @Test void aDeletedProfileTakesItsAuctionsItemsAndMoneyAlong() throws Exception {
        var auction = listOn(apple, ListingType.AUCTION); complete(bidOn(auction, alice, berry, 100, 100), true);
        var bin = listOn(apple, ListingType.BIN); var elsewhere = listOn(berry, ListingType.BIN);
        var sold = listOn(apple, ListingType.BIN); complete(tx.reserveBuy(sold.id(), alice, "Alice", berry, 100, worker).operation(), true);
        complete(tx.reserveCapture(seller, "Seller", apple, bytes, worker).operation(), true);
        complete(tx.reserveCapture(seller, "Seller", berry, bytes, worker).operation(), true);
        assertEquals(new AuctionTransactions.Deleted(2, 1, 1, 0), delete(seller, apple));
        assertEquals(new AuctionTransactions.Deleted(0, 0, 0, 0), delete(seller, apple));
        assertEquals(ListingStatus.CANCELLED, current(auction).status()); assertEquals(ListingStatus.CANCELLED, current(bin).status());
        assertEquals(ListingStatus.ACTIVE, current(elsewhere).status());
        assertTrue(db.collectionItems(seller, apple).isEmpty()); assertEquals(1, db.collectionItems(seller, berry).size());
        assertEquals(1, db.collectionItems(alice, berry).size(), "what was sold before stays sold");
        assertTrue(tx.profilesOf(seller).equals(Set.of(berry)));
        // one refund, to the profile that bid
        var refund = tx.pending(50); assertEquals(1, refund.size());
        assertEquals(alice, refund.getFirst().player()); assertEquals(berry, refund.getFirst().profile()); assertEquals(100, refund.getFirst().amount());
        assertThrows(AuctionTransactions.Rejected.class, () -> bidOn(auction, bob, null, 200, 200));
        assertFalse(tx.expire(auction.id()));
        complete(refund.getFirst(), true); assertTrue(tx.pending(50).isEmpty());
        assertEquals(0, count("ra_operation_locks"));
    }

    @Test void theSellerIsPaidWhenTheLeadingProfileIsDeleted() throws Exception {
        var l = listOn(apple, ListingType.AUCTION); var other = listOn(apple, ListingType.AUCTION);
        complete(bidOn(l, alice, berry, 100, 100), true); complete(bidOn(other, alice, berry, 100, 100), true);
        assertEquals(2, delete(alice, berry).leading());
        assertTrue(db.activeListingsBidOnBy(alice, berry).isEmpty());
        complete(bidOn(other, bob, null, 200, 200), true); // nobody is refunded
        assertTrue(tx.pending(50).isEmpty());
        // alice bids on: that is a whole new bid, whatever profile they are on now
        assertNull(AuctionTransactions.raise(current(l), alice, apple, 200, 2)); assertNull(AuctionTransactions.raise(current(l), alice, null, 200, 2));
        expireNow(l); assertTrue(tx.expire(l.id()));
        assertEquals(ListingStatus.SOLD, current(l).status());
        assertEquals(List.of(100d), tx.unclaimedEarnings(seller, apple).stream().map(AuctionTransactions.Operation::amount).toList());
        assertEquals(0, count("ra_collection"));
    }

    @Test void anAuctionBeingBoughtIsNotDeletedUnderTheBuyer() throws Exception {
        var l = listOn(apple, ListingType.BIN); var first = listOn(apple, ListingType.AUCTION);
        complete(bidOn(first, bob, null, 100, 100), true);
        var buy = tx.reserveBuy(l.id(), alice, "Alice", berry, 100, worker).operation(); assertTrue(tx.begin(buy.id(), worker));
        assertThrows(com.mystipixel.royalcommon.profile.ProfileRows.NotYetException.class, () -> delete(seller, apple));
        assertEquals(ListingStatus.ACTIVE, current(first).status(), "all or nothing"); assertTrue(tx.pending(50).stream().noneMatch(o -> o.kind() == AuctionTransactions.Kind.PAYOUT));
        tx.acknowledge(buy.id(), true); tx.finish(buy.id());
        assertEquals(new AuctionTransactions.Deleted(1, 0, 1, 0), delete(seller, apple));
        assertEquals(1, db.collectionItems(alice, berry).size());
        assertEquals(List.of(bob), payouts().stream().map(AuctionTransactions.Operation::player).toList());
    }

    @Test void whatADeletedProfileHadUnderWayLeavesNothingBehind() throws Exception {
        var bought = listOn(apple, ListingType.BIN); var bidded = listOn(apple, ListingType.AUCTION); var sold = listOn(null, ListingType.BIN);
        var buy = tx.reserveBuy(bought.id(), alice, "Alice", berry, 100, worker).operation(); assertTrue(tx.begin(buy.id(), worker));
        var bid = bidOn(bidded, alice, berry, 100, 100); assertTrue(tx.begin(bid.id(), worker));
        delete(alice, berry);
        for (var o : List.of(buy, bid)) { tx.acknowledge(o.id(), true); tx.finish(o.id()); }
        assertEquals(0, count("ra_collection")); assertEquals(1, tx.unclaimedEarnings(seller, apple).size());
        assertEquals(AuctionTransactions.GONE, current(bidded).bidderProfile());

        var captured = tx.reserveCapture(seller, "Seller", berry, bytes, worker).operation(); complete(captured, true);
        var l = new Listing(UUID.randomUUID(), seller, "Seller", bytes, "Test item", "misc", null, ListingType.BIN, 100, System.currentTimeMillis(),
                System.currentTimeMillis() + 600_000, ListingStatus.ACTIVE, 0, null, null, 0, null, "money", null, 0, berry, null);
        var create = tx.reserveCreate(l, captured.collection(), 0, -1, worker).operation(); assertTrue(tx.begin(create.id(), worker));
        complete(tx.reserveBuy(sold.id(), bob, "Bob", 100, worker).operation(), true);
        delete(seller, berry);
        tx.acknowledge(create.id(), true); tx.finish(create.id());
        assertTrue(db.getListing(l.id()).isEmpty()); assertEquals(1, tx.unclaimedEarnings(seller, null).size());
        assertEquals(0, count("ra_operation_locks"));
    }

    @Test void aFailedPaymentOfADeletedProfileIsNotTriedAgain() throws Exception {
        var l = listOn(apple, ListingType.BIN); complete(tx.reserveBuy(l.id(), alice, "Alice", berry, 100, worker).operation(), true);
        var paying = payout(); assertTrue(tx.begin(paying.id(), worker)); delete(seller, apple);
        tx.acknowledge(paying.id(), false); tx.finish(paying.id());
        assertTrue(tx.pending(50).isEmpty());
    }

    @Test void aSaleOnAProfileIsToldOnceBeforeItIsPaid() throws Exception {
        var l = listOn(apple, ListingType.BIN); complete(tx.reserveBuy(l.id(), alice, "Alice", berry, 100, worker).operation(), true);
        assertEquals(List.of(OfflineEvent.SOLD_WAITING), db.peekEvents(seller).values().stream().map(OfflineEvent::type).toList());
        assertEquals(apple, db.peekEvents(seller).values().iterator().next().profile());
        complete(payout(), true); assertEquals(1, db.peekEvents(seller).size());
        // without a profile the payment tells
        var other = listOn(null, ListingType.BIN); complete(tx.reserveBuy(other.id(), alice, "Alice", 100, worker).operation(), true);
        assertEquals(1, db.peekEvents(seller).size());
        complete(payout(), true);
        assertEquals(List.of(OfflineEvent.SOLD_WAITING, OfflineEvent.SOLD), db.peekEvents(seller).values().stream().map(OfflineEvent::type).toList());
    }

    @Test void whoTakesOverASaleIsToldWhenItIsPaidByItself() throws Exception {
        for (boolean byHand : new boolean[] {false, true}) {
            tx.announceHeldSales(() -> byHand);
            var l = listOn(apple, ListingType.BIN); complete(tx.reserveBuy(l.id(), alice, "Alice", berry, 100, worker).operation(), true);
            move(seller, apple, bob, apple, "Bob"); complete(payout(), true);
            assertEquals(List.of(OfflineEvent.SOLD), db.peekEvents(bob).values().stream().map(OfflineEvent::type).toList());
        }
    }

    @Test void noticesFollowTheProfileTheyAreAbout() throws Exception {
        for (UUID profile : List.of(apple, berry)) { var l = listOn(profile, ListingType.BIN); expireNow(l); assertTrue(tx.expire(l.id())); }
        delete(seller, berry);
        assertEquals(List.of(apple), db.peekEvents(seller).values().stream().map(OfflineEvent::profile).toList());
        tx.moveProfile(seller, apple, berry);
        assertEquals(List.of(berry), db.peekEvents(seller).values().stream().map(OfflineEvent::profile).toList());
        move(seller, berry, bob, berry, "Bob");
        assertTrue(db.peekEvents(seller).isEmpty()); assertTrue(db.peekEvents(bob).isEmpty());
    }
}
