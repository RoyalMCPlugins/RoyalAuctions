package com.mystipixel.royalauctions.service;

import com.mystipixel.royalauctions.category.CategoryManager;
import com.mystipixel.royalauctions.config.PluginConfig;
import com.mystipixel.royalauctions.data.AuctionDatabase;
import org.bukkit.Material;
import org.bukkit.block.Container;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.BundleMeta;
import org.bukkit.inventory.meta.ItemMeta;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * Items that may not be listed: {@code listings.banned-items} in config.yml, and the ones staff banned with
 * {@code /ah admin ban}, which live in the database so servers sharing it share them. Keys are the ones category
 * pins use ({@link CategoryManager#keyOf}), so banning {@code minecraft:paper} leaves an EcoItem on paper alone.
 */
public final class BannedItems {

    // bundles can sit in shulker boxes and nest; deeper than this isn't looked at and counts as banned
    private static final int MAX_DEPTH = 8;

    private final AuctionDatabase db;
    private final PluginConfig config;
    private final CategoryManager categories;
    private volatile Set<String> stored = Set.of();

    public BannedItems(AuctionDatabase db, PluginConfig config, CategoryManager categories) {
        this.db = db;
        this.config = config;
        this.categories = categories;
    }

    /** Reads the staff bans again, also those made on another server. Database thread. */
    public void refresh() throws SQLException {
        stored = Set.copyOf(db.bannedItems());
    }

    /** @return false when it was already banned by command. Database thread. */
    public boolean ban(String key, String by) throws SQLException {
        boolean added = db.banItem(normal(key), by);
        refresh();
        return added;
    }

    /** @return false when no command banned it. Database thread. */
    public boolean unban(String key) throws SQLException {
        boolean removed = db.unbanItem(normal(key));
        refresh();
        return removed;
    }

    /** False for a vanilla item that doesn't exist, such as a typo. Other plugins' items can't be told. */
    public boolean known(String key) {
        String normal = normal(key);
        return !normal.startsWith("minecraft:") || Material.matchMaterial(normal) != null;
    }

    /** Every banned key, sorted. */
    public Set<String> all() {
        Set<String> out = new TreeSet<>(stored);
        out.addAll(config.bannedItems());
        return out;
    }

    /** Whether config.yml bans it, which a command can't undo. */
    public boolean inConfig(String key) {
        return config.bannedItems().contains(normal(key));
    }

    /** Whether the stack, or anything packed inside it, is banned. Main thread. */
    public boolean refuses(ItemStack stack) {
        return !(stored.isEmpty() && config.bannedItems().isEmpty()) && refuses(stack, 0);
    }

    private boolean refuses(ItemStack stack, int depth) {
        String key = categories.keyOf(stack);
        if (key != null && (stored.contains(key) || config.bannedItems().contains(key))) {
            return true;
        }
        for (ItemStack inner : contents(stack)) {
            if (inner != null && !inner.isEmpty() && (depth >= MAX_DEPTH || refuses(inner, depth + 1))) {
                return true;
            }
        }
        return false;
    }

    private static List<ItemStack> contents(ItemStack stack) {
        ItemMeta meta = stack != null && stack.hasItemMeta() ? stack.getItemMeta() : null;
        if (meta instanceof BundleMeta bundle) {
            return bundle.getItems();
        }
        if (meta instanceof BlockStateMeta states && states.hasBlockState()
                && states.getBlockState() instanceof Container container) {
            return Arrays.asList(container.getSnapshotInventory().getContents());
        }
        return List.of();
    }

    private static String normal(String key) {
        String lower = key.trim().toLowerCase(Locale.ROOT);
        return lower.indexOf(':') < 0 ? "minecraft:" + lower : lower;
    }
}
