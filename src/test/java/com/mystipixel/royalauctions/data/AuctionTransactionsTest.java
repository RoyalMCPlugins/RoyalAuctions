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
        assertEquals(alice, db.collectionItems(alice).getFirst().ownerId());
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
        assertEquals(1, db.collectionItems(alice).size()); assertEquals(1, tx.pending(50).size());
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
        assertEquals(1, db.collectionItems(seller).size());
        assertThrows(AuctionTransactions.Rejected.class, () -> tx.reserveClaim(o.collection(), seller, "Seller", worker));
        complete(o, true); restart();
        var claim = tx.reserveClaim(o.collection(), seller, "Seller", worker).operation();
        assertTrue(tx.begin(claim.id(), worker)); restart();
        assertEquals(1, db.collectionItems(seller).size()); assertTrue(tx.recoverable(50).isEmpty());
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
        assertEquals(java.util.List.of(payout.id()), tx.unclaimedEarnings(seller).stream().map(AuctionTransactions.Operation::id).toList());
        assertTrue(tx.unclaimedEarnings(alice).isEmpty());
        complete(payout, true);
        assertFalse(tx.begin(payout.id(), worker), "A second collect cannot pay again");
        assertTrue(tx.unclaimedEarnings(seller).isEmpty());
    }

    @Test void hubCountsBidsLeadsAndOwnListings() throws Exception {
        var l = seed(ListingType.AUCTION); seed(ListingType.BIN);
        complete(bid(l, alice, 100), true); complete(bid(l, bob, 120), true);
        assertEquals(new AuctionDatabase.HubCounts(1, 0, 0), db.hubCounts(alice));
        assertEquals(new AuctionDatabase.HubCounts(1, 1, 0), db.hubCounts(bob));
        assertEquals(new AuctionDatabase.HubCounts(0, 0, 2), db.hubCounts(seller));
    }

    @Test void bidRefundsAreNotHeld() throws Exception {
        var l = seed(ListingType.AUCTION);
        complete(bid(l, alice, 100), true); complete(bid(l, bob, 120), true);
        assertEquals(1, tx.recoverable(50, true).size());
        assertTrue(tx.unclaimedEarnings(alice).isEmpty());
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
                            accepted.add(amount);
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
        assertEquals(accepted.size() - 1, refunds.size());
        assertEquals(accepted.stream().mapToInt(Integer::intValue).sum() - top,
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
        complete(tx.unclaimedEarnings(seller).getFirst(), true);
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
}
