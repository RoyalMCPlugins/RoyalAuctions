package com.mystipixel.royalauctions.config;

import com.mystipixel.royalauctions.api.AuctionCurrency;
import com.mystipixel.royalauctions.data.ListingType;
import com.mystipixel.royalauctions.data.SortOrder;
import com.mystipixel.royalcommon.items.UntradeableKeys;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.MemoryConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.logging.Level;

public final class PluginConfig {

    // Shipped on a fresh install; the file name is the category id.
    private static final String[] DEFAULT_CATEGORIES = {
            "weapons.yml", "armor.yml", "accessories.yml", "consumables.yml", "blocks.yml", "tools_misc.yml"
    };

    public record DurationOption(String label, int hours, Material icon) {
    }

    private final JavaPlugin plugin;

    private int maxPerPlayer;
    private NavigableMap<Integer, Integer> maxPerLevel = Collections.emptyNavigableMap();
    private List<String> sellableCategories;
    private java.util.Set<String> bannedItems = java.util.Set.of();
    private double minPrice;
    private double maxPrice;
    private double feePercent;
    private double feeMinimum;
    private double feeMayorMin;
    private double feeMayorMax;
    private double taxPercent;
    private double taxMinimum;
    private double taxMayorMin;
    private double taxMayorMax;
    private boolean instantDeliver;
    private boolean manualEarnings;
    private boolean priceHints;
    private int bidHistoryLines;
    private int menuRefreshSeconds;
    // Enabled currency ids: money first, then config order.
    private final List<String> currencies = new ArrayList<>();

    private final List<DurationOption> durations = new ArrayList<>();
    private int defaultDurationHours;
    private ListingType defaultType;

    private double bidMinIncrement;
    private double bidIncrementPercent;
    private long antiSnipeSeconds;

    private SortOrder defaultSort;
    private long expirySweepTicks;
    private int closedRetentionDays;
    private UntradeableKeys untradeable;

    public PluginConfig(JavaPlugin plugin) {
        this.plugin = plugin;
        reload();
    }

    public void reload() {
        plugin.reloadConfig();
        ConfigurationSection c = plugin.getConfig();

        ConfigurationSection listings = section(c, "listings");
        this.maxPerPlayer = listings.getInt("max-per-player", 7);
        if (listings.isSet("max-per-level") && !listings.isConfigurationSection("max-per-level")) {
            plugin.getLogger().warning("Config warning: listings.max-per-level must have lines such as 10: 9 under it."
                    + " It is ignored.");
        }
        this.maxPerLevel = maxPerLevel(listings.getConfigurationSection("max-per-level"),
                problem -> plugin.getLogger().warning("Config warning: " + problem));
        // Which categories may be listed at all. Empty = no restriction, which is the shipped
        // default: a fresh install should not silently refuse half the items in the game.
        this.sellableCategories = listings.getStringList("sellable-categories").stream()
                .map(x -> x.toLowerCase(Locale.ROOT).trim())
                .filter(x -> !x.isEmpty())
                .toList();
        this.bannedItems = listings.getStringList("banned-items").stream()
                .map(x -> x.toLowerCase(Locale.ROOT).trim())
                .filter(x -> !x.isEmpty())
                .map(x -> x.indexOf(':') < 0 ? "minecraft:" + x : x)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        this.minPrice = listings.getDouble("min-price", 1.0);
        this.maxPrice = listings.getDouble("max-price", -1);
        this.instantDeliver = listings.getBoolean("instant-deliver-purchases", true);
        this.manualEarnings = listings.getBoolean("manual-earnings-collection", false);
        this.priceHints = listings.getBoolean("price-hints", true);
        ConfigurationSection fee = section(listings, "fee");
        this.feePercent = fee.getDouble("percent", 0.02);
        this.feeMinimum = fee.getDouble("minimum", 5.0);
        this.feeMayorMin = fee.getDouble("mayor-multiplier-min", 0.25);
        this.feeMayorMax = fee.getDouble("mayor-multiplier-max", 1.0);
        // off unless set: servers that update keep untaxed sales
        ConfigurationSection tax = section(listings, "tax");
        this.taxPercent = tax.getDouble("percent", 0.0);
        this.taxMinimum = tax.getDouble("minimum", 0.0);
        this.taxMayorMin = tax.getDouble("mayor-multiplier-min", 0.25);
        this.taxMayorMax = tax.getDouble("mayor-multiplier-max", 1.0);

        loadDurations(listings);
        this.defaultDurationHours = listings.getInt("default-duration-hours", 24);
        if (durations.stream().noneMatch(d -> d.hours() == defaultDurationHours)) {
            // The create screen would start on a duration no button offers; use the first one.
            int fallback = durations.get(0).hours();
            plugin.getLogger().warning("Config warning: listings.default-duration-hours (" + defaultDurationHours
                    + ") matches none of listings.durations; using " + fallback + ".");
            this.defaultDurationHours = fallback;
        }
        this.defaultType = ListingType.fromString(listings.getString("default-type"), ListingType.BIN);

        ConfigurationSection bidding = section(c, "bidding");
        this.bidMinIncrement = bidding.getDouble("min-increment", 10.0);
        this.bidIncrementPercent = bidding.getDouble("increment-percent", 0.05);
        this.antiSnipeSeconds = Math.max(0, bidding.getLong("anti-snipe-seconds", 60));

        this.bidHistoryLines = Math.clamp(bidding.getInt("history-lines", 5), 0, 20);
        this.menuRefreshSeconds = (int) Math.ceil(Math.max(0, c.getDouble("menu-refresh-seconds", 1)));

        this.defaultSort = SortOrder.fromString(c.getString("default-sort"), SortOrder.NEWEST);
        // expiry-sweep-seconds replaced expiry-sweep-minutes; a config that only has the old key keeps it
        long sweepSeconds = c.isSet("expiry-sweep-seconds") || !c.isSet("expiry-sweep-minutes")
                ? c.getLong("expiry-sweep-seconds", 60) : c.getLong("expiry-sweep-minutes", 5) * 60L;
        this.expirySweepTicks = Math.max(10, sweepSeconds) * 20L;
        this.closedRetentionDays = Math.max(0, c.getInt("closed-retention-days", 90));
        // an old config.yml without the list still refuses RoyalJoin's hotbar items
        this.untradeable = UntradeableKeys.parse(c.isList("untradeable-pdc-keys")
                ? c.getStringList("untradeable-pdc-keys") : UntradeableKeys.DEFAULTS, plugin.getLogger());

        loadCurrencies(section(c, "currencies"));
    }

