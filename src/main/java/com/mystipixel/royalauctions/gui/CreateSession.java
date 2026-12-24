package com.mystipixel.royalauctions.gui;

import com.mystipixel.royalauctions.data.ListingType;
import com.mystipixel.royalauctions.data.TaxTerms;
import org.bukkit.inventory.ItemStack;

/**
 * Per-player state of the create-auction flow. The item is held in collection storage; this only
 * keeps its id and a display copy.
 */
public final class CreateSession {

    private ItemStack item;
    private java.util.UUID collectionId;
    private boolean busy;
    public java.util.UUID collectionId() { return collectionId; }
    public void collectionId(java.util.UUID value) { collectionId = value; }
    public boolean busy() { return busy; }
    public void busy(boolean value) { busy = value; }
    private double price;
    private int durationHours;
    private ListingType type;
    private boolean awaitingPrice;
    private String currency;
    // the RoyalMayors fee multiplier the confirm screen showed, so the charge uses the same one
    private double feeMultiplier = 1.0;
    // likewise the sale tax it showed, null for none
    private TaxTerms tax;

    public CreateSession(int durationHours, ListingType type, String currency) {
        this.durationHours = durationHours;
        this.type = type;
        this.currency = currency;
    }

    public double feeMultiplier() {
        return feeMultiplier;
    }

    public void feeMultiplier(double feeMultiplier) {
        this.feeMultiplier = feeMultiplier;
    }

    public TaxTerms tax() {
        return tax;
    }

    public void tax(TaxTerms tax) {
        this.tax = tax;
    }

    public String currency() {
        return currency;
    }

    public void currency(String currency) {
        this.currency = currency;
    }

    /** Returns a copy so GUI rendering (which appends lore) can't mutate the stored item. */
    public ItemStack item() {
        return item == null ? null : item.clone();
    }

    public void item(ItemStack item) {
        this.item = item == null ? null : item.clone();
    }

    public boolean hasItem() {
        return item != null && !item.getType().isAir();
    }

    public double price() {
        return price;
    }

    public void price(double price) {
        this.price = price;
    }

    public boolean hasPrice() {
        return price > 0;
    }

    public int durationHours() {
        return durationHours;
    }

    public void durationHours(int durationHours) {
        this.durationHours = durationHours;
    }

    public ListingType type() {
        return type;
    }

    public void type(ListingType type) {
        this.type = type;
    }

    public void toggleType() {
        this.type = type == ListingType.BIN ? ListingType.AUCTION : ListingType.BIN;
    }

    public boolean awaitingPrice() {
        return awaitingPrice;
    }

    public void awaitingPrice(boolean awaitingPrice) {
        this.awaitingPrice = awaitingPrice;
    }

    public boolean isReady() {
        return hasItem() && collectionId != null && hasPrice() && !busy;
    }
}
