package com.mystipixel.royalauctions.gui;

import com.mystipixel.royalauctions.data.BidState;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.jetbrains.annotations.NotNull;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Base for every menu. The GUI object is the {@link InventoryHolder}, so one listener can recognise
 * our menus without tracking open inventories.
 */
public abstract class AuctionGui implements InventoryHolder {

    protected Inventory inventory;

    @NotNull
    @Override
    public Inventory getInventory() {
        return inventory;
    }

    /** The event is already cancelled; most menus only act on top-inventory clicks. */
    public abstract void onClick(InventoryClickEvent event);

    public void onClose(InventoryCloseEvent event) {
    }

    /**
     * A player-inventory click another plugin had already cancelled. It must not act on the item, but
     * a menu may explain why nothing happened.
     */
    public void onRefusedClick(InventoryClickEvent event) {
    }

    /** Once per {@code menu-refresh-seconds} while the menu is open: brings the times on screen up to date. */
    public void tick() {
    }

    /** The listings on screen whose bids and end times may change; {@link #update} then gets them as stored now. */
    public Collection<UUID> watched() {
        return List.of();
    }

    /** The current state of listings on screen. It may be of listings that left the screen meanwhile. */
    public void update(Map<UUID, BidState> states) {
    }

    protected boolean isTopClick(InventoryClickEvent event) {
        return inventory.equals(event.getClickedInventory());
    }
}
