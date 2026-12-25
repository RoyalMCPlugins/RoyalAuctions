package com.mystipixel.royalauctions.search;

import com.mystipixel.royalauctions.data.PriceKey;
import com.mystipixel.royalauctions.util.ItemContents;
import com.mystipixel.royalauctions.util.Text;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ArmorMeta;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.MapMeta;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.inventory.meta.SkullMeta;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;

/**
 * Decides which listings sell the same item, for the prices on the sell and buy screens. Two stacks compare when
 * they are the same item with the same enchantments and, for vanilla items, the same name and variant (potion,
 * head, trim). When in doubt they don't: a missing price is better than another item's. Wear is ignored.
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
        String details = item.hasItemMeta() ? details(item, id.startsWith("minecraft:")) : "";
        return new PriceKey(key(id, details), item.getAmount());
    }

    static String key(String id, String details) {
        String key = details.isEmpty() ? id : id + "#" + hash(details);
        return key.length() <= MAX_LENGTH ? key : hash(key);
    }

    private static String details(ItemStack item, boolean vanilla) {
        ItemMeta meta = item.getItemMeta();
        StringBuilder out = new StringBuilder(EnchantmentIndex.of(item));
        if (!vanilla) {
            return out.toString(); // its id says the rest
        }
        // items of other plugins and resource packs differ from the plain one in these
        if (meta.hasDisplayName()) out.append("|name=").append(Text.plain(meta.displayName()));
        if (meta.hasItemName()) out.append("|item=").append(Text.plain(meta.itemName()));
        if (meta.hasItemModel()) out.append("|model=").append(meta.getItemModel());
        if (meta instanceof PotionMeta potion) {
            out.append("|potion=").append(potion.getBasePotionType()).append(potion.getCustomEffects());
        }
        if (meta instanceof SkullMeta skull && skull.getPlayerProfile() != null) {
            var profile = skull.getPlayerProfile();
            String texture = profile.getProperties().stream().filter(p -> p.getName().equals("textures"))
                    .map(p -> p.getValue()).findFirst().orElse(null);
            out.append("|head=").append(texture != null ? texture : profile.getName() + profile.getId());
        }
        if (meta instanceof ArmorMeta armor && armor.hasTrim()) {
            out.append("|trim=").append(armor.getTrim().getMaterial().getKey()).append(armor.getTrim().getPattern().getKey());
        }
        if (meta instanceof MapMeta map && map.hasMapId()) out.append("|map=").append(map.getMapId());
        if (meta instanceof BookMeta book) out.append("|book=").append(book.getTitle()).append('/').append(book.getAuthor());
        return out.toString();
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
