package com.mystipixel.royalauctions.data;

import com.mystipixel.royalauctions.api.AuctionCurrency;
import com.mystipixel.royalauctions.currency.Amounts;
import com.mystipixel.royalcommon.storage.Dialect;
import com.mystipixel.royalcommon.storage.TxRunner;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import java.util.function.DoubleUnaryOperator;

/**
 * Durable reservations and an outbox for external effects. No Bukkit or Vault calls belong here.
 * Resource locks are rows, not expiring JVM locks: another server cannot settle an unpaid bid.
 * PREPARED has never attempted an effect; APPLYING is ambiguous after interruption and is NEVER
 * replayed automatically. APPLIED/FAILED can finish entirely inside the database, on any server.
 */
public final class AuctionTransactions {
    public enum Kind { BID, BUY, CREATE, CAPTURE, CLAIM, PAYOUT }
    public enum State { PREPARED, APPLYING, APPLIED, FAILED, READY, DONE }
    public record Operation(UUID id, Kind kind, State state, UUID listing, UUID collection,
                            UUID player, String playerName, double amount, long expiry,
                            long created, long updated, String worker, String note, String currency,
                            Double raise, UUID profile) {
        /** What the player pays: the amount, or for a leader raising their own bid only the difference. */
        public double charge() { return raise == null ? amount : raise; }
    }
    public record Reservation(Operation operation, Listing listing, CollectionItem item) { }
    // itemData: the sold item, Base64, decoded only for a receipt. tax: already taken from the payout
    /** {@code buyerProfile}: null also for a sale from before it was stored. */
    public record PaymentContext(UUID buyer, UUID buyerProfile, String itemName, String itemData, boolean auction, double tax) { }
    public static final class Rejected extends SQLException {
        /** Key under {@code exchange.reasons.} in messages.yml; values fill its placeholders. */
        public final String key;
        public final String[] values;
        public Rejected(String key, String... values) { super(key); this.key = key; this.values = values; }
    }
    private final DataSource source;
    private final TxRunner runner;
    // listings.manual-earnings-collection: a sale whose money waits in the collection queues a
    // SOLD_WAITING notice when it settles, since no payout runs to announce it
    private volatile java.util.function.BooleanSupplier announceHeldSales = () -> false;
    /** Reads {@code listings.manual-earnings-collection}, so a reload applies to the next sale. */
    public void announceHeldSales(java.util.function.BooleanSupplier setting) { announceHeldSales = setting; }
    /**
     * Stands in for a deleted profile where its bid still leads or its exchange is still open: the auction goes on for
     * the seller, and what would go to that profile goes nowhere.
     */
    public static final UUID GONE = new UUID(0, 0);
    static boolean gone(UUID profile) { return GONE.equals(profile); }
    /** Payout {@code expiry} marking one the player was already told about when it became due. */
    static final long ANNOUNCED = 1;
    public AuctionTransactions(TxRunner runner) { this.runner = runner; this.source = runner.dataSource(); }

    /** Checks the tables are transactional; they are created by the schema migration. */
    public void init() throws SQLException {
        try (Connection c = source.getConnection(); Statement s = c.createStatement()) {
            if (Dialect.of(c) != Dialect.MYSQL) return;
            try (ResultSet rs = s.executeQuery("SELECT TABLE_NAME,ENGINE FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() "
                    + "AND TABLE_NAME IN ('ra_listings','ra_collection','ra_bids','ra_events','ra_operations','ra_operation_locks','ra_workers','ra_reconciliations')")) {
                while (rs.next()) if (!"InnoDB".equalsIgnoreCase(rs.getString("ENGINE")))
                    throw new SQLException("RoyalAuctions requires InnoDB transactions: convert " + rs.getString("TABLE_NAME") + " before starting.");
            }
        }
    }

