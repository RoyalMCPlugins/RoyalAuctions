package com.mystipixel.royalauctions.search;

import com.mystipixel.royalauctions.data.PriceKey;
import com.mystipixel.royalauctions.util.ItemContents;
import org.bukkit.configuration.serialization.ConfigurationSerializable;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.Repairable;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Collection;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/**
 * Decides which listings sell the same item, for the prices on the sell and buy screens. Two stacks compare when
 * everything about them is the same (enchantments, name, lore, variant, data of other plugins) except their size
 * and wear: a missing price is better than another item's.
 */
public final class PriceKeys {

    private static final int MAX_LENGTH = 190; // the column
    private static final int HASH_BYTES = 16;

    private PriceKeys() {
    }

    /** {@code id}: the item's id as {@code CategoryManager.keyOf} gives it. Main thread: the item may be another plugin's. */
    public static PriceKey of(ItemStack item, String id) {
        if (item == null || id == null || item.isEmpty()) {
            return PriceKey.NONE;
        }
        // a filled shulker box or bundle is worth what is in it
        for (ItemStack inner : ItemContents.of(item)) {
            if (inner != null && !inner.isEmpty()) {
                return PriceKey.NONE;
            }
        }
        return new PriceKey(key(id, item.hasItemMeta() ? details(item.getItemMeta()) : ""), item.getAmount());
    }

    static String key(String id, String details) {
        String key = details.isEmpty() ? id : id + "#" + hash(details);
        return key.length() <= MAX_LENGTH ? key : hash(key);
    }

    // meta: a copy, as getItemMeta gives it
    private static String details(ItemMeta meta) {
        if (meta instanceof Damageable wear && wear.hasDamageValue()) wear.resetDamage();
        if (meta instanceof Repairable repaired && repaired.hasRepairCost()) repaired.setRepairCost(0);
        Map<String, Object> data = new TreeMap<>(meta.serialize());
        data.remove("meta-type"); // says no more than the item's id; all that is left when it was only worn
        return data.isEmpty() ? "" : text(data);
    }

    /** The same text for equal data, whatever order its maps come in. */
    static String text(Object value) {
        StringBuilder out = new StringBuilder();
        write(out, value);
        return out.toString();
    }

    private static void write(StringBuilder out, Object value) {
        switch (value) {
            case null -> out.append("null");
            case ConfigurationSerializable object -> write(out, object.serialize());
            case Map<?, ?> map -> {
                Map<String, Object> sorted = new TreeMap<>();
                map.forEach((key, entry) -> sorted.put(String.valueOf(key), entry));
                out.append('{');
                sorted.forEach((key, entry) -> {
                    out.append(key).append('=');
                    write(out, entry);
                    out.append(',');
                });
                out.append('}');
            }
            case Collection<?> list -> {
                out.append('[');
                for (Object entry : list) {
                    write(out, entry);
                    out.append(',');
                }
                out.append(']');
            }
            default -> out.append(value);
        }
    }

    private static String hash(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(Arrays.copyOf(digest, HASH_BYTES));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every Java has it
        }
    }
}
