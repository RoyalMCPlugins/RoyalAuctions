package com.mystipixel.royalauctions.data;

/**
 * Which listings sell the same item, and how many of it this one holds. An empty {@code key} means the item has no
 * comparable price (a filled shulker box, an item that no longer reads).
 */
public record PriceKey(String key, int quantity) {

    public static final PriceKey NONE = new PriceKey("", 1);
}