    void createTables(Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            String engine = Dialect.of(c) == Dialect.MYSQL ? " ENGINE=InnoDB" : "";
            s.executeUpdate("CREATE TABLE IF NOT EXISTS ra_operations (id CHAR(36) PRIMARY KEY, "
                    + "kind VARCHAR(16) NOT NULL, state VARCHAR(16) NOT NULL, listing_id CHAR(36), "
                    + "collection_id CHAR(36), player_id CHAR(36) NOT NULL, player_name VARCHAR(32), "
                    + "amount DOUBLE PRECISION NOT NULL, expiry BIGINT NOT NULL, created_at BIGINT NOT NULL, "
                    + "updated_at BIGINT NOT NULL, worker VARCHAR(36), note VARCHAR(512))" + engine);
            s.executeUpdate("CREATE TABLE IF NOT EXISTS ra_operation_locks (resource VARCHAR(90) PRIMARY KEY, "
                    + "operation_id CHAR(36) NOT NULL)" + engine);
            s.executeUpdate("CREATE TABLE IF NOT EXISTS ra_workers (id VARCHAR(36) PRIMARY KEY, heartbeat BIGINT NOT NULL)" + engine);
            s.executeUpdate("CREATE TABLE IF NOT EXISTS ra_reconciliations (id CHAR(36) PRIMARY KEY, "
                    + "operation_id CHAR(36) NOT NULL, decision VARCHAR(16) NOT NULL, operator VARCHAR(128) NOT NULL, created_at BIGINT NOT NULL)" + engine);
            createIndex(s, "idx_ra_operations_recovery", "ra_operations(state,updated_at)");
            createIndex(s, "idx_ra_operations_listing", "ra_operations(listing_id,state)");
            createIndex(s, "idx_ra_locks_operation", "ra_operation_locks(operation_id)");
        }
    }

    private static void createIndex(Statement s, String name, String target) throws SQLException {
        try { s.executeUpdate("CREATE INDEX " + name + " ON " + target); }
        catch (SQLException e) {
            if (e.getErrorCode() != 1061 && !(e.getErrorCode() == 1 && e.getMessage().contains("already exists"))) throw e;
        }
    }

    @FunctionalInterface private interface Work<T> { T run(Connection c) throws SQLException; }
    // Retried whole on a deadlock between servers, so work must not touch anything outside the transaction.
    private <T> T transaction(Work<T> work) throws SQLException {
        return runner.inTransaction(tx -> work.run(tx.connection()));
    }
    private static PreparedStatement statement(Connection c, String sql, Object... values) throws SQLException {
        PreparedStatement ps = c.prepareStatement(sql);
        for (int i = 0; i < values.length; i++)
            ps.setObject(i + 1, values[i] instanceof UUID || values[i] instanceof Enum<?> ? values[i].toString() : values[i]);
        return ps;
    }
    private static int update(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = statement(c, sql, args)) { return ps.executeUpdate(); }
    }
    private static UUID uuid(String s) { return s == null ? null : UUID.fromString(s); }
    private static UUID key(String text) { return UUID.nameUUIDFromBytes(text.getBytes(StandardCharsets.UTF_8)); }
    // SQLite reports every constraint failure as code 19, so only its key-clash messages count.
    static boolean duplicate(SQLException e) {
        if (e.getErrorCode() == 1062 || "23505".equals(e.getSQLState())) return true;
        String message = e.getMessage();
        return e.getErrorCode() == 19 && message != null && (message.contains("UNIQUE constraint failed")
                || message.contains("SQLITE_CONSTRAINT_PRIMARYKEY") || message.contains("SQLITE_CONSTRAINT_UNIQUE"));
    }
    private static void lock(Connection c, String resource, UUID operation) throws SQLException {
        try { update(c, "INSERT INTO ra_operation_locks(resource,operation_id) VALUES (?,?)", resource, operation); }
        catch (SQLException e) { if (duplicate(e)) throw new Rejected("already-pending"); throw e; }
    }
    private static void release(Connection c, UUID operation) throws SQLException {
        update(c, "DELETE FROM ra_operation_locks WHERE operation_id=?", operation);
    }
    private static void insert(Connection c, Operation o) throws SQLException {
        update(c, "INSERT INTO ra_operations(id,kind,state,listing_id,collection_id,player_id,player_name,"
                        + "amount,expiry,created_at,updated_at,worker,note,currency,raise_paid,profile_id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                o.id, o.kind, o.state, o.listing, o.collection, o.player, o.playerName,
                o.amount, o.expiry, o.created, o.updated, o.worker, o.note, o.currency, o.raise, o.profile);
    }
    private static Operation operation(ResultSet rs) throws SQLException {
        double raise = rs.getDouble("raise_paid");
        Double raised = rs.wasNull() ? null : raise;
        return new Operation(uuid(rs.getString("id")), Kind.valueOf(rs.getString("kind")),
                State.valueOf(rs.getString("state")), uuid(rs.getString("listing_id")), uuid(rs.getString("collection_id")),
                uuid(rs.getString("player_id")), rs.getString("player_name"), rs.getDouble("amount"),
                rs.getLong("expiry"), rs.getLong("created_at"), rs.getLong("updated_at"),
                rs.getString("worker"), rs.getString("note"), rs.getString("currency"), raised, uuid(rs.getString("profile_id")));
    }
    public Operation get(UUID id) throws SQLException {
        try (Connection c = source.getConnection()) { return get(c, id); }
    }
    public PaymentContext paymentContext(UUID listingId) throws SQLException {
        try (Connection c = source.getConnection(); PreparedStatement ps = statement(c,
                "SELECT buyer_id,bidder_profile,display_name,item_data,type,tax_paid FROM ra_listings WHERE id=?", listingId); ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) throw new Rejected("payment-listing-gone");
            return new PaymentContext(uuid(rs.getString("buyer_id")), uuid(rs.getString("bidder_profile")), rs.getString("display_name"),
                    rs.getString("item_data"), "AUCTION".equals(rs.getString("type")), rs.getDouble("tax_paid"));
        }
    }
    private static Operation get(Connection c, UUID id) throws SQLException {
        try (PreparedStatement ps = statement(c, "SELECT * FROM ra_operations WHERE id=?", id); ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) throw new Rejected("unknown-operation");
            return operation(rs);
        }
    }
    // Locked until the transaction ends: whose it is may be changed by a move or a deleted profile, and what follows
    // from it must go to the profile it belongs to by then.
    private Listing listing(Connection c, UUID id) throws SQLException {
        try (PreparedStatement ps = statement(c, "SELECT * FROM ra_listings WHERE id=?" + runner.dialect().forUpdate(), id); ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) throw new Rejected("listing-gone");
            return AuctionDatabase.mapListing(rs);
        }
    }
    private CollectionItem item(Connection c, UUID id, UUID owner, UUID profile) throws SQLException {
        try (PreparedStatement ps = statement(c, "SELECT * FROM ra_collection WHERE id=? AND owner_id=?" + runner.dialect().forUpdate(), id, owner);
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) throw new Rejected("collection-gone");
            if (!reaches(profile, uuid(rs.getString("profile_id")))) throw new Rejected("other-profile");
            return AuctionDatabase.mapCollection(rs);
        }
    }
    private static void addItem(Connection c, UUID id, UUID owner, UUID profile, byte[] bytes, CollectionItem.Reason reason, long now) throws SQLException {
        if (gone(profile)) return;
        update(c, "INSERT INTO ra_collection(id,owner_id,item_data,reason,created_at,profile_id) VALUES (?,?,?,?,?,?)",
                id, owner, ItemSerialization.toBase64(bytes), reason, now, profile);
    }
    /**
     * Whether a player on {@code active} may have what belongs to {@code owned}. Null is a server without profiles:
     * what was made there has none, and what belongs to a profile isn't handed out there.
     */
    public static boolean reaches(UUID active, UUID owned) { return Objects.equals(active, owned); }
    // reaches() in SQL; takes the profile twice
    static String on(String column) { return "(" + column + "=? OR (" + column + " IS NULL AND ? IS NULL))"; }
    private static void validMoney(double amount, boolean zeroAllowed) throws Rejected {
        if (!Double.isFinite(amount) || amount < 0 || (!zeroAllowed && amount == 0)) throw new Rejected("invalid-amount");
    }
    private Operation prepared(UUID id, Kind kind, UUID listing, UUID collection, UUID player, String name, UUID profile,
                               double amount, long expiry, String worker, String currency) {
        long now = System.currentTimeMillis();
        return new Operation(id, kind, State.PREPARED, listing, collection, player, name, amount, expiry, now, now, worker, "", currency, null, profile);
    }

    public Reservation reserveBid(UUID listingId, UUID player, String name, double amount,
                                  DoubleUnaryOperator increment, long antiSnipeMillis, String worker) throws SQLException {
        return reserveBid(listingId, player, name, null, amount, amount, Amounts.UNROUNDED, increment, antiSnipeMillis, worker);
    }
    /**
     * {@code agreed}: the most the player was told they would pay; a leader who was outbid since then would have
     * to pay the whole bid, so that is refused. {@code scale}: the decimals the currency can move.
     * {@code profile}: the profile the player is on, which pays the bid and gets the item or the refund; null without.
     */
    public Reservation reserveBid(UUID listingId, UUID player, String name, UUID profile, double amount, double agreed, int scale,
                                  DoubleUnaryOperator increment, long antiSnipeMillis, String worker) throws SQLException {
        validMoney(amount, false);
        return transaction(c -> {
            UUID id = UUID.randomUUID();
            lock(c, "listing/" + listingId, id);
            Listing l = listing(c, listingId);
            long now = System.currentTimeMillis();
            if (l.status() == ListingStatus.ACTIVE && l.isAuction() && l.expiresAt() <= now) throw new Rejected("ended");
            if (l.status() != ListingStatus.ACTIVE || !l.isAuction() || l.sellerId().equals(player))
                throw new Rejected("bid-closed");
            double minimum = l.nextMinBid(increment.applyAsDouble(l.currentBid()));
            if (!Double.isFinite(minimum) || amount < minimum || (l.hasBids() && amount <= l.currentBid()))
                throw new Rejected("bid-too-low", "minimum", String.valueOf(minimum));
            Double raise = raise(l, player, profile, amount, scale);
            if ((raise == null ? amount : raise) > agreed) throw new Rejected("outbid-meanwhile");
            long expiry = antiSnipeMillis > 0 ? Math.max(l.expiresAt(), Math.addExact(now, antiSnipeMillis)) : l.expiresAt();
            Operation o = new Operation(id, Kind.BID, State.PREPARED, listingId, null, player, name,
                    amount, expiry, now, now, worker, "", l.currency(), raise, profile);
            insert(c, o);
            return new Reservation(o, l, null);
        });
    }
    /**
     * What the leader of {@code l} pays to raise their own bid to {@code amount}: the difference, as the auction
     * already holds the rest. Null when the whole bid is due: anyone else, the leader on another profile than the
     * one that paid the held bid (which gets it back), or a difference finer than the currency
     * can move (a bid from before its decimals changed), which is paid in full and refunded as before.
     */
    public static Double raise(Listing l, UUID player, UUID profile, double amount, int scale) {
        if (!l.hasBids() || !l.topBidderId().equals(player) || !reaches(profile, l.bidderProfile())) return null;
        double difference = Amounts.sum(amount, -l.currentBid());
        return difference > 0 && Amounts.fits(difference, scale) ? difference : null;
    }
    public Reservation reserveBuy(UUID listingId, UUID player, String name, double expectedPrice, String worker) throws SQLException {
        return reserveBuy(listingId, player, name, null, expectedPrice, worker);
    }
    public Reservation reserveBuy(UUID listingId, UUID player, String name, UUID profile, double expectedPrice, String worker) throws SQLException {
        return transaction(c -> {
            UUID id = UUID.randomUUID();
            lock(c, "listing/" + listingId, id);
            Listing l = listing(c, listingId);
            validMoney(l.price(), false);
            // ended but not swept yet: say so rather than that the price changed
            if (l.status() == ListingStatus.ACTIVE && !l.isAuction() && l.expiresAt() <= System.currentTimeMillis())
                throw new Rejected("ended");
            if (l.status() != ListingStatus.ACTIVE || l.isAuction() || l.expiresAt() <= System.currentTimeMillis()
                    || l.sellerId().equals(player) || Double.compare(expectedPrice, l.price()) != 0)
                throw new Rejected("price-changed");
            Operation o = prepared(id, Kind.BUY, listingId, null, player, name, profile, expectedPrice, 0, worker, l.currency());
            insert(c, o);
            return new Reservation(o, l, null);
        });
    }
    public Reservation reserveCapture(UUID owner, String name, byte[] bytes, String worker) throws SQLException {
        return reserveCapture(owner, name, null, bytes, worker);
    }
    public Reservation reserveCapture(UUID owner, String name, UUID profile, byte[] bytes, String worker) throws SQLException {
        UUID collection = UUID.randomUUID();
        Operation o = prepared(UUID.randomUUID(), Kind.CAPTURE, null, collection, owner, name, profile, 0, 0, worker, AuctionCurrency.MONEY);
        return transaction(c -> {
            lock(c, "collection/" + collection, o.id);
            addItem(c, collection, owner, profile, bytes, CollectionItem.Reason.CANCELLED, o.created);
            insert(c, o);
            return new Reservation(o, null, item(c, collection, owner, profile));
        });
    }
    public Reservation reserveClaim(UUID collection, UUID owner, String name, String worker) throws SQLException {
        return reserveClaim(collection, owner, name, null, worker);
    }
    /** Refused when the item belongs to another profile than {@code profile}, the one the player is on. */
    public Reservation reserveClaim(UUID collection, UUID owner, String name, UUID profile, String worker) throws SQLException {
        Operation o = prepared(UUID.randomUUID(), Kind.CLAIM, null, collection, owner, name, profile, 0, 0, worker, AuctionCurrency.MONEY);
        return transaction(c -> {
            lock(c, "collection/" + collection, o.id);
            CollectionItem ci = item(c, collection, owner, profile);
            insert(c, o);
            return new Reservation(o, null, ci);
        });
    }
    public Reservation reserveCreate(Listing l, UUID collection, double fee, int limit, String worker) throws SQLException {
        return reserveCreate(l, collection, fee, limit, worker, null);
    }
    /** The listing belongs to {@link Listing#sellerProfile()}, so the item must be within its reach. {@code tax}: the sale tax terms stored with the listing, or null for an untaxed one. */
    public Reservation reserveCreate(Listing l, UUID collection, double fee, int limit, String worker, TaxTerms tax) throws SQLException {
        validMoney(l.price(), false); validMoney(fee, true);
        if (l.expiresAt() <= System.currentTimeMillis()) throw new Rejected("invalid-duration");
        Operation o = prepared(UUID.randomUUID(), Kind.CREATE, l.id(), collection, l.sellerId(), l.sellerName(), l.sellerProfile(), fee, 0, worker, l.currency());
        return transaction(c -> {
            lock(c, "seller/" + l.sellerId(), o.id);
            lock(c, "collection/" + collection, o.id);
            lock(c, "listing/" + l.id(), o.id);
            CollectionItem ci = item(c, collection, l.sellerId(), l.sellerProfile());
            if (!Arrays.equals(ci.itemData(), l.itemData())) throw new Rejected("item-changed");
            if (limit >= 0) {
                try (PreparedStatement ps = statement(c, "SELECT COUNT(*) FROM ra_listings WHERE seller_id=? AND status IN ('ACTIVE','DRAFT') AND " + on("seller_profile"),
                        l.sellerId(), l.sellerProfile(), l.sellerProfile());
                     ResultSet rs = ps.executeQuery()) {
                    rs.next(); if (rs.getInt(1) >= limit) throw new Rejected("listing-limit");
                }
            }
            AuctionDatabase.insertListing(c, l, ListingStatus.DRAFT);
            if (tax != null) update(c, "UPDATE ra_listings SET tax_rate=?,tax_minimum=?,tax_multiplier=?,tax_scale=? WHERE id=?",
                    tax.rate(), tax.minimum(), tax.multiplier(), tax.scale(), l.id());
            insert(c, o);
            return new Reservation(o, l, ci);
        });
    }

    /** Must commit before the external call starts. Failed CAS means the caller MUST NOT call it. */
    public boolean begin(UUID id, String worker) throws SQLException {
        return transaction(c -> update(c, "UPDATE ra_operations SET state='APPLYING',worker=?,updated_at=? "
                + "WHERE id=? AND (state='PREPARED' OR state='READY')", worker, System.currentTimeMillis(), id) == 1);
    }
    /** A known failure has not moved value. Exceptions/unknown outcomes must remain APPLYING. */
    public void acknowledge(UUID id, boolean success) throws SQLException {
        transaction(c -> update(c, "UPDATE ra_operations SET state=?,updated_at=? WHERE id=? AND state='APPLYING'",
                success ? State.APPLIED : State.FAILED, System.currentTimeMillis(), id));
    }
    public void abandon(UUID id) throws SQLException {
        transaction(c -> update(c, "UPDATE ra_operations SET state='FAILED',updated_at=? WHERE id=? AND state='PREPARED'", System.currentTimeMillis(), id));
        finish(id);
    }

    /**
     * {@link #acknowledge} and {@link #finish} in one commit. If finishing fails, the acknowledgement is
     * still written on its own, so a known outcome is never left looking ambiguous.
     */
    public void complete(UUID id, boolean success) throws SQLException {
        try {
            transaction(c -> {
                update(c, "UPDATE ra_operations SET state=?,updated_at=? WHERE id=? AND state='APPLYING'",
                        success ? State.APPLIED : State.FAILED, System.currentTimeMillis(), id);
                return finish(c, id);
            });
        } catch (SQLException e) {
            try { acknowledge(id, success); } catch (SQLException ack) { e.addSuppressed(ack); }
            throw e;
        }
    }

    /**
     * Claim the terminal state inside the same transaction as all database effects. Idempotent.
     *
     * @return false when it was already final (another worker finished it)
     */
    public boolean finish(UUID id) throws SQLException {
        return transaction(c -> finish(c, id));
    }
    private boolean finish(Connection c, UUID id) throws SQLException {
        // Acquire the write lock before reading, including on SQLite and MySQL REPEATABLE READ.
        int changed = update(c, "UPDATE ra_operations SET updated_at=updated_at+1 WHERE id=? AND state IN ('APPLIED','FAILED')", id);
        if (changed == 0) return false;
        Operation o = get(c, id);
        if (o.state == State.FAILED) {
            if (o.kind == Kind.PAYOUT && !gone(o.profile)) {
                update(c, "UPDATE ra_operations SET state='READY',updated_at=? WHERE id=?", System.currentTimeMillis(), id);
                return true;
            }
            if (o.kind == Kind.CREATE) update(c, "DELETE FROM ra_listings WHERE id=? AND status='DRAFT'", o.listing);
            if (o.kind == Kind.CAPTURE) update(c, "DELETE FROM ra_collection WHERE id=?", o.collection);
        } else switch (o.kind) {
            case BID -> {
                Listing l = listing(c, o.listing);
                update(c, "UPDATE ra_listings SET current_bid=?,top_bidder_id=?,top_bidder_name=?,bid_count=bid_count+1,expires_at=?,sort_price=?,bidder_profile=? WHERE id=?",
                        o.amount, o.player, o.playerName, o.expiry, Math.max(o.amount, l.price()), o.profile, o.listing);
                update(c, "INSERT INTO ra_bids(listing_id,bidder_id,bidder_name,amount,created_at,profile_id) VALUES (?,?,?,?,?,?)",
                        o.listing, o.player, o.playerName, o.amount, o.created, o.profile);
                // a leader raising their own bid only paid the difference, so nothing goes back
                if (l.hasBids() && o.raise == null) refundOutbid(c, key("refund/" + o.id), l, l.topBidderId(), l.topBidderName(), l.bidderProfile(), l.currentBid());
            }
            case BUY -> settle(c, listing(c, o.listing), o.player, o.playerName, o.profile, o.amount);
            case CREATE -> {
                // the profile was deleted before it was up, and the item with it
                if (gone(o.profile)) update(c, "DELETE FROM ra_listings WHERE id=? AND status='DRAFT'", o.listing);
                else update(c, "UPDATE ra_listings SET status='ACTIVE' WHERE id=? AND status='DRAFT'", o.listing);
                update(c, "DELETE FROM ra_collection WHERE id=? AND owner_id=?", o.collection, o.player);
            }
            case CLAIM -> update(c, "DELETE FROM ra_collection WHERE id=? AND owner_id=?", o.collection, o.player);
            case PAYOUT -> {
                // already announced: a held or a profile's sale as SOLD_WAITING when it settled, a profile's refund as OUTBID_WAITING
                if (o.expiry != ANNOUNCED) {
                    Listing l = listing(c, o.listing);
                    event(c, o.player, o.profile, o.note, l.displayName(), o.amount, o.currency);
                }
            }
            case CAPTURE -> { /* The captured item is now available in collection. */ }
        }
        update(c, "UPDATE ra_operations SET state='DONE',updated_at=? WHERE id=?", System.currentTimeMillis(), id);
        release(c, id);
        return true;
    }
    private static void event(Connection c, UUID player, UUID profile, String type, String name, double amount, String currency) throws SQLException {
        if (gone(profile)) return;
        update(c, "INSERT INTO ra_events(player_id,type,item,amount,created_at,currency,profile_id) VALUES (?,?,?,?,?,?,?)",
                player, type, name, amount, System.currentTimeMillis(), currency, profile);
    }
    private static void payout(Connection c, UUID id, Listing l, UUID player, String name, UUID profile, double amount, String reason) throws SQLException {
        payout(c, id, l, player, name, profile, amount, reason, 0);
    }
    private static void payout(Connection c, UUID id, Listing l, UUID player, String name, UUID profile, double amount, String reason,
                               long expiry) throws SQLException {
        validMoney(amount, true);
        if (amount == 0 || gone(profile)) return;
        insert(c, new Operation(id, Kind.PAYOUT, State.READY, l.id(), null, player, name,
                amount, expiry, System.currentTimeMillis(), 0, null, reason, l.currency(), null, profile));
    }
    // A refund for a profile may wait long for the player to be on it, and they should hear of it in time to bid again.
    private static void refundOutbid(Connection c, UUID id, Listing l, UUID player, String name, UUID profile, double amount) throws SQLException {
        payout(c, id, l, player, name, profile, amount, OfflineEvent.OUTBID, profile == null ? 0 : ANNOUNCED);
        if (profile != null && amount > 0) event(c, player, profile, OfflineEvent.OUTBID_WAITING, l.displayName(), amount, l.currency());
    }
    private void settle(Connection c, Listing l, UUID buyer, String name, UUID profile, double price) throws SQLException {
        double tax = taxTerms(c, l.id()).map(t -> t.taxOn(price)).orElse(0.0);
        update(c, "UPDATE ra_listings SET status='SOLD',buyer_id=?,bidder_profile=?,sold_at=?,tax_paid=? WHERE id=?",
                buyer, profile, System.currentTimeMillis(), tax, l.id());
        addItem(c, key("settlement/" + l.id()), buyer, profile, l.itemData(), CollectionItem.Reason.PURCHASE, System.currentTimeMillis());
        // with a profile the money may wait long for the player to be on it, like a refund
        boolean held = announceHeldSales.getAsBoolean() || l.sellerProfile() != null;
        // the seller is paid the price less the tax; the tax leaves the economy
        double earned = Math.max(0, Amounts.sum(price, -tax));
        payout(c, key("sale/" + l.id()), l, l.sellerId(), l.sellerName(), l.sellerProfile(), earned, OfflineEvent.SOLD, held ? ANNOUNCED : 0);
        if (held && earned > 0) event(c, l.sellerId(), l.sellerProfile(), OfflineEvent.SOLD_WAITING, l.displayName(), earned, l.currency());
        if (l.isAuction()) event(c, buyer, profile, "WON", l.displayName(), price, l.currency());
    }

    private static Optional<TaxTerms> taxTerms(Connection c, UUID listing) throws SQLException {
        try (PreparedStatement ps = statement(c, "SELECT tax_rate,tax_minimum,tax_multiplier,tax_scale FROM ra_listings WHERE id=?", listing);
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) return Optional.empty();
            double rate = rs.getDouble(1);
            if (rs.wasNull()) return Optional.empty();
            return Optional.of(new TaxTerms(rate, rs.getDouble(2), rs.getDouble(3), rs.getInt(4)));
        }
    }

    /** Ignore the sweep's snapshot; lock and re-read both the deadline and funded bid state. */
    public boolean expire(UUID listingId) throws SQLException {
        try { return transaction(c -> {
            UUID id = UUID.randomUUID(); lock(c, "listing/" + listingId, id);
            Listing l = listing(c, listingId);
            if (l.status() != ListingStatus.ACTIVE || l.expiresAt() > System.currentTimeMillis()) { release(c, id); return false; }
            if (l.isAuction() && l.hasBids()) settle(c, l, l.topBidderId(), l.topBidderName(), l.bidderProfile(), l.currentBid());
            else {
                update(c, "UPDATE ra_listings SET status='EXPIRED' WHERE id=?", l.id());
                addItem(c, key("settlement/" + l.id()), l.sellerId(), l.sellerProfile(), l.itemData(), CollectionItem.Reason.EXPIRED, System.currentTimeMillis());
                event(c, l.sellerId(), l.sellerProfile(), "EXPIRED", null, 1, l.currency());
            }
            release(c, id); return true;
        }); } catch (Rejected busy) { return false; }
    }
    public boolean cancel(UUID listingId, UUID seller) throws SQLException {
        return transaction(c -> {
            UUID id = UUID.randomUUID(); lock(c, "listing/" + listingId, id);
            Listing l = listing(c, listingId);
            if (l.status() != ListingStatus.ACTIVE || !l.sellerId().equals(seller) || l.hasBids()) throw new Rejected("cannot-cancel");
            update(c, "UPDATE ra_listings SET status='CANCELLED' WHERE id=?", l.id());
            addItem(c, key("settlement/" + l.id()), seller, l.sellerProfile(), l.itemData(), CollectionItem.Reason.CANCELLED, System.currentTimeMillis());
            release(c, id); return true;
        });
    }

    /**
     * Staff take an active listing down: the leading bid goes back to its bidder, and the item to the seller's
     * collection when {@code giveBack}, else nowhere. The seller is told either way.
     *
     * @return the listing as it was
     */
    public Listing remove(UUID listingId, boolean giveBack) throws SQLException {
        return transaction(c -> {
            UUID id = UUID.randomUUID(); lock(c, "listing/" + listingId, id);
            Listing l = listing(c, listingId);
            if (l.status() != ListingStatus.ACTIVE) throw new Rejected("listing-gone");
            update(c, "UPDATE ra_listings SET status='CANCELLED' WHERE id=?", l.id());
            if (l.isAuction() && l.hasBids())
                payout(c, key("removed/" + l.id()), l, l.topBidderId(), l.topBidderName(), l.bidderProfile(), l.currentBid(), OfflineEvent.REFUND);
            if (giveBack) addItem(c, key("settlement/" + l.id()), l.sellerId(), l.sellerProfile(), l.itemData(), CollectionItem.Reason.CANCELLED, System.currentTimeMillis());
            event(c, l.sellerId(), l.sellerProfile(), giveBack ? OfflineEvent.REMOVED : OfflineEvent.DELETED, l.displayName(), 0, l.currency());
            release(c, id); return l;
        });
    }

    public List<Operation> pending(int limit) throws SQLException {
        return pending(limit, 0);
    }
    public List<Operation> pending(int limit, int offset) throws SQLException {
        try (Connection c = source.getConnection(); PreparedStatement ps = statement(c,
                // Listed explicitly rather than state<>'DONE', so the (state,...) index skips the
                // ever-growing history of finished operations instead of scanning it.
                "SELECT * FROM ra_operations WHERE state IN ('PREPARED','APPLYING','APPLIED','FAILED','READY') "
                        // payouts merely waiting for their owner come after what staff may have to resolve
                        + "ORDER BY CASE WHEN state='READY' THEN 1 ELSE 0 END,created_at,id LIMIT ? OFFSET ?", limit, offset); ResultSet rs = ps.executeQuery()) {
            List<Operation> out = new ArrayList<>(); while (rs.next()) out.add(operation(rs)); return out;
        }
    }
    /** What a seller on {@code profile} may collect; null on a server without profiles. */
    public List<Operation> unclaimedEarnings(UUID seller, UUID profile) throws SQLException {
        try (Connection c = source.getConnection(); PreparedStatement ps = statement(c,
                "SELECT * FROM ra_operations WHERE state='READY' AND kind='PAYOUT' AND note='SOLD' AND player_id=? "
                        + "AND " + on("profile_id") + " ORDER BY created_at,id", seller, profile, profile);
             ResultSet rs = ps.executeQuery()) {
            List<Operation> out = new ArrayList<>(); while (rs.next()) out.add(operation(rs)); return out;
        }
    }
    /**
     * Sets aside an operation recovery cannot finish now (a payout whose currency is not registered, a row that keeps
     * failing) for about a minute, so it cannot fill every batch. Its state is left alone.
     */
    public void defer(UUID id) throws SQLException {
        long now = System.currentTimeMillis();
        // READY rows already wait a minute after updated_at; APPLIED and FAILED ones wait until it.
        transaction(c -> update(c, "UPDATE ra_operations SET updated_at=CASE WHEN state='READY' THEN ? ELSE ? END "
                + "WHERE id=? AND state IN ('READY','APPLIED','FAILED')", now, now + RETRY_DELAY_MILLIS, id));
    }
    private static final long RETRY_DELAY_MILLIS = 60_000;
    public int heldCount() throws SQLException {
        try (Connection c = source.getConnection(); PreparedStatement ps = statement(c,
                "SELECT COUNT(*) FROM ra_operations WHERE state='APPLYING' AND updated_at<?", System.currentTimeMillis() - 120_000);
             ResultSet rs = ps.executeQuery()) { rs.next(); return rs.getInt(1); }
    }
    public List<Operation> recoverable(int limit) throws SQLException {
        return recoverable(limit, false);
    }
    /** {@code holdSales}: leave READY sale payouts for their seller to collect (see {@link #unclaimedEarnings}). */
    public List<Operation> recoverable(int limit, boolean holdSales) throws SQLException {
        return recoverable(limit, holdSales, null);
    }
    /**
     * {@code payable}: leave READY payouts to anyone else alone. Each player's value is the profile they are on.
     * Null on a server without profiles: everyone, but nothing that belongs to a profile. Of coop members on different profiles, one's payout may come back for another's profile,
     * so the caller still asks {@link #reaches}.
     */
    public List<Operation> recoverable(int limit, boolean holdSales, Map<UUID, UUID> payable) throws SQLException {
        long now = System.currentTimeMillis(), ready = now - RETRY_DELAY_MILLIS, prepared = now - 120_000;
        // One index range per branch. READY rows are all payouts, so the ranges either side of 'SOLD'
        // skip the held sales without reading them.
        List<UUID> players = payable == null ? List.of() : List.copyOf(payable.keySet());
        List<UUID> profiles = payable == null ? List.of() : payable.values().stream().distinct().toList();
        String to = payable == null ? " AND profile_id IS NULL" : payable.isEmpty() ? " AND 1=0"
                : " AND player_id IN (" + marks(players) + ")"
                + " AND profile_id IN (" + marks(profiles) + ")";
        List<Object> args = new ArrayList<>(List.of(now, prepared));
        String readyBranch;
        if (holdSales) {
            readyBranch = "SELECT * FROM ra_operations WHERE state='READY' AND note<'SOLD' AND updated_at<?" + to + " UNION ALL "
                    + "SELECT * FROM ra_operations WHERE state='READY' AND note>'SOLD' AND updated_at<?" + to;
            args.add(ready); args.addAll(players); args.addAll(profiles);
        } else {
            readyBranch = "SELECT * FROM ra_operations WHERE state='READY' AND updated_at<?" + to;
        }
        args.add(ready); args.addAll(players); args.addAll(profiles);
        args.add(limit);
        try (Connection c = source.getConnection(); PreparedStatement ps = statement(c,
                "SELECT * FROM ra_operations WHERE state IN ('APPLIED','FAILED') AND updated_at<=? UNION ALL "
                        + "SELECT * FROM ra_operations WHERE state='PREPARED' AND updated_at<? UNION ALL "
                        + readyBranch + " ORDER BY updated_at,id LIMIT ?", args.toArray()); ResultSet rs = ps.executeQuery()) {
            List<Operation> out = new ArrayList<>(); while (rs.next()) out.add(operation(rs)); return out;
        }
    }
    private static String marks(Collection<?> values) { return String.join(",", Collections.nCopies(values.size(), "?")); }

    /** What a player has waiting on one profile: items in the collection and money still to be paid, per currency. */
    public record Waiting(int items, Map<String, Double> money) { }
    /**
     * What waits for the player on other profiles than {@code profile}, by profile. Null as the key: from before the
     * server had profiles, and not yet given to one.
     */
    public Map<UUID, Waiting> waitingElsewhere(UUID player, UUID profile) throws SQLException {
        Map<UUID, Integer> items = new LinkedHashMap<>();
        Map<UUID, Map<String, Double>> money = new LinkedHashMap<>();
        try (Connection c = source.getConnection()) {
            try (PreparedStatement ps = statement(c, "SELECT profile_id,COUNT(*) FROM ra_collection "
                    + "WHERE owner_id=? AND (profile_id IS NULL OR profile_id<>?) GROUP BY profile_id", player, profile); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) items.put(uuid(rs.getString(1)), rs.getInt(2));
            }
            try (PreparedStatement ps = statement(c, "SELECT profile_id,currency,SUM(amount) FROM ra_operations "
                    + "WHERE state='READY' AND player_id=? AND (profile_id IS NULL OR profile_id<>?) GROUP BY profile_id,currency", player, profile); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) money.computeIfAbsent(uuid(rs.getString(1)), id -> new LinkedHashMap<>()).put(rs.getString(2), rs.getDouble(3));
            }
        }
        Map<UUID, Waiting> out = new LinkedHashMap<>();
        items.forEach((id, count) -> out.put(id, new Waiting(count, money.getOrDefault(id, Map.of()))));
        money.forEach((id, owed) -> out.computeIfAbsent(id, other -> new Waiting(0, owed)));
        return out;
    }

    /** The states and tables that hold what is a player's now, for the questions below; history is left alone. */
    private static final String OPEN = "state IN ('PREPARED','APPLYING','APPLIED','FAILED','READY')";

    /**
     * Everything {@code from} has on {@code profile} belongs to {@code to} on {@code target} from now on; a null
     * profile is a server without profiles. {@code name}: the new owner's, null to keep the one there. Part of the
     * caller's transaction. An exchange under way moves along: it finishes with the owner it finds here.
     */
    void move(Connection c, UUID from, UUID profile, UUID to, UUID target, String name) throws SQLException {
        // First, so an exchange of theirs that is finishing right now is either done, and found below, or sees this.
        moveOperations(c, from, profile, to, target, name);
        if (from.equals(to)) {
            update(c, "UPDATE ra_bids SET profile_id=? WHERE bidder_id=? AND " + on("profile_id")
                    + " AND listing_id IN (SELECT id FROM ra_listings WHERE status='ACTIVE')", target, from, profile, profile);
        } else {
            // the bids that lead, before the listing changes hands, so View Bids shows those auctions
            update(c, "UPDATE ra_bids SET bidder_id=?,bidder_name=COALESCE(?,bidder_name),profile_id=? WHERE bidder_id=? AND " + on("profile_id")
                    + " AND listing_id IN (SELECT id FROM ra_listings WHERE status='ACTIVE' AND top_bidder_id=? AND " + on("bidder_profile") + ")",
                    to, name, target, from, profile, profile, from, profile, profile);
        }
        update(c, "UPDATE ra_listings SET seller_id=?,seller_name=COALESCE(?,seller_name),seller_profile=? WHERE seller_id=? AND "
                + on("seller_profile") + " AND status IN ('ACTIVE','DRAFT')", to, name, target, from, profile, profile);
        update(c, "UPDATE ra_listings SET top_bidder_id=?,top_bidder_name=COALESCE(?,top_bidder_name),bidder_profile=? WHERE status='ACTIVE' AND top_bidder_id=? AND "
                + on("bidder_profile"), to, name, target, from, profile, profile);
        // again, for a payment made between the two by someone else's bid or purchase; none can follow now
        moveOperations(c, from, profile, to, target, name);
        update(c, "UPDATE ra_collection SET owner_id=?,profile_id=? WHERE owner_id=? AND " + on("profile_id"), to, target, from, profile, profile);
        // a new owner is not told what happened to the former one
        if (from.equals(to)) update(c, "UPDATE ra_events SET profile_id=? WHERE player_id=? AND " + on("profile_id"), target, from, profile, profile);
        else update(c, "DELETE FROM ra_events WHERE player_id=? AND " + on("profile_id"), from, profile, profile);
    }
    private void moveOperations(Connection c, UUID from, UUID profile, UUID to, UUID target, String name) throws SQLException {
        // a new owner wasn't told of a waiting refund or sale yet; sales to be collected by hand never are
        String untold = announceHeldSales.getAsBoolean() ? "note='OUTBID'" : "note IN ('OUTBID','SOLD')";
        String told = from.equals(to) ? "" : "expiry=CASE WHEN kind='PAYOUT' AND " + untold + " THEN 0 ELSE expiry END,";
        update(c, "UPDATE ra_operations SET " + told + "player_id=?,player_name=COALESCE(?,player_name),profile_id=? WHERE player_id=? AND "
                + on("profile_id") + " AND " + OPEN, to, name, target, from, profile, profile);
    }

    /** What {@link #delete} did away with. */
    record Deleted(int listings, int items, int payments, int leading) { }
    /**
     * A profile is gone, and with it everything {@code player} has on it: running auctions are cancelled and their
     * leading bids refunded, items and unpaid money are deleted. A bid of theirs that leads stays, so the seller still
     * gets their price, but nobody gets the item or a refund. Part of the caller's transaction.
     *
     * @throws com.mystipixel.royalcommon.profile.ProfileRows.NotYetException while someone's bid on or purchase of
     *     one of the auctions is still going through
     */
    Deleted delete(Connection c, UUID player, UUID profile) throws SQLException {
        giveUpOperations(c, player, profile);
        List<Listing> running = new ArrayList<>();
        try (PreparedStatement ps = statement(c, "SELECT * FROM ra_listings WHERE seller_id=? AND seller_profile=? AND status='ACTIVE'"
                + runner.dialect().forUpdate(), player, profile); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) running.add(AuctionDatabase.mapListing(rs));
        }
        for (Listing l : running) {
            UUID id = UUID.randomUUID();
            try { lock(c, "listing/" + l.id(), id); }
            catch (Rejected busy) { throw new com.mystipixel.royalcommon.profile.ProfileRows.NotYetException("a bid on or purchase of listing " + l.id() + " is still going through"); }
            update(c, "UPDATE ra_listings SET status='CANCELLED',seller_profile=? WHERE id=?", GONE, l.id());
            boolean own = l.hasBids() && player.equals(l.topBidderId()) && profile.equals(l.bidderProfile());
            if (l.isAuction() && l.hasBids() && !own)
                payout(c, key("removed/" + l.id()), l, l.topBidderId(), l.topBidderName(), l.bidderProfile(), l.currentBid(), OfflineEvent.REFUND);
            release(c, id);
        }
        update(c, "UPDATE ra_listings SET seller_profile=? WHERE seller_id=? AND seller_profile=? AND status='DRAFT'", GONE, player, profile);
        update(c, "UPDATE ra_bids SET profile_id=? WHERE bidder_id=? AND profile_id=?", GONE, player, profile);
        int leading = update(c, "UPDATE ra_listings SET bidder_profile=? WHERE status='ACTIVE' AND top_bidder_id=? AND bidder_profile=?", GONE, player, profile);
        // after the listings, for the same reason as in move()
        int payments = update(c, "DELETE FROM ra_operations WHERE player_id=? AND profile_id=? AND state='READY'", player, profile);
        // again, for a payment that began between the two
        giveUpOperations(c, player, profile);
        int items = update(c, "DELETE FROM ra_collection WHERE owner_id=? AND profile_id=?", player, profile);
        update(c, "DELETE FROM ra_events WHERE player_id=? AND profile_id=?", player, profile);
        return new Deleted(running.size(), items, payments, leading);
    }
    private static void giveUpOperations(Connection c, UUID player, UUID profile) throws SQLException {
        update(c, "UPDATE ra_operations SET profile_id=? WHERE player_id=? AND profile_id=? AND state IN ('PREPARED','APPLYING','APPLIED','FAILED')", GONE, player, profile);
    }

    private static final List<String[]> OWNED = List.of(
            new String[] {"ra_listings", "seller_id", "seller_profile", "status IN ('ACTIVE','DRAFT')"},
            new String[] {"ra_listings", "top_bidder_id", "bidder_profile", "status='ACTIVE'"},
            new String[] {"ra_collection", "owner_id", "profile_id", "1=1"},
            new String[] {"ra_operations", "player_id", "profile_id", OPEN});

    /** Whether the player has anything on the profile; null: from before the server had profiles. */
    boolean has(Connection c, UUID player, UUID profile) throws SQLException {
        for (String[] of : OWNED) {
            try (PreparedStatement ps = statement(c, "SELECT 1 FROM " + of[0] + " WHERE " + of[1] + "=? AND " + of[3] + " AND " + on(of[2]) + " LIMIT 1",
                    player, profile, profile); ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return true;
            }
        }
        return false;
    }
    boolean anyOnAProfile(Connection c) throws SQLException {
        for (String[] of : OWNED) {
            try (PreparedStatement ps = statement(c, "SELECT 1 FROM " + of[0] + " WHERE " + of[3] + " AND " + of[2] + " IS NOT NULL LIMIT 1");
                 ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return true;
            }
        }
        return false;
    }
    /** Players with something from before the server had profiles. */
    List<UUID> withoutProfile(Connection c, int limit) throws SQLException {
        Set<UUID> out = new LinkedHashSet<>();
        for (String[] of : OWNED) {
            try (PreparedStatement ps = statement(c, "SELECT DISTINCT " + of[1] + " FROM " + of[0] + " WHERE " + of[3] + " AND " + of[2]
                    + " IS NULL AND " + of[1] + " IS NOT NULL LIMIT ?", limit); ResultSet rs = ps.executeQuery()) {
                while (rs.next() && out.size() < limit) out.add(uuid(rs.getString(1)));
            }
        }
        return List.copyOf(out);
    }
    /** The profiles the player has anything on, also ones that are gone for them. */
    public Set<UUID> profilesOf(UUID player) throws SQLException {
        Set<UUID> out = new LinkedHashSet<>();
        try (Connection c = source.getConnection()) {
            for (String[] of : OWNED) {
                try (PreparedStatement ps = statement(c, "SELECT DISTINCT " + of[2] + " FROM " + of[0] + " WHERE " + of[1] + "=? AND " + of[3]
                        + " AND " + of[2] + " IS NOT NULL", player); ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(uuid(rs.getString(1)));
                }
            }
        }
        out.remove(GONE);
        return out;
    }
    /** Staff give a player what they have on {@code profile} to another of their profiles. */
    public void moveProfile(UUID player, UUID profile, UUID target) throws SQLException {
        transaction(c -> { move(c, player, profile, player, target, null); return null; });
    }
    public void heartbeat(String worker) throws SQLException {
        long now = System.currentTimeMillis();
        String upsert = runner.dialect() == Dialect.MYSQL
                ? "INSERT INTO ra_workers(id,heartbeat) VALUES (?,?) ON DUPLICATE KEY UPDATE heartbeat=?"
                : "INSERT INTO ra_workers(id,heartbeat) VALUES (?,?) ON CONFLICT(id) DO UPDATE SET heartbeat=?";
        try (Connection c = source.getConnection()) { update(c, upsert, worker, now, now); }
    }
    /** Operator must stop the originating process and verify the external account/inventory first. */
    /** @return whether this call finished the operation, not recovery running meanwhile */
    public boolean resolve(UUID id, boolean applied, String operator) throws SQLException {
        transaction(c -> {
            if (update(c, "UPDATE ra_operations SET updated_at=updated_at+1 WHERE id=? AND state='APPLYING' AND updated_at<?",
                    id, System.currentTimeMillis() - 120_000) != 1) throw new Rejected("not-interrupted");
            Operation o = get(c, id);
            try (PreparedStatement ps = statement(c, "SELECT heartbeat FROM ra_workers WHERE id=?", o.worker); ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getLong(1) >= System.currentTimeMillis() - 120_000)
                    throw new Rejected("origin-active");
            }
            // Keep the payout reason in note; the separate immutable audit records the operator decision.
            update(c, "UPDATE ra_operations SET state=?,updated_at=? WHERE id=?", applied ? State.APPLIED : State.FAILED, System.currentTimeMillis(), id);
            update(c, "INSERT INTO ra_reconciliations(id,operation_id,decision,operator,created_at) VALUES (?,?,?,?,?)",
                    UUID.randomUUID(), id, applied ? "applied" : "not-applied", operator, System.currentTimeMillis());
            return null;
        });
        return finish(id);
    }
}
