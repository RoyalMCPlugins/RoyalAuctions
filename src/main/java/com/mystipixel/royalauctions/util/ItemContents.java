package com.mystipixel.royalauctions.util;

import org.bukkit.block.Container;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.BundleMeta;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.Arrays;
import java.util.List;

/** What is packed inside a bundle or a container item such as a shulker box. */
public final class ItemContents {

    private ItemContents() {
    }

    /** The stacks inside, which may include null and empty ones; none for any other item. */
    public static List<ItemStack> of(ItemStack stack) {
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
}
