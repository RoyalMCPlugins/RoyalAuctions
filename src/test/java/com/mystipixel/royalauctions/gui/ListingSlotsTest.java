package com.mystipixel.royalauctions.gui;

import com.mystipixel.royalauctions.data.BidState;
import com.mystipixel.royalauctions.data.Listing;
import com.mystipixel.royalauctions.data.ListingStatus;
import com.mystipixel.royalauctions.data.ListingType;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ListingSlotsTest {

    private final GuiManager manager = mock(GuiManager.class);
    private final Inventory inventory = mock(Inventory.class);
    private final ListingSlots slots = new ListingSlots(manager, inventory, l -> mock(ItemStack.class));
    private final Listing auction = listing(60_000), other = listing(60_000);

    private static Listing listing(long left) {
        long now = System.currentTimeMillis();
        return new Listing(UUID.randomUUID(), UUID.randomUUID(), "Seller", new byte[]{1}, "Item", "misc", null,
                ListingType.AUCTION, 100, now, now + left, ListingStatus.ACTIVE, 0, null, null, 0);
    }

    @BeforeEach
    void show() {
        when(manager.endsIn(any())).thenReturn("9m 59s");
        slots.put(3, auction);
        slots.put(4, other);
    }

    private void drawn(int slot, int times) {
        verify(inventory, times(times)).setItem(org.mockito.ArgumentMatchers.eq(slot), any());
    }

    @Test
    void aTickRedrawsOnlyWhenTheTimeReadsDifferently() {
        slots.tick();
        drawn(3, 1);
        when(manager.endsIn(any())).thenReturn("9m 58s");
        slots.tick();
        slots.tick();
        drawn(3, 2);
        drawn(4, 2);
    }

    @Test
    void listingsWithTimeLeftCountDownInSteps() {
        slots.put(5, listing(1_800_000));
        when(manager.endsIn(any())).thenReturn("later");
        slots.tick();
        drawn(3, 2);
        drawn(5, 1);
    }

    @Test
    void newBidsRedrawTheirSlotAndClicksGetThem() {
        UUID bidder = UUID.randomUUID();
        var bid = new BidState(ListingStatus.ACTIVE, 150, bidder, "Bidder", 1, auction.expiresAt(), null);
        slots.update(Map.of(auction.id(), bid));
        slots.update(Map.of(auction.id(), bid));
        drawn(3, 2);
        drawn(4, 1);
        assertEquals(150, slots.at(3).currentBid());
        assertEquals(auction.id(), slots.at(3).id(), "a listing keeps its slot");
        assertEquals(other, slots.at(4));
    }

    @Test
    void clearedSlotsAreEmpty() {
        assertEquals(Set.of(auction.id(), other.id()), Set.copyOf(slots.ids()));
        slots.clear();
        slots.tick();
        assertNull(slots.at(3));
        verify(inventory, times(2)).setItem(anyInt(), any());
    }
}
