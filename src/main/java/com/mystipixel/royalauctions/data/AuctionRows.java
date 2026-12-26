package com.mystipixel.royalauctions.data;

import com.mystipixel.royalcommon.profile.ProfileKey;
import com.mystipixel.royalcommon.profile.ProfileRows;
import com.mystipixel.royalcommon.storage.Tx;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** Listings, leading bids, items and money as rows of a player on a profile, for {@code ProfileScope}. */
public final class AuctionRows implements ProfileRows {

    private final AuctionTransactions transactions;
    private final BooleanSupplier hasProfiles;
    private final Function<UUID, String> nameOf;
    private final Map<ProfileKey, String> deleted = new ConcurrentHashMap<>();

    /**
     * @param hasProfiles whether this server has RoyalSkyblock now
     * @param nameOf      a player's name, or null; asked on the database thread
     */
    public AuctionRows(AuctionTransactions transactions, BooleanSupplier hasProfiles, Function<UUID, String> nameOf) {
        this.transactions = transactions;
        this.hasProfiles = hasProfiles;
        this.nameOf = nameOf;
    }

    private static UUID profile(ProfileKey key) {
        return key.scope() == null ? null : UUID.fromString(key.scope());
    }

    @Override
    public List<String> tables() {
        return List.of("ra_listings", "ra_bids", "ra_collection", "ra_operations");
    }

    /**
     * With RoyalSkyblock this only decides whether things from before it may be moved by themselves. They may, also
     * beside things of profiles: 2026.52.2 stored both, and single items and payments can't be mixed up like a
     * balance. Servers without RoyalSkyblock on the same database still stop it.
     */
    @Override
    public boolean anyProfileRows(Connection connection) throws SQLException {
        return !hasProfiles.getAsBoolean() && transactions.anyOnAProfile(connection);
    }

    @Override
    public boolean hasRows(Connection connection, ProfileKey key) throws SQLException {
        return transactions.has(connection, key.player(), profile(key));
    }

    @Override
    public List<UUID> playersWithOldRows(Connection connection, int limit) throws SQLException {
        return transactions.withoutProfile(connection, limit);
    }

    @Override
    public void move(Tx tx, ProfileKey from, ProfileKey to, Why why) throws SQLException {
        transactions.move(tx.connection(), from.player(), profile(from), to.player(), profile(to),
                from.player().equals(to.player()) ? null : nameOf.apply(to.player()));
    }

    @Override
    public void delete(Tx tx, ProfileKey key) throws SQLException {
        AuctionTransactions.Deleted gone = transactions.delete(tx.connection(), key.player(), profile(key));
        deleted.put(key, gone.listings() + " running auction(s) cancelled, " + gone.items() + " waiting item(s) and "
                + gone.payments() + " unpaid payment(s) deleted, " + gone.leading() + " leading bid(s) given up");
    }

    /** What the last {@link #delete} of this key did, once. */
    public String deleted(ProfileKey key) {
        return deleted.remove(key);
    }
}
