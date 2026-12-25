package com.mystipixel.royalauctions.search;

import com.mystipixel.royalauctions.data.AuctionDatabase;
import com.mystipixel.royalauctions.data.ItemSerialization;
import com.mystipixel.royalauctions.data.PriceKey;

import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Gives active and sold listings from before price hints their {@link PriceKey}. Small batches, read and saved on
 * the database thread and keyed on the main thread, where other plugins' items can be told apart. Stops between
 * batches once {@code stop} says so; the next start continues.
 */
public final class PriceKeyBackfill {

    public static final int BATCH_SIZE = 25;

    private final AuctionDatabase db;
    private final Function<byte[], PriceKey> indexer;
    private final Executor database;
    private final Executor main;
    private final BooleanSupplier stop;
    private final Runnable finished;
    private final Logger logger;

    /** {@code finished}: called on a database thread once every listing has a key, also when all had one already. */
    public PriceKeyBackfill(AuctionDatabase db, Function<byte[], PriceKey> indexer, Executor database, Executor main,
                            BooleanSupplier stop, Runnable finished, Logger logger) {
        this.db = db;
        this.indexer = indexer;
        this.database = database;
        this.main = main;
        this.stop = stop;
        this.finished = finished;
        this.logger = logger;
    }

    public void start() {
        database.execute(() -> {
            try {
                read(db.listingsWithoutPriceKey(), 0);
            } catch (SQLException e) {
                failed(e);
            }
        });
    }

    // database thread
    private void read(List<String> ids, int from) throws SQLException {
        if (from >= ids.size()) {
            if (from > 0) logger.info("Prices: indexed " + ids.size() + " existing listing(s) by item.");
            finished.run();
            return;
        }
        if (stop.getAsBoolean()) return;
        Map<String, String> items = db.storedItems(ids.subList(from, Math.min(ids.size(), from + BATCH_SIZE)));
        main.execute(() -> index(ids, from, items));
    }

    private void index(List<String> ids, int from, Map<String, String> items) {
        if (stop.getAsBoolean()) return;
        Map<String, PriceKey> keys = new HashMap<>();
        items.forEach((id, item) -> {
            PriceKey key;
            try {
                key = indexer.apply(ItemSerialization.fromBase64(item));
            } catch (RuntimeException | LinkageError e) {
                // stored as "nothing compares", so it isn't read again on every start
                logger.log(Level.FINE, "Could not read the item of listing " + id, e);
                key = PriceKey.NONE;
            }
            keys.put(id, key);
        });
        database.execute(() -> {
            try {
                db.savePriceKeys(keys);
                read(ids, from + BATCH_SIZE);
            } catch (SQLException e) {
                failed(e);
            }
        });
    }

    private void failed(SQLException e) {
        logger.log(Level.WARNING, "Could not index existing listings by item. Price hints stay hidden until the next"
                + " start, which tries again.", e);
    }
}
