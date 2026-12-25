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
 * The listings a menu shows and their slots. Redraws a slot only when its text or its bids changed, and never
 * moves a listing, so a click always hits the one on screen.
 */
final class ListingSlots {

    // A redraw rebuilds the item and sends it again, so listings with time left count down in steps.
    private static final long LAST_MINUTES = 5 * 60_000;
    private static final long STEP_MILLIS = 4_900; // five seconds, less the jitter of the refresh task

    private static final class Shown {
        private Listing listing;
        private String text;
        private long drawnAt;
    }

    private final Inventory inventory;
    private final Function<Listing, ItemStack> icon;
    private final Function<Listing, String> text;
    private final Map<Integer, Shown> slots = new HashMap<>();

    ListingSlots(GuiManager manager, Inventory inventory, Function<Listing, ItemStack> icon) {
        this(inventory, icon, manager::endsIn);
    }

    /** {@code text}: the part of the icon that changes with time. */
    ListingSlots(Inventory inventory, Function<Listing, ItemStack> icon, Function<Listing, String> text) {
        this.inventory = inventory;
        this.icon = icon;
        this.text = text;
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
        shown.text = text.apply(listing);
        shown.drawnAt = System.currentTimeMillis();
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
        long now = System.currentTimeMillis();
        slots.forEach((slot, shown) -> {
            boolean due = shown.listing.expiresAt() - now < LAST_MINUTES || now - shown.drawnAt >= STEP_MILLIS;
            if (due && !text.apply(shown.listing).equals(shown.text)) {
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
