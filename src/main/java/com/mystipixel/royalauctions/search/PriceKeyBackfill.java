package com.mystipixel.royalauctions.search;

import com.mystipixel.royalauctions.data.AuctionDatabase;
import com.mystipixel.royalauctions.data.PriceKey;

import java.sql.SQLException;
import java.util.LinkedHashMap;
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
    private final Logger logger;
    private int indexed;

    public PriceKeyBackfill(AuctionDatabase db, Function<byte[], PriceKey> indexer, Executor database, Executor main,
                            BooleanSupplier stop, Logger logger) {
        this.db = db;
        this.indexer = indexer;
        this.database = database;
        this.main = main;
        this.stop = stop;
        this.logger = logger;
    }

    public void start() {
        next("");
    }

    private void next(String after) {
        if (stop.getAsBoolean()) return;
        database.execute(() -> {
            try {
                List<AuctionDatabase.StoredItem> batch = db.listingsWithoutPriceKey(after, BATCH_SIZE);
                if (!batch.isEmpty()) {
                    main.execute(() -> index(batch));
                } else if (indexed > 0) {
                    logger.info("Prices: indexed " + indexed + " existing listing(s) by item.");
                }
            } catch (SQLException e) {
                failed(e);
            }
        });
    }

    private void index(List<AuctionDatabase.StoredItem> batch) {
        if (stop.getAsBoolean()) return;
        Map<String, PriceKey> keys = new LinkedHashMap<>();
        for (AuctionDatabase.StoredItem listing : batch) {
            PriceKey key;
            try {
                key = indexer.apply(listing.itemData());
            } catch (RuntimeException | LinkageError e) {
                // stored as "nothing compares", so it isn't read again on every start
                logger.log(Level.FINE, "Could not read the item of listing " + listing.id(), e);
                key = PriceKey.NONE;
            }
            keys.put(listing.id(), key);
        }
        database.execute(() -> {
            try {
                db.savePriceKeys(keys);
                indexed += keys.size();
                next(batch.getLast().id());
            } catch (SQLException e) {
                failed(e);
            }
        });
    }

    private void failed(SQLException e) {
        logger.log(Level.WARNING, "Could not index existing listings by item; the next start tries again", e);
    }
}
