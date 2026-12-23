package com.mystipixel.royalauctions.category;

import io.papermc.paper.datacomponent.DataComponentTypes;
import net.kyori.adventure.key.Key;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;

/** Built-in material group tests and item reads used by the match rules. */
public final class Materials {

    private Materials() {
    }

    /** The namespace of the item's {@code item_model} component, or null when it has none. */
    static String itemModelNamespace(ItemStack item) {
        Key model = item.getData(DataComponentTypes.ITEM_MODEL);
        return model == null ? null : model.namespace();
    }

    public static boolean isArmor(Material m) {
        String n = m.name();
        return n.endsWith("_HELMET") || n.endsWith("_CHESTPLATE")
                || n.endsWith("_LEGGINGS") || n.endsWith("_BOOTS")
                || m == Material.ELYTRA || m == Material.SHIELD || m == Material.TURTLE_HELMET;
    }

    public static boolean isTool(Material m) {
        String n = m.name();
        return n.endsWith("_PICKAXE") || n.endsWith("_SHOVEL") || n.endsWith("_HOE")
                || m == Material.SHEARS || m == Material.FISHING_ROD
                || m == Material.FLINT_AND_STEEL || m == Material.BRUSH;
    }

    public static boolean isWeapon(Material m) {
        String n = m.name();
        return n.endsWith("_SWORD") || m == Material.BOW || m == Material.CROSSBOW
                || m == Material.TRIDENT || m == Material.MACE;
    }
}