    private void loadCurrencies(ConfigurationSection section) {
        currencies.clear();
        if (section.getBoolean(AuctionCurrency.MONEY + ".enabled", true)) {
            currencies.add(AuctionCurrency.MONEY);
        }
        for (String id : section.getKeys(false)) {
            if (id.equals(AuctionCurrency.MONEY)) {
                continue;
            }
            if (!AuctionCurrency.validId(id)) {
                plugin.getLogger().warning("Config warning: currencies." + id + " is not a valid currency id"
                        + " (lower case letters, digits, '_' and '-'); ignoring it.");
            } else if (section.getBoolean(id + ".enabled", false)) {
                currencies.add(id);
            }
        }
    }

    private void loadDurations(ConfigurationSection listings) {
        durations.clear();
        List<?> raw = listings.getList("durations");
        if (raw != null) {
            for (Object entry : raw) {
                if (!(entry instanceof java.util.Map<?, ?> map)) {
                    continue;
                }
                Object labelObj = map.get("label");
                String label = labelObj == null ? "Duration" : String.valueOf(labelObj);
                int hours = map.get("hours") instanceof Number n ? n.intValue() : 24;
                if (hours <= 0) {
                    plugin.getLogger().warning("Config warning: listings.durations entry '" + label
                            + "' has hours " + hours + "; it must be at least 1. Skipping it.");
                    continue;
                }
                Object iconObj = map.get("icon");
                Material icon = Material.matchMaterial(iconObj == null ? "CLOCK" : String.valueOf(iconObj));
                durations.add(new DurationOption(label, hours, icon == null ? Material.CLOCK : icon));
            }
        }
        if (durations.isEmpty()) {
            durations.add(new DurationOption("1 Day", 24, Material.CLOCK));
        }
    }

    private ConfigurationSection section(ConfigurationSection parent, String path) {
        ConfigurationSection s = parent.getConfigurationSection(path);
        return s != null ? s : parent.createSection(path);
    }

    /** Extra labels for the auction command, such as a translated name. Registered once at startup. */
    public List<String> commandAliases() {
        return plugin.getConfig().getStringList("command-aliases");
    }

    public ConfigurationSection storageSection() {
        ConfigurationSection s = plugin.getConfig().getConfigurationSection("storage");
        return s != null ? s : plugin.getConfig().createSection("storage");
    }

