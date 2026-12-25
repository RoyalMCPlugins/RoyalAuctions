package com.mystipixel.royalauctions.gui;

import com.mystipixel.royalauctions.data.BidState;
import com.mystipixel.royalauctions.data.Listing;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * The listings a menu shows and their slots. Redraws a slot only when its time left or its bids changed, and never
 * moves a listing, so a click always hits the one on screen.
 */
final class ListingSlots {

    private static final class Shown {
        private Listing listing;
        private String time;
    }

    private final GuiManager manager;
    private final Inventory inventory;
    private final Function<Listing, ItemStack> icon;
    private final Map<Integer, Shown> slots = new HashMap<>();

    ListingSlots(GuiManager manager, Inventory inventory, Function<Listing, ItemStack> icon) {
        this.manager = manager;
        this.inventory = inventory;
        this.icon = icon;
    }

    void clear() {
        slots.clear();
    }

    void put(int slot, Listing listing) {
        Shown shown = new Shown();
        slots.put(slot, shown);
        draw(slot, shown, listing);
    }

    private void draw(int slot, Shown shown, Listing listing) {
        shown.listing = listing;
        shown.time = manager.endsIn(listing);
        inventory.setItem(slot, icon.apply(listing));
    }

    /** The listing in the slot, or null. */
    Listing at(int slot) {
        Shown shown = slots.get(slot);
        return shown == null ? null : shown.listing;
    }

    Collection<UUID> ids() {
        List<UUID> ids = new ArrayList<>(slots.size());
        slots.values().forEach(shown -> ids.add(shown.listing.id()));
        return ids;
    }

    void redraw(Collection<UUID> listings) {
        slots.forEach((slot, shown) -> {
            if (listings.contains(shown.listing.id())) {
                draw(slot, shown, shown.listing);
            }
        });
    }

    void tick() {
        slots.forEach((slot, shown) -> {
            if (!manager.endsIn(shown.listing).equals(shown.time)) {
                draw(slot, shown, shown.listing);
            }
        });
    }

    void update(Map<UUID, BidState> states) {
        slots.forEach((slot, shown) -> {
            Listing fresh = shown.listing.with(states.get(shown.listing.id()));
            if (fresh != shown.listing) {
                draw(slot, shown, fresh);
            }
        });
    }
}
