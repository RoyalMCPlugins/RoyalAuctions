package com.mystipixel.royalauctions.data;

import com.mystipixel.royalcommon.storage.DuplicateServerCheck;
import com.mystipixel.royalcommon.storage.DatabaseSettings;
import com.mystipixel.royalcommon.storage.Database;
import com.mystipixel.royalcommon.storage.Dialect;
import com.mystipixel.royalcommon.storage.Lease;
import com.mystipixel.royalcommon.storage.SchemaVersion;
import com.mystipixel.royalcommon.storage.TxRunner;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.bukkit.configuration.ConfigurationSection;

import java.io.File;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * All persistence, one JDBC/HikariCP implementation for both backends. Every method blocks and
 * must be called off the main thread ({@code AuctionService} schedules them).
 */
public final class AuctionDatabase {

    public enum Type {
        SQLITE, MYSQL
    }

    static final int SCHEMA_VERSION = 9;
    private static final int CHUNK = 500;
    private static final int LOCK_WAIT_SECONDS = 10;
    // A server that has not heartbeat for this long is gone; its row only mattered for /ah recovery.
    private static final long WORKER_RETENTION_MILLIS = 7L * 24 * 60 * 60 * 1000;

    private final File dataFolder;
    private final ConfigurationSection config;
    private final Logger logger;

    private Type type;
    HikariDataSource dataSource;
    private TxRunner runner;
    private AuctionTransactions transactions;

    public AuctionTransactions transactions() { return transactions; }

    public Type type() { return type; }

    public TxRunner tx() { return runner; }

    public AuctionDatabase(File dataFolder, ConfigurationSection storageConfig, Logger logger) {
        this.dataFolder = dataFolder;
        this.config = storageConfig;
        this.logger = logger;
    }