    /** The categories from {@code categories/<name>.yml}, one file per category; the file name is the id. */
    public ConfigurationSection categoriesSection() {
        migrateCategoriesIfNeeded();

        MemoryConfiguration combined = new MemoryConfiguration();
        File dir = new File(plugin.getDataFolder(), "categories");
        File[] files = dir.listFiles((d, n) -> n.toLowerCase(Locale.ROOT).endsWith(".yml") && !n.startsWith("_"));
        if (files == null || files.length == 0) {
            plugin.getLogger().warning("No categories/*.yml found - items will be uncategorised.");
            return combined;
        }
        Arrays.sort(files, Comparator.comparing(File::getName));
        for (File file : files) {
            String id = file.getName().substring(0, file.getName().length() - 4).toLowerCase(Locale.ROOT);
            YamlConfiguration cfg = YamlConfiguration.loadConfiguration(file);
            ConfigurationSection section = combined.createSection(id);
            for (String key : cfg.getKeys(true)) {
                if (!cfg.isConfigurationSection(key)) {
                    section.set(key, cfg.get(key));
                }
            }
        }
        return combined;
    }

    // Creates categories/ on first run, splitting a legacy inline categories: block into files.
    private void migrateCategoriesIfNeeded() {
        File dir = new File(plugin.getDataFolder(), "categories");
        if (dir.isDirectory() && dir.list((d, n) -> n.endsWith(".yml")) != null
                && dir.list((d, n) -> n.endsWith(".yml")).length > 0) {
            return;
        }
        if (!dir.exists() && !dir.mkdirs()) {
            plugin.getLogger().warning("Could not create the categories/ folder.");
            return;
        }

        ConfigurationSection legacy = plugin.getConfig().getConfigurationSection("categories");
        if (legacy != null && !legacy.getKeys(false).isEmpty()) {
            int written = 0;
            for (String id : legacy.getKeys(false)) {
                ConfigurationSection cs = legacy.getConfigurationSection(id);
                if (cs == null) {
                    continue;
                }
                YamlConfiguration out = new YamlConfiguration();
                for (String key : cs.getKeys(true)) {
                    if (!cs.isConfigurationSection(key)) {
                        out.set(key, cs.get(key));
                    }
                }
                try {
                    out.save(new File(dir, id.toLowerCase(Locale.ROOT) + ".yml"));
                    written++;
                } catch (IOException e) {
                    plugin.getLogger().log(Level.WARNING, "Could not write categories/" + id + ".yml", e);
                }
            }
            plugin.getLogger().info("Migrated " + written + " categor(ies) from config.yml into categories/."
                    + " The 'categories:' block in config.yml is now ignored and can be deleted.");
            return;
        }

        for (String name : DEFAULT_CATEGORIES) {
            plugin.saveResource("categories/" + name, false);
        }
        plugin.getLogger().info("Created categories/ with " + DEFAULT_CATEGORIES.length + " default categories.");
    }

    public boolean confirmBid() {
        return plugin.getConfig().getBoolean("confirmations.bid", true);
    }

    public boolean confirmCancel() {
        return plugin.getConfig().getBoolean("confirmations.cancel", true);
    }

    public boolean confirmPurchase() {
        return plugin.getConfig().getBoolean("confirmations.purchase", true);
    }

    /** Curation for the tier filter; the tiers themselves are discovered from eco's rarities. */
    public ConfigurationSection tiersSection() {
        return plugin.getConfig().getConfigurationSection("tiers");
    }

    // Separate from the categories map, where every key is read as a category id.
    public ConfigurationSection categoryOptionsSection() {
        return plugin.getConfig().getConfigurationSection("category-options");
    }

    public List<DurationOption> durations() {
        return durations;
    }

    public int defaultDurationHours() {
        return defaultDurationHours;
    }

    public ListingType defaultType() {
        return defaultType;
    }

    public long durationMillisFor(int hours) {
        return Math.max(1, hours) * 3_600_000L;
    }

    public double bidMinIncrement() {
        return bidMinIncrement;
    }

    public double bidIncrementPercent() {
        return bidIncrementPercent;
    }

    /** Currencies new listings may be priced in ({@code currencies.<id>.enabled}): money first, then config order. */
    public List<String> enabledCurrencies() {
        return List.copyOf(currencies);
    }

    /** How close to expiry a bid must land to push the end time back out; 0 = anti-snipe off. */
    public long antiSnipeMillis() {
        return antiSnipeSeconds * 1000L;
    }

    /**
     * Categories a player may list into, lower-cased. Empty means everything is listable. Uses the
     * categories so the browse category and the sell rule can never disagree.
     */
    public List<String> sellableCategories() {
        return sellableCategories;
    }

    public boolean restrictsSelling() {
        return !sellableCategories.isEmpty();
    }

    /** Whether the item, or anything inside it, carries a tag from untradeable-pdc-keys. */
    public boolean isUntradeable(org.bukkit.inventory.ItemStack item) {
        return untradeable != null && untradeable.refuses(item);
    }

    public boolean canSellCategory(String categoryId) {
        return sellableCategories.isEmpty()
                || sellableCategories.contains(categoryId.toLowerCase(Locale.ROOT));
    }

    public int maxPerPlayer() {
        return maxPerPlayer;
    }

    /** RoyalLevels level to the listings allowed from that level on. */
    public NavigableMap<Integer, Integer> maxPerLevel() {
        return maxPerLevel;
    }

    /** The listings {@code max-per-level} allows at this level, or empty when no level in it is reached. */
    public OptionalInt maxAtLevel(int level) {
        return maxAtLevel(maxPerLevel, level);
    }

    static OptionalInt maxAtLevel(NavigableMap<Integer, Integer> limits, int level) {
        Map.Entry<Integer, Integer> reached = limits.floorEntry(level);
        return reached == null ? OptionalInt.empty() : OptionalInt.of(reached.getValue());
    }

    static NavigableMap<Integer, Integer> maxPerLevel(ConfigurationSection section, Consumer<String> warn) {
        NavigableMap<Integer, Integer> limits = new TreeMap<>();
        for (String key : section == null ? Set.<String>of() : section.getKeys(false)) {
            try {
                int level = Integer.parseInt(key.trim());
                if (level >= 0 && section.isInt(key)) {
                    limits.put(level, section.getInt(key));
                    continue;
                }
            } catch (NumberFormatException ignored) {
                // said below
            }
            warn.accept("listings.max-per-level has \"" + key + ": " + section.get(key)
                    + "\"; expected a level and a number of listings, such as 10: 9. The line is ignored.");
        }
        return limits;
    }

    public double feePercent() {
        return feePercent;
    }

    public double feeMinimum() {
        return feeMinimum;
    }

    /** Sale tax as a fraction of the final price, 0 when off; never negative or above 1. */
    public double taxPercent() {
        return Double.isFinite(taxPercent) ? Math.max(0, Math.min(1, taxPercent)) : 0;
    }

    /** Least sale tax, in the listing's currency; never negative. */
    public double taxMinimum() {
        return Double.isFinite(taxMinimum) ? Math.max(0, taxMinimum) : 0;
    }

    /** Whether sales are taxed at all. */
    public boolean taxEnabled() {
        return taxPercent() > 0 || taxMinimum() > 0;
    }

    /** Lowest RoyalMayors tax multiplier honoured; zero, negative or unreadable means 0.25. */
    public double taxMayorMin() {
        return taxMayorMin > 0 && Double.isFinite(taxMayorMin) ? taxMayorMin : 0.25;
    }

    /** Highest RoyalMayors tax multiplier honoured; never below {@link #taxMayorMin()}. */
    public double taxMayorMax() {
        return Double.isFinite(taxMayorMax) ? Math.max(taxMayorMax, taxMayorMin()) : 1.0;
    }

    /** Lowest RoyalMayors fee multiplier honoured; zero, negative or unreadable means 0.25. */
    public double feeMayorMin() {
        return feeMayorMin > 0 && Double.isFinite(feeMayorMin) ? feeMayorMin : 0.25;
    }

    /** Highest RoyalMayors fee multiplier honoured; never below {@link #feeMayorMin()}. */
    public double feeMayorMax() {
        return Double.isFinite(feeMayorMax) ? Math.max(feeMayorMax, feeMayorMin()) : 1.0;
    }

    /** Item keys ({@code minecraft:elytra}, {@code ecoitems:ruby}) nobody may list. */
    public java.util.Set<String> bannedItems() {
        return bannedItems;
    }

    public double minPrice() {
        return minPrice;
    }

    public double maxPrice() {
        return maxPrice;
    }

    public boolean hasMaxPrice() {
        return maxPrice > 0;
    }

    /** Sale money waits in the Collection menu until the seller collects it, instead of being paid at once. */
    public boolean manualEarnings() {
        return manualEarnings;
    }

    public boolean instantDeliver() {
        return instantDeliver;
    }

    public SortOrder defaultSort() {
        return defaultSort;
    }

    public long expirySweepTicks() {
        return expirySweepTicks;
    }

    /** Days closed listings and their bid history are kept before pruning; 0 = keep forever. */
    /** Whether the sell and buy screens show what the item goes for. */
    public boolean priceHints() {
        return priceHints;
    }

    /** How many of an auction's last bids the menus list, 0 for none. */
    public int bidHistoryLines() {
        return bidHistoryLines;
    }

    /** How often open menus update times and bids, 0 for never. */
    public int menuRefreshSeconds() {
        return menuRefreshSeconds;
    }

    public int closedRetentionDays() {
        return closedRetentionDays;
    }
}