    public void init() throws SQLException {
        File sqliteFile = new File(dataFolder, config.getString("sqlite-file", "auctions.db"));
        this.type = typeOf(config.getString("type", "SQLITE"), sqliteFile, logger);

        HikariConfig hikari = new HikariConfig();
        hikari.setPoolName("RoyalAuctions");

        if (type == Type.MYSQL) {
            ConfigurationSection my = config.getConfigurationSection("mysql");
            String host = my.getString("host", "localhost");
            int port = my.getInt("port", 3306);
            String database = my.getString("database", "royalauctions");
            String props = my.getString("properties", DatabaseSettings.DEFAULT_MYSQL_PROPERTIES);
            registerDriver("com.mysql.cj.jdbc.Driver");
            hikari.setJdbcUrl("jdbc:mysql://" + host + ":" + port + "/" + database + "?" + props);
            hikari.setDriverClassName("com.mysql.cj.jdbc.Driver");
            hikari.setUsername(my.getString("username", "root"));
            hikari.setPassword(my.getString("password", ""));
            hikari.setMaximumPoolSize(Math.max(1, my.getInt("pool-size", 10)));
            // a server that hangs in the middle of a save must not hold up this one for InnoDB's 50 seconds
            hikari.setConnectionInitSql(Database.lockWaitSql(LOCK_WAIT_SECONDS));
        } else {
            if (!dataFolder.exists() && !dataFolder.mkdirs()) {
                logger.warning("Could not create plugin data folder: " + dataFolder);
            }
            registerDriver("org.sqlite.JDBC");
            hikari.setJdbcUrl("jdbc:sqlite:" + sqliteFile.getAbsolutePath());
            hikari.setDriverClassName("org.sqlite.JDBC");
            // SQLite is a single-writer engine; one pooled connection + WAL avoids SQLITE_BUSY.
            hikari.setMaximumPoolSize(1);
            hikari.setConnectionInitSql("PRAGMA synchronous=FULL");
        }

        this.dataSource = new HikariDataSource(hikari);
        try {
            if (type == Type.SQLITE) {
                try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
                    s.execute("PRAGMA journal_mode=WAL");
                }
            }
            runner = new TxRunner(dataSource);
            transactions = new AuctionTransactions(runner);
            if (type == Type.MYSQL) duplicateServerCheck("").createTable();
            migrate();
            transactions.init();
        } catch (SQLException | RuntimeException e) {
            dataSource.close();
            throw e;
        }
        logger.info("Connected to " + type + " storage.");
    }

    /** {@code storage.type}; mariadb is the same as mysql, and anything unknown stays on SQLite with an error. */
    static Type typeOf(String raw, File sqliteFile, Logger logger) {
        String type = raw.trim().toUpperCase(Locale.ROOT);
        switch (type) {
            case "MYSQL" -> {
                return Type.MYSQL;
            }
            case "MARIADB" -> {
                if (sqliteFile.exists()) {
                    // versions up to 2026.52.3 used the file without a word when they read MARIADB
                    logger.warning("storage.type is MARIADB, so the auction house is kept in that database. "
                            + sqliteFile.getName() + " in this folder is not read any more. If your listings are"
                            + " missing, they are in that file: set storage.type to SQLITE to go on using it.");
                }
                return Type.MYSQL;
            }
            case "SQLITE" -> {
                return Type.SQLITE;
            }
            default -> {
                logger.severe("storage.type '" + raw + "' is not a storage type: use SQLITE, MYSQL or MARIADB."
                        + " Using SQLITE (" + sqliteFile.getName() + ") until it is fixed.");
                return Type.SQLITE;
            }
        }
    }

    // Servers sharing a MySQL database that start together take turns here; the second finds nothing to do.
    private void migrate() throws SQLException {
        int before = new SchemaVersion(runner, "ra").ensure(SCHEMA_VERSION, (c, dialect, from, to) -> {
            if (from < 1) {
                createSchema(c);
                transactions.createTables(c);
            }
            if (from < 2) {
                try (Statement st = c.createStatement()) {
                    // Price sorts and category pages read in index order instead of sorting every match.
                    createIndex(st, "idx_ra_listings_status_price", "ra_listings(status, price)");
                    createIndex(st, "idx_ra_listings_status_category_created", "ra_listings(status, category, created_at)");
                    createIndex(st, "idx_ra_listings_status_category_price", "ra_listings(status, category, price)");
                    // The recovery poll steps over held sale payouts by note; a prefix keeps MySQL's key short.
                    createIndex(st, "idx_ra_operations_state_note", dialect == Dialect.MYSQL
                            ? "ra_operations(state, note(32))" : "ra_operations(state, note)");
                    createIndex(st, "idx_ra_operations_player", "ra_operations(player_id, state)");
                    createIndex(st, "idx_ra_bids_bidder_listing", "ra_bids(bidder_id, listing_id)");
                    createIndex(st, "idx_ra_events_created", "ra_events(created_at)");
                }
            }
            if (from < 3) {
                try (Statement st = c.createStatement()) {
                    // Rows from before currencies were all Vault money.
                    String currency = "VARCHAR(32) NOT NULL DEFAULT 'money'";
                    addColumn(st, "ra_listings", "currency", currency);
                    addColumn(st, "ra_operations", "currency", currency);
                    addColumn(st, "ra_events", "currency", currency);
                    // Price sorts group listings by currency, then order by price within each.
                    createIndex(st, "idx_ra_listings_status_currency_price", "ra_listings(status, currency, price)");
                    createIndex(st, "idx_ra_listings_status_category_currency_price",
                            "ra_listings(status, category, currency, price)");
                }
            }
            if (from < 4) {
                try (Statement st = c.createStatement()) {
                    // What a price sort orders by: the BIN price, or an auction's current bid once it has one.
                    addColumn(st, "ra_listings", "sort_price", "DOUBLE PRECISION");
                    st.executeUpdate("UPDATE ra_listings SET sort_price=CASE WHEN bid_count>0 AND current_bid>price "
                            + "THEN current_bid ELSE price END");
                    createIndex(st, "idx_ra_listings_status_currency_sort", "ra_listings(status, currency, sort_price)");
                    createIndex(st, "idx_ra_listings_status_category_currency_sort",
                            "ra_listings(status, category, currency, sort_price)");
                }
            }
            if (from < 5) {
                try (Statement st = c.createStatement()) {
                    // Sale tax terms a listing was created with (NULL = untaxed, every older listing),
                    // and the tax taken when it sold.
                    addColumn(st, "ra_listings", "tax_rate", "DOUBLE PRECISION");
                    addColumn(st, "ra_listings", "tax_minimum", "DOUBLE PRECISION");
                    addColumn(st, "ra_listings", "tax_multiplier", "DOUBLE PRECISION");
                    addColumn(st, "ra_listings", "tax_scale", "INT");
                    addColumn(st, "ra_listings", "tax_paid", "DOUBLE PRECISION");
                }
            }
            if (from < 6) {
                try (Statement st = c.createStatement()) {
                    // Items staff banned with /ah admin ban.
                    st.executeUpdate("CREATE TABLE IF NOT EXISTS ra_banned_items (item_key VARCHAR(190) PRIMARY KEY, "
                            + "banned_by VARCHAR(64) NOT NULL, created_at BIGINT NOT NULL)");
                }
            }
            if (from < 7) {
                try (Statement st = c.createStatement()) {
                    // What the leader of an auction paid to raise their own bid; NULL = the bid was paid in full,
                    // as every earlier one was, so the bid before it is refunded.
                    addColumn(st, "ra_operations", "raise_paid", "DOUBLE PRECISION");
                    // Which listings sell the same item (PriceKey) and how many of it. NULL = not indexed yet,
                    // '' = an item that has no comparable price.
                    addColumn(st, "ra_listings", "price_key", "VARCHAR(190)");
                    addColumn(st, "ra_listings", "quantity", "INT");
                    createIndex(st, "idx_ra_listings_price_key", "ra_listings(price_key, status, currency, sold_at)");
                }
            }
            if (from < 8) {
                try (Statement st = c.createStatement()) {
                    // The RoyalSkyblock profile that listed, bid, bought or is owed. NULL = the player on any profile:
                    // every row from before this, and every one made on a server without profiles.
                    addColumn(st, "ra_listings", "seller_profile", "CHAR(36)");
                    addColumn(st, "ra_listings", "bidder_profile", "CHAR(36)");
                    addColumn(st, "ra_collection", "profile_id", "CHAR(36)");
                    addColumn(st, "ra_operations", "profile_id", "CHAR(36)");
                }
            }
            if (from < 9) {
                try (Statement st = c.createStatement()) {
                    // The profile a bid was made on and a notice is about. Of the bids up to now only a leading one tells.
                    addColumn(st, "ra_bids", "profile_id", "CHAR(36)");
                    addColumn(st, "ra_events", "profile_id", "CHAR(36)");
                    st.executeUpdate("UPDATE ra_bids SET profile_id=(SELECT l.bidder_profile FROM ra_listings l WHERE l.id=ra_bids.listing_id) "
                            + "WHERE listing_id IN (SELECT id FROM ra_listings WHERE status='ACTIVE' AND bidder_profile IS NOT NULL "
                            + "AND top_bidder_id=ra_bids.bidder_id)");
                    // asked for every player who joins a server with profiles
                    createIndex(st, "idx_ra_listings_top_bidder", "ra_listings(top_bidder_id, status)");
                }
            }
        });
        if (before < SCHEMA_VERSION) {
            logger.info("Database schema migrated from version " + before + " to " + SCHEMA_VERSION + ".");
        }
        lease("").createTable();
    }

    /** A lease on this database, for the jobs only one server should run (expiry and pruning). */
    public Lease lease(String serverId) {
        return new Lease(runner, "ra", serverId);
    }

    /** Reports another running server that uses the same server id, as a copied server folder does. */
    public DuplicateServerCheck duplicateServerCheck(String serverId) {
        return new DuplicateServerCheck(runner, "ra", serverId, logger);
    }

    private void registerDriver(String driverClass) {
        // Paper's library loader puts the JDBC driver on this plugin's classloader; forcing the
        // class to load here registers it with DriverManager before Hikari asks for a connection.
        try {
            Class.forName(driverClass, true, getClass().getClassLoader());
        } catch (ClassNotFoundException e) {
            logger.log(Level.WARNING, "JDBC driver not found on classpath: " + driverClass, e);
        }
    }

    public int poolSize() {
        return dataSource.getMaximumPoolSize();
    }

    public void close() {
        if (dataSource != null && !dataSource.isClosed()) {
            dataSource.close();
        }
    }

    private String bigText() {
        return type == Type.MYSQL ? "LONGTEXT" : "TEXT";
    }

    private void createSchema(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS ra_listings ("
                    + "id CHAR(36) PRIMARY KEY,"
                    + "seller_id CHAR(36) NOT NULL,"
                    + "seller_name VARCHAR(32) NOT NULL,"
                    + "item_data " + bigText() + " NOT NULL,"
                    + "display_name VARCHAR(256) NOT NULL,"
                    + "category VARCHAR(64) NOT NULL,"
                    + "tier VARCHAR(32),"
                    + "type VARCHAR(16) NOT NULL DEFAULT 'BIN',"
                    + "price DOUBLE PRECISION NOT NULL,"
                    + "current_bid DOUBLE PRECISION,"
                    + "top_bidder_id CHAR(36),"
                    + "top_bidder_name VARCHAR(32),"
                    + "bid_count INT NOT NULL DEFAULT 0,"
                    + "created_at BIGINT NOT NULL,"
                    + "expires_at BIGINT NOT NULL,"
                    + "status VARCHAR(16) NOT NULL,"
                    + "buyer_id CHAR(36),"
                    + "sold_at BIGINT)");
            // A NULL tier on older rows means "no rarity".
            addColumn(st, "ra_listings", "tier", "VARCHAR(32)");
            addColumn(st, "ra_listings", "type", "VARCHAR(16) NOT NULL DEFAULT 'BIN'");
            addColumn(st, "ra_listings", "current_bid", "DOUBLE PRECISION");
            addColumn(st, "ra_listings", "top_bidder_id", "CHAR(36)");
            addColumn(st, "ra_listings", "top_bidder_name", "VARCHAR(32)");
            addColumn(st, "ra_listings", "bid_count", "INT NOT NULL DEFAULT 0");
            // Search text for the item's enchantments. NULL = not indexed yet (rows from older versions).
            addColumn(st, "ra_listings", "enchantments", bigText());
            // Category and tier ids are compared exactly (so the browse filters can use an index);
            // new rows are stored lowercase, and rows from older versions are brought in line here.
            st.executeUpdate("UPDATE ra_listings SET category=LOWER(category) WHERE category<>LOWER(category)");
            st.executeUpdate("UPDATE ra_listings SET tier=LOWER(tier) WHERE tier IS NOT NULL AND tier<>LOWER(tier)");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS ra_collection ("
                    + "id CHAR(36) PRIMARY KEY,"
                    + "owner_id CHAR(36) NOT NULL,"
                    + "item_data " + bigText() + " NOT NULL,"
                    + "reason VARCHAR(16) NOT NULL,"
                    + "created_at BIGINT NOT NULL)");
            // Every bid ever placed: ra_listings only keeps the current top bidder, and "auctions I've
            // bid on" must include ones the player was outbid on.
            st.executeUpdate("CREATE TABLE IF NOT EXISTS ra_bids ("
                    + "id " + autoIncrementPk() + ","
                    + "listing_id CHAR(36) NOT NULL,"
                    + "bidder_id CHAR(36) NOT NULL,"
                    + "bidder_name VARCHAR(32) NOT NULL,"
                    + "amount DOUBLE PRECISION NOT NULL,"
                    + "created_at BIGINT NOT NULL)");
            createIndex(st, "idx_ra_listings_status", "ra_listings(status)");
            createIndex(st, "idx_ra_listings_seller", "ra_listings(seller_id)");
            createIndex(st, "idx_ra_collection_owner", "ra_collection(owner_id)");
            // Composites matching how the hot queries filter and sort.
            createIndex(st, "idx_ra_listings_status_created", "ra_listings(status, created_at)");
            createIndex(st, "idx_ra_listings_status_seller", "ra_listings(status, seller_id)");
            createIndex(st, "idx_ra_listings_status_expires", "ra_listings(status, expires_at)");
            createIndex(st, "idx_ra_listings_status_category", "ra_listings(status, category)");
            createIndex(st, "idx_ra_listings_status_tier", "ra_listings(status, tier)");
            createIndex(st, "idx_ra_collection_owner_created", "ra_collection(owner_id, created_at)");
            createIndex(st, "idx_ra_bids_bidder", "ra_bids(bidder_id)");
            createIndex(st, "idx_ra_bids_listing", "ra_bids(listing_id)");
            // Events that happened to offline players, drained on their next join.
            st.executeUpdate("CREATE TABLE IF NOT EXISTS ra_events ("
                    + "id " + autoIncrementPk() + ","
                    + "player_id CHAR(36) NOT NULL,"
                    + "type VARCHAR(16) NOT NULL,"
                    + "item VARCHAR(256),"
                    + "amount DOUBLE PRECISION NOT NULL,"
                    + "created_at BIGINT NOT NULL)");
            createIndex(st, "idx_ra_events_player", "ra_events(player_id)");
        }
    }

    private String autoIncrementPk() {
        return type == Type.MYSQL ? "BIGINT PRIMARY KEY AUTO_INCREMENT" : "INTEGER PRIMARY KEY AUTOINCREMENT";
    }

    private void addColumn(Statement st, String table, String column, String definition) throws SQLException {
        // Check the metadata rather than ALTERing and swallowing the error, which hides a failed
        // migration. Scope to this database: a null catalog means "every database" to Connector/J.
        // '_' is a metadata wildcard, so names are compared exactly. Failures stop startup.
        Connection c = st.getConnection();
        try (ResultSet rs = c.getMetaData().getColumns(c.getCatalog(), null, table, column)) {
            while (rs.next()) {
                if (table.equalsIgnoreCase(rs.getString("TABLE_NAME"))
                        && column.equalsIgnoreCase(rs.getString("COLUMN_NAME"))) {
                    return;
                }
            }
        }
        try {
            st.executeUpdate("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
        } catch (SQLException e) {
            throw new SQLException("Migration failed: could not add " + table + "." + column + ": " + e.getMessage(), e);
        }
        logger.info("Migrated " + table + ": added column " + column + ".");
    }

    // A failure stops the migration: the schema version is only stamped once every index exists.
    private void createIndex(Statement st, String name, String target) throws SQLException {
        // MySQL lacks CREATE INDEX IF NOT EXISTS on older versions, so fall back to a plain CREATE.
        try {
            st.executeUpdate("CREATE INDEX IF NOT EXISTS " + name + " ON " + target);
        } catch (SQLException unsupported) {
            try {
                st.executeUpdate("CREATE INDEX " + name + " ON " + target);
            } catch (SQLException e) {
                if (!alreadyExists(e)) {
                    throw e;
                }
            }
        }
    }

    // MySQL error 1061, or SQLite's message.
    private static boolean alreadyExists(SQLException e) {
        if (e.getErrorCode() == 1061) {
            return true;
        }
        String message = e.getMessage();
        return message != null && message.toLowerCase(java.util.Locale.ROOT).contains("already exists");
    }

    static void insertListing(Connection c, Listing l, ListingStatus status) throws SQLException {
        String sql = "INSERT INTO ra_listings "
                + "(id,seller_id,seller_name,item_data,display_name,category,tier,type,price,"
                + "current_bid,top_bidder_id,top_bidder_name,bid_count,created_at,expires_at,status,enchantments,currency,sort_price,price_key,quantity,seller_profile,bidder_profile) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, l.id().toString());
            ps.setString(2, l.sellerId().toString());
            ps.setString(3, l.sellerName());
            ps.setString(4, ItemSerialization.toBase64(l.itemData()));
            ps.setString(5, l.displayName());
            ps.setString(6, l.category() == null ? null : l.category().toLowerCase(Locale.ROOT));
            ps.setString(7, l.tier() == null ? null : l.tier().toLowerCase(Locale.ROOT));
            ps.setString(8, l.type().name());
            ps.setDouble(9, l.price());
            ps.setDouble(10, l.currentBid());
            ps.setString(11, l.topBidderId() == null ? null : l.topBidderId().toString());
            ps.setString(12, l.topBidderName());
            ps.setInt(13, l.bidCount());
            ps.setLong(14, l.createdAt());
            ps.setLong(15, l.expiresAt());
            ps.setString(16, status.name());
            ps.setString(17, l.enchantmentIndex());
            ps.setString(18, l.currency());
            ps.setDouble(19, l.hasBids() ? Math.max(l.price(), l.currentBid()) : l.price());
            ps.setString(20, l.priceKey());
            ps.setObject(21, l.priceKey() == null ? null : l.quantity());
            ps.setString(22, l.sellerProfile() == null ? null : l.sellerProfile().toString());
            ps.setString(23, l.bidderProfile() == null ? null : l.bidderProfile().toString());
            ps.executeUpdate();
        }
    }

    /** A listing's id and serialized item, as read for indexing. */
    public record StoredItem(String id, byte[] itemData) { }

    /** Active listings with no enchantment index yet, in id order after {@code afterId}. */
    public List<StoredItem> listingsWithoutEnchantmentIndex(String afterId, int limit) throws SQLException {
        List<StoredItem> out = new ArrayList<>();
        String sql = "SELECT id,item_data FROM ra_listings WHERE status='ACTIVE' AND enchantments IS NULL AND id > ? "
                + "ORDER BY id LIMIT ?";
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, afterId);
            ps.setInt(2, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new StoredItem(rs.getString("id"), ItemSerialization.fromBase64(rs.getString("item_data"))));
                }
            }
        }
        return out;
    }

    /** Store enchantment indexes by listing id in one transaction. Rows indexed meanwhile are left alone. */
    public void saveEnchantmentIndexes(java.util.Map<String, String> indexes) throws SQLException {
        if (indexes.isEmpty()) {
            return;
        }
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE ra_listings SET enchantments=? WHERE id=? AND enchantments IS NULL")) {
                for (var entry : indexes.entrySet()) {
                    ps.setString(1, entry.getValue());
                    ps.setString(2, entry.getKey());
                    ps.addBatch();
                }
                ps.executeBatch();
                c.commit();
            } catch (SQLException e) { c.rollback(); throw e; }
            finally { c.setAutoCommit(true); }
        }
    }

    public List<Listing> activeListings() throws SQLException {
        List<Listing> out = new ArrayList<>();
        String sql = "SELECT * FROM ra_listings WHERE status='ACTIVE' ORDER BY created_at DESC";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(mapListing(rs));
            }
        }
        return out;
    }

    /**
     * One page of active listings matching {@code query}, plus the total number of matches. Each
     * ordering ends with the id so listings with equal keys keep a stable position between pages.
     */
    public ListingPage browse(ListingQuery query, int page, int perPage) throws SQLException {
        return browse(query, page, perPage, -1);
    }

    /**
     * As {@link #browse(ListingQuery, int, int)}, but a positive {@code knownTotal} (from an earlier page of
     * the same filters) skips the count. The page itself corrects it when the results end sooner or later.
     */
    public ListingPage browse(ListingQuery query, int page, int perPage, int knownTotal) throws SQLException {
        List<Object> params = new ArrayList<>();
        String where = buildWhere(query, params, System.currentTimeMillis());

        int total = knownTotal;
        if (total <= 0) {
            try (Connection c = dataSource.getConnection();
                 PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM ra_listings " + where)) {
                bindAll(ps, params);
                try (ResultSet rs = ps.executeQuery()) {
                    total = rs.next() ? rs.getInt(1) : 0;
                }
            }
        }
        if (total == 0) {
            return ListingPage.empty();
        }

        int size = Math.max(1, perPage);
        int offset = Math.max(0, page) * size;
        List<Listing> rows = new ArrayList<>();
        String sql = "SELECT * FROM ra_listings " + where + " ORDER BY " + orderBy(query.sort())
                + " LIMIT ? OFFSET ?";
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            int index = bindAll(ps, params);
            ps.setInt(index++, size);
            ps.setInt(index, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(mapListing(rs));
                }
            }
        }
        if (knownTotal > 0) {
            if (rows.isEmpty() && offset > 0) {
                return browse(query, page, perPage, -1);
            }
            total = rows.size() < size ? offset + rows.size() : Math.max(total, offset + rows.size());
        }
        return new ListingPage(rows, total);
    }

    // now: listings past their end time are left out even before the expiry sweep settles them
    static String buildWhere(ListingQuery query, List<Object> params, long now) {
        StringBuilder where = new StringBuilder("WHERE status='ACTIVE' AND expires_at > ?");
        params.add(now);
        // Ids are stored lowercase; wrapping the column in LOWER() would defeat the index.
        if (query.category() != null) {
            where.append(" AND category = ?");
            params.add(query.category().toLowerCase(Locale.ROOT));
        }
        if (query.tier() != null) {
            where.append(" AND tier = ?");
            params.add(query.tier().toLowerCase(Locale.ROOT));
        }
        if (query.type() != null) {
            where.append(" AND type = ?");
            params.add(query.type().name());
        }
        if (query.seller() != null) {
            where.append(" AND LOWER(seller_name) = ?");
            params.add(query.seller().toLowerCase(Locale.ROOT));
        }
        // the price shown: an auction's current bid once it has one
        if (query.minPrice() != null) {
            where.append(" AND COALESCE(sort_price, price) >= ?");
            params.add(query.minPrice());
        }
        if (query.maxPrice() != null) {
            where.append(" AND COALESCE(sort_price, price) <= ?");
            params.add(query.maxPrice());
        }
        if (query.search() != null) {
            where.append(" AND (LOWER(display_name) LIKE ? ESCAPE '!'");
            params.add("%" + escapeLike(query.search().toLowerCase(Locale.ROOT)) + "%");
            if (!query.searchItemNames().isEmpty()) {
                where.append(" OR LOWER(display_name) IN (")
                        .append(String.join(",", java.util.Collections.nCopies(query.searchItemNames().size(), "?")))
                        .append(")");
                params.addAll(query.searchItemNames());
            }
            for (String token : query.searchEnchantments()) {
                where.append(" OR enchantments LIKE ? ESCAPE '!'");
                params.add("%" + escapeLike(token) + "%");
            }
            where.append(")");
        }
        return where.toString();
    }

    // '!' escapes LIKE wildcards because a backslash is not portable between MySQL and SQLite literals.
    private static String escapeLike(String input) {
        StringBuilder out = new StringBuilder(input.length());
        for (char ch : input.toCharArray()) {
            if (ch == '!' || ch == '%' || ch == '_') {
                out.append('!');
            }
            out.append(ch);
        }
        return out.toString();
    }

    // Fixed whitelist: never interpolates caller input.
    private static String orderBy(SortOrder sort) {
        return switch (sort) {
            case OLDEST -> "created_at ASC, id ASC";
            // Prices in different currencies don't compare, so each currency's listings stay together.
            // sort_price is the current bid of an auction that has bids, so a 1-coin start with a big bid sorts by the bid.
            case PRICE_LOW -> "currency ASC, sort_price ASC, id ASC";
            case PRICE_HIGH -> "currency ASC, sort_price DESC, id ASC";
            case ENDING_SOON -> "expires_at ASC, id ASC";
            case NEWEST -> "created_at DESC, id ASC";
        };
    }

    // Returns the next free index.
    private static int bindAll(PreparedStatement ps, List<Object> params) throws SQLException {
        int index = 1;
        for (Object param : params) {
            ps.setObject(index++, param);
        }
        return index;
    }

    /** A player as the auction house has them: their name when they last sold, bid or had something settled. */
    public record KnownPlayer(UUID id, String name) {}

    /** The newest seller called {@code name} (any case) with an active listing, from whichever server, or null. */
    public KnownPlayer activeSellerNamed(String name) throws SQLException {
        String sql = "SELECT seller_id,seller_name FROM ra_listings WHERE status='ACTIVE' AND LOWER(seller_name)=? ORDER BY created_at DESC LIMIT 1";
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, name.toLowerCase(Locale.ROOT));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new KnownPlayer(UUID.fromString(rs.getString(1)), rs.getString(2)) : null;
            }
        }
    }

    /** Everyone stored under {@code name} (any case) in listings, bids and operations. Reads whole tables: for staff only. */
    public java.util.Set<UUID> playersNamed(String name) throws SQLException {
        java.util.Set<UUID> out = new java.util.LinkedHashSet<>();
        // Not one UNION: tables made under different database defaults can have collations that don't mix.
        try (Connection c = dataSource.getConnection()) {
            for (String sql : List.of("SELECT DISTINCT seller_id FROM ra_listings WHERE LOWER(seller_name)=?",
                    "SELECT DISTINCT bidder_id FROM ra_bids WHERE LOWER(bidder_name)=?",
                    "SELECT DISTINCT player_id FROM ra_operations WHERE LOWER(player_name)=?")) {
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    ps.setString(1, name.toLowerCase(Locale.ROOT));
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) out.add(UUID.fromString(rs.getString(1)));
                    }
                }
            }
        }
        return out;
    }

    public List<Listing> activeListingsBySeller(UUID sellerId) throws SQLException {
        List<Listing> out = new ArrayList<>();
        String sql = "SELECT * FROM ra_listings WHERE status='ACTIVE' AND seller_id=? ORDER BY created_at DESC";
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, sellerId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapListing(rs));
                }
            }
        }
        return out;
    }

    /**
     * Active auctions this player has bid on, winning or outbid, from {@code profile} (null: a server without
     * profiles) or before bids knew theirs. Only knows bids placed since {@code ra_bids} existed.
     */
    public List<Listing> activeListingsBidOnBy(UUID bidderId, UUID profile) throws SQLException {
        List<Listing> out = new ArrayList<>();
        String sql = "SELECT l.* FROM ra_listings l WHERE l.status='ACTIVE' AND EXISTS ("
                + "SELECT 1 FROM ra_bids b WHERE b.listing_id = l.id AND b.bidder_id = ? AND " + BID_ON + ") "
                + "ORDER BY l.expires_at ASC";
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, bidderId.toString());
            ps.setString(2, profile == null ? null : profile.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapListing(rs));
                }
            }
        }
        return out;
    }

    /** What the hub shows: active auctions the player bid on, how many of those they lead, and their own active listings. */
    public record HubCounts(int bids, int winning, int selling) { }

    private static final String BID_ON = "(b.profile_id IS NULL OR b.profile_id=?)";

    /** How many active auctions the player bid on from any profile that isn't deleted. */
    public int countBidOnBy(UUID bidder) throws SQLException {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT COUNT(DISTINCT b.listing_id) FROM ra_bids b JOIN ra_listings l ON l.id=b.listing_id "
                        + "WHERE b.bidder_id=? AND l.status='ACTIVE' AND (b.profile_id IS NULL OR b.profile_id<>?)")) {
            ps.setString(1, bidder.toString());
            ps.setString(2, AuctionTransactions.GONE.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    /** {@code profile}: the one the player is on, null on a server without profiles. */
    public HubCounts hubCounts(UUID player, UUID profile) throws SQLException {
        String bidOn = "FROM ra_listings l WHERE l.status='ACTIVE' AND l.id IN "
                + "(SELECT b.listing_id FROM ra_bids b WHERE b.bidder_id=? AND " + BID_ON + ")";
        String sql = "SELECT (SELECT COUNT(*) " + bidOn + "), (SELECT COUNT(*) " + bidOn + " AND l.top_bidder_id=? AND " + AuctionTransactions.on("l.bidder_profile") + "), "
                + "(SELECT COUNT(*) FROM ra_listings WHERE status='ACTIVE' AND seller_id=? AND " + AuctionTransactions.on("seller_profile") + ")";
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            String id = player.toString();
            String on = profile == null ? null : profile.toString();
            String[] args = {id, on, id, on, id, on, on, id, on, on};
            for (int i = 0; i < args.length; i++) {
                ps.setString(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return new HubCounts(rs.getInt(1), rs.getInt(2), rs.getInt(3));
            }
        }
    }

    /** The bid state of these listings as stored now; ids no longer stored are left out. */
    public Map<UUID, BidState> bidStates(Collection<UUID> listings) throws SQLException {
        Map<UUID, BidState> out = new HashMap<>();
        List<UUID> all = List.copyOf(listings);
        try (Connection c = dataSource.getConnection()) {
            for (int from = 0; from < all.size(); from += CHUNK) {
                List<UUID> chunk = all.subList(from, Math.min(all.size(), from + CHUNK));
                String sql = "SELECT id,status,current_bid,top_bidder_id,top_bidder_name,bid_count,expires_at,bidder_profile FROM ra_listings "
                        + "WHERE id IN (" + String.join(",", Collections.nCopies(chunk.size(), "?")) + ")";
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    for (int i = 0; i < chunk.size(); i++) {
                        ps.setString(i + 1, chunk.get(i).toString());
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String bidder = rs.getString("top_bidder_id");
                            out.put(UUID.fromString(rs.getString("id")), new BidState(ListingStatus.valueOf(rs.getString("status")),
                                    rs.getDouble("current_bid"), bidder == null ? null : UUID.fromString(bidder),
                                    rs.getString("top_bidder_name"), rs.getInt("bid_count"), rs.getLong("expires_at"), uuid(rs.getString("bidder_profile"))));
                        }
                    }
                }
            }
        }
        return out;
    }

    /** The last {@code limit} bids of each listing, newest first; listings without bids are left out. */
    public Map<UUID, List<PlacedBid>> recentBids(Collection<UUID> listings, int limit) throws SQLException {
        Map<UUID, List<PlacedBid>> out = new HashMap<>();
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT bidder_id,bidder_name,amount,created_at FROM ra_bids WHERE listing_id=? ORDER BY id DESC LIMIT ?")) {
            for (UUID listing : listings) {
                ps.setString(1, listing.toString());
                ps.setInt(2, limit);
                List<PlacedBid> bids = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        bids.add(new PlacedBid(UUID.fromString(rs.getString(1)), rs.getString(2), rs.getDouble(3), rs.getLong(4)));
                    }
                }
                if (!bids.isEmpty()) out.put(listing, List.copyOf(bids));
            }
        }
        return out;
    }

    /** What one of the item with this {@link PriceKey} goes for in the currency. */
    public ItemPrices prices(String priceKey, String currency) throws SQLException {
        if (priceKey == null || priceKey.isEmpty()) {
            return ItemPrices.NONE;
        }
        OptionalDouble lowest = OptionalDouble.empty(), last = OptionalDouble.empty();
        long soldAt = 0;
        try (Connection c = dataSource.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement("SELECT MIN(price/quantity) FROM ra_listings WHERE price_key=? "
                    + "AND status='ACTIVE' AND currency=? AND type='BIN' AND quantity>0 AND expires_at>?")) {
                ps.setString(1, priceKey);
                ps.setString(2, currency);
                ps.setLong(3, System.currentTimeMillis());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        double price = rs.getDouble(1);
                        if (!rs.wasNull()) lowest = OptionalDouble.of(price);
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT (CASE WHEN type='AUCTION' THEN current_bid ELSE price END)/quantity,"
                    + "sold_at FROM ra_listings WHERE price_key=? AND status='SOLD' AND currency=? AND quantity>0 "
                    + "ORDER BY sold_at DESC LIMIT 1")) {
                ps.setString(1, priceKey);
                ps.setString(2, currency);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        last = OptionalDouble.of(rs.getDouble(1));
                        soldAt = rs.getLong(2);
                    }
                }
            }
        }
        return new ItemPrices(lowest, last, soldAt);
    }

    /** Ids of the active and sold listings with no price key yet. */
    public List<String> listingsWithoutPriceKey() throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT id FROM ra_listings WHERE price_key IS NULL AND status IN ('ACTIVE','SOLD')");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(rs.getString(1));
        }
        return out;
    }

    /** The items of these listings as stored (Base64, not decoded), by listing id. */
    public Map<String, String> storedItems(List<String> ids) throws SQLException {
        Map<String, String> out = new HashMap<>();
        if (ids.isEmpty()) return out;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT id,item_data FROM ra_listings WHERE id IN (" + String.join(",", Collections.nCopies(ids.size(), "?")) + ")")) {
            for (int i = 0; i < ids.size(); i++) ps.setString(i + 1, ids.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.put(rs.getString(1), rs.getString(2));
            }
        }
        return out;
    }

    /** Stores price keys by listing id in one transaction. Rows indexed meanwhile are left alone. */
    public void savePriceKeys(Map<String, PriceKey> keys) throws SQLException {
        if (keys.isEmpty()) {
            return;
        }
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE ra_listings SET price_key=?,quantity=? WHERE id=? AND price_key IS NULL")) {
                for (var entry : keys.entrySet()) {
                    ps.setString(1, entry.getValue().key());
                    ps.setInt(2, entry.getValue().quantity());
                    ps.setString(3, entry.getKey());
                    ps.addBatch();
                }
                ps.executeBatch();
                c.commit();
            } catch (SQLException e) { c.rollback(); throw e; }
            finally { c.setAutoCommit(true); }
        }
    }

    /** New categories by listing id, in one transaction. */
    public void updateCategories(java.util.Map<UUID, String> categories) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("UPDATE ra_listings SET category=? WHERE id=?")) {
                for (var entry : categories.entrySet()) {
                    ps.setString(1, entry.getValue().toLowerCase(Locale.ROOT));
                    ps.setString(2, entry.getKey().toString());
                    ps.addBatch();
                }
                ps.executeBatch();
                c.commit();
            } catch (SQLException e) { c.rollback(); throw e; }
            finally { c.setAutoCommit(true); }
        }
    }

    public int countActiveBySeller(UUID sellerId) throws SQLException {
        String sql = "SELECT COUNT(*) FROM ra_listings WHERE status='ACTIVE' AND seller_id=?";
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, sellerId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    public int countActive() throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM ra_listings WHERE status='ACTIVE'");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    public Optional<Listing> getListing(UUID id) throws SQLException {
        String sql = "SELECT * FROM ra_listings WHERE id=?";
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, id.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapListing(rs)) : Optional.empty();
            }
        }
    }

    /** Ids of the active listings, of one seller or (null) of everyone. */
    public List<UUID> activeListingIds(UUID seller) throws SQLException {
        List<UUID> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT id FROM ra_listings WHERE status='ACTIVE'" + (seller == null ? "" : " AND seller_id=?"))) {
            if (seller != null) ps.setString(1, seller.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(UUID.fromString(rs.getString(1)));
            }
        }
        return out;
    }

    public List<String> bannedItems() throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT item_key FROM ra_banned_items");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(rs.getString(1));
        }
        return out;
    }

    /** @return false when it was already banned */
    public boolean banItem(String key, String by) throws SQLException {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ra_banned_items (item_key, banned_by, created_at) VALUES (?,?,?)")) {
            ps.setString(1, key);
            ps.setString(2, by);
            ps.setLong(3, System.currentTimeMillis());
            ps.executeUpdate();
            return true;
        } catch (SQLException e) {
            if (AuctionTransactions.duplicate(e)) return false;
            throw e;
        }
    }

    /** @return false when it was not banned */
    public boolean unbanItem(String key) throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("DELETE FROM ra_banned_items WHERE item_key=?")) {
            ps.setString(1, key);
            return ps.executeUpdate() > 0;
        }
    }

    /** The sale tax taken when the listing sold; 0 for an untaxed or unsold listing. */
    public double taxPaid(UUID listing) throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT tax_paid FROM ra_listings WHERE id=?")) {
            ps.setString(1, listing.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getDouble(1) : 0;
            }
        }
    }

    /** Sets sort_price on active rows written without it (an older server on the same MySQL database). */
    public void fillMissingSortPrices() throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.executeUpdate("UPDATE ra_listings SET sort_price=CASE WHEN bid_count>0 AND current_bid>price "
                    + "THEN current_bid ELSE price END WHERE status='ACTIVE' AND sort_price IS NULL");
        }
    }

    /** At most {@code limit} listings past their end time, oldest first. */
    public List<Listing> dueExpirations(long now, int limit) throws SQLException {
        return dueExpirations(now, Long.MIN_VALUE, "", limit);
    }

    /** As {@link #dueExpirations(long, int)}, after the listing at ({@code afterExpiry}, {@code afterId}) in that order. */
    public List<Listing> dueExpirations(long now, long afterExpiry, String afterId, int limit) throws SQLException {
        List<Listing> out = new ArrayList<>();
        String sql = "SELECT * FROM ra_listings WHERE status='ACTIVE' AND expires_at<=? "
                + "AND (expires_at>? OR (expires_at=? AND id>?)) ORDER BY expires_at, id LIMIT ?";
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, now);
            ps.setLong(2, afterExpiry);
            ps.setLong(3, afterExpiry);
            ps.setString(4, afterId);
            ps.setInt(5, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapListing(rs));
                }
            }
        }
        return out;
    }

    /**
     * Prunes closed listings older than {@code cutoff}, orphaned bids, stale offline events, finished
     * operations and servers that stopped heartbeating a week ago.
     * Returns how many listings went. EXPIRED/CANCELLED rows have no closure stamp, so
     * {@code expires_at} stands in for it (at most one listing duration off).
     */
    public int pruneClosed(long cutoff) throws SQLException {
        int removed;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "DELETE FROM ra_listings WHERE status IN ('SOLD','EXPIRED','CANCELLED') AND COALESCE(sold_at, expires_at) < ? AND NOT EXISTS (SELECT 1 FROM ra_operations o WHERE o.listing_id=ra_listings.id AND o.state<>'DONE')")) {
            ps.setLong(1, cutoff);
            removed = ps.executeUpdate();
        }
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.executeUpdate("DELETE FROM ra_bids WHERE NOT EXISTS "
                    + "(SELECT 1 FROM ra_listings l WHERE l.id = ra_bids.listing_id)");
        }
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "DELETE FROM ra_events WHERE created_at < ?")) {
            ps.setLong(1, cutoff);
            ps.executeUpdate();
        }
        pruneFinishedOperations(cutoff);
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "DELETE FROM ra_workers WHERE heartbeat < ?")) {
            ps.setLong(1, System.currentTimeMillis() - WORKER_RETENTION_MILLIS);
            ps.executeUpdate();
        }
        return removed;
    }

    // A batch per connection, so exchanges get the (single, on SQLite) connection between batches.
    // Operations an operator reconciled stay with their audit record.
    private void pruneFinishedOperations(long cutoff) throws SQLException {
        String select = "SELECT id FROM ra_operations WHERE state='DONE' AND updated_at < ? AND NOT EXISTS "
                + "(SELECT 1 FROM ra_reconciliations r WHERE r.operation_id = ra_operations.id) LIMIT " + CHUNK;
        while (true) {
            List<String> ids = new ArrayList<>();
            try (Connection c = dataSource.getConnection()) {
                try (PreparedStatement ps = c.prepareStatement(select)) {
                    ps.setLong(1, cutoff);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) ids.add(rs.getString(1));
                    }
                }
                if (ids.isEmpty()) {
                    return;
                }
                c.setAutoCommit(false);
                try (PreparedStatement ps = c.prepareStatement("DELETE FROM ra_operations WHERE id=? AND state='DONE'")) {
                    for (String id : ids) {
                        ps.setString(1, id);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                    c.commit();
                } catch (SQLException e) { c.rollback(); throw e; }
                finally { c.setAutoCommit(true); }
            }
            if (ids.size() < CHUNK) {
                return;
            }
        }
    }

    public void addEvent(UUID player, String type, String item, double amount, long createdAt)
            throws SQLException {
        addEvent(player, type, item, amount, createdAt, com.mystipixel.royalauctions.api.AuctionCurrency.MONEY);
    }

    public void addEvent(UUID player, String type, String item, double amount, long createdAt, String currency)
            throws SQLException {
        String sql = "INSERT INTO ra_events (player_id, type, item, amount, created_at, currency) VALUES (?,?,?,?,?,?)";
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, player.toString());
            ps.setString(2, type);
            ps.setString(3, item);
            ps.setDouble(4, amount);
            ps.setLong(5, createdAt);
            ps.setString(6, currency);
            ps.executeUpdate();
        }
    }

    private static OfflineEvent mapEvent(ResultSet rs) throws SQLException {
        return new OfflineEvent(rs.getString("type"), rs.getString("item"), rs.getDouble("amount"),
                rs.getLong("created_at"), rs.getString("currency"), uuid(rs.getString("profile_id")));
    }

    /** The newest queued event's id, 0 when there are none; it only moves when an event is added or removed. */
    public long latestEventId() throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT MAX(id) FROM ra_events");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    /** Which of these players have queued events, e.g. ones an exchange on another server left for them. */
    public Set<UUID> playersWithEvents(Collection<UUID> players) throws SQLException {
        Set<UUID> out = new HashSet<>();
        List<UUID> all = new ArrayList<>(players);
        try (Connection c = dataSource.getConnection()) {
            for (int from = 0; from < all.size(); from += CHUNK) {
                List<UUID> chunk = all.subList(from, Math.min(all.size(), from + CHUNK));
                String sql = "SELECT DISTINCT player_id FROM ra_events WHERE player_id IN ("
                        + String.join(",", Collections.nCopies(chunk.size(), "?")) + ")";
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    for (int i = 0; i < chunk.size(); i++) {
                        ps.setString(i + 1, chunk.get(i).toString());
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            out.add(UUID.fromString(rs.getString(1)));
                        }
                    }
                }
            }
        }
        return out;
    }

    /**
     * A player's queued events, oldest first, keyed by row id. Nothing is removed until
     * {@link #deleteEvents}, so a crash in between repeats a notice rather than losing it.
     */
    public java.util.LinkedHashMap<Long, OfflineEvent> peekEvents(UUID player) throws SQLException {
        var out = new java.util.LinkedHashMap<Long, OfflineEvent>();
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT id, type, item, amount, created_at, currency, profile_id FROM ra_events WHERE player_id=? ORDER BY created_at,id")) {
            ps.setString(1, player.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.put(rs.getLong("id"), mapEvent(rs));
            }
        }
        return out;
    }

    public void deleteEvents(java.util.Collection<Long> ids) throws SQLException {
        if (ids.isEmpty()) {
            return;
        }
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM ra_events WHERE id=?")) {
                for (long id : ids) {
                    ps.setLong(1, id);
                    ps.addBatch();
                }
                ps.executeBatch();
                c.commit();
            } catch (SQLException e) { c.rollback(); throw e; }
            finally { c.setAutoCommit(true); }
        }
    }

    /** Read and delete a player's queued events, oldest first. The caller re-queues on failed delivery. */
    public List<OfflineEvent> drainEvents(UUID player) throws SQLException {
        List<OfflineEvent> out = new ArrayList<>();
        // Delete only the rows actually read. Another transaction may enqueue a payment notice
        // after this snapshot, and another server may try to deliver these same events.
        var selected = new java.util.LinkedHashMap<Long, OfflineEvent>();
        try (Connection c = dataSource.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT id, type, item, amount, created_at, currency, profile_id FROM ra_events WHERE player_id=? ORDER BY created_at,id")) {
                ps.setString(1, player.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) selected.put(rs.getLong("id"), mapEvent(rs));
                }
            }
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM ra_events WHERE id=?")) {
                for (var entry : selected.entrySet()) {
                    ps.setLong(1, entry.getKey());
                    if (ps.executeUpdate() == 1) out.add(entry.getValue());
                }
                c.commit();
            } catch (SQLException e) { c.rollback(); throw e; }
            finally { c.setAutoCommit(true); }
        }
        return out;
    }

    /** What the owner may have on {@code profile}; null on a server without profiles. */
    public List<CollectionItem> collectionItems(UUID ownerId, UUID profile) throws SQLException {
        List<CollectionItem> out = new ArrayList<>();
        String sql = "SELECT * FROM ra_collection WHERE owner_id=?" + REACHED + " ORDER BY created_at ASC";
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            reachedBy(ps, ownerId, profile);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapCollection(rs));
                }
            }
        }
        return out;
    }

    private static final String REACHED = " AND " + AuctionTransactions.on("profile_id");

    private static void reachedBy(PreparedStatement ps, UUID owner, UUID profile) throws SQLException {
        ps.setString(1, owner.toString());
        ps.setString(2, profile == null ? null : profile.toString());
        ps.setString(3, profile == null ? null : profile.toString());
    }

    private static UUID uuid(String text) {
        return text == null ? null : UUID.fromString(text);
    }

    /** Whichever profile they are on. */
    public int countAllCollectionItems(UUID ownerId) throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM ra_collection WHERE owner_id=?")) {
            ps.setString(1, ownerId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    public int countCollectionItems(UUID ownerId, UUID profile) throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM ra_collection WHERE owner_id=?" + REACHED)) {
            reachedBy(ps, ownerId, profile);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    static Listing mapListing(ResultSet rs) throws SQLException {
        String topBidder = rs.getString("top_bidder_id");
        String typeStr = rs.getString("type");
        return new Listing(
                UUID.fromString(rs.getString("id")),
                UUID.fromString(rs.getString("seller_id")),
                rs.getString("seller_name"),
                ItemSerialization.fromBase64(rs.getString("item_data")),
                rs.getString("display_name"),
                rs.getString("category"),
                rs.getString("tier"),
                ListingType.fromString(typeStr, ListingType.BIN),
                rs.getDouble("price"),
                rs.getLong("created_at"),
                rs.getLong("expires_at"),
                ListingStatus.valueOf(rs.getString("status")),
                rs.getDouble("current_bid"),
                topBidder == null ? null : UUID.fromString(topBidder),
                rs.getString("top_bidder_name"),
                rs.getInt("bid_count"),
                rs.getString("enchantments"),
                rs.getString("currency"),
                rs.getString("price_key"),
                rs.getInt("quantity"),
                uuid(rs.getString("seller_profile")),
                uuid(rs.getString("bidder_profile")));
    }

    static CollectionItem mapCollection(ResultSet rs) throws SQLException {
        return new CollectionItem(
                UUID.fromString(rs.getString("id")),
                UUID.fromString(rs.getString("owner_id")),
                ItemSerialization.fromBase64(rs.getString("item_data")),
                CollectionItem.Reason.valueOf(rs.getString("reason")),
                rs.getLong("created_at"),
                uuid(rs.getString("profile_id")));
    }
}
