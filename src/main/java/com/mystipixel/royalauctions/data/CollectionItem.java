package com.mystipixel.royalauctions.data;

import com.mystipixel.royalauctions.api.AuctionClaim;
import org.bukkit.inventory.ItemStack;

import java.util.UUID;

/** An item waiting in a player's collection: a returned listing, or a purchase that didn't fit. */
public final class CollectionItem implements AuctionClaim {

    public enum Reason {
        PURCHASE,
        EXPIRED,
        CANCELLED
    }

    private final UUID id;
    private final UUID ownerId;
    private final byte[] itemData;
    private final Reason reason;
    private final long createdAt;

    private final UUID profile;

    private transient ItemStack cachedItem;

    public CollectionItem(UUID id, UUID ownerId, byte[] itemData, Reason reason, long createdAt) {
        this(id, ownerId, itemData, reason, createdAt, null);
    }

    public CollectionItem(UUID id, UUID ownerId, byte[] itemData, Reason reason, long createdAt, UUID profile) {
        this.id = id;
        this.ownerId = ownerId;
        this.itemData = itemData;
        this.reason = reason;
        this.createdAt = createdAt;
        this.profile = profile;
    }

    public UUID id() {
        return id;
    }

    public UUID ownerId() {
        return ownerId;
    }

    public byte[] itemData() {
        return itemData;
    }

    public Reason reason() {
        return reason;
    }

    public long createdAt() {
        return createdAt;
    }

    @Override
    public UUID profile() {
        return profile;
    }

    @Override
    public boolean purchased() {
        return reason == Reason.PURCHASE;
    }

    public ItemStack item() {
        if (cachedItem == null) {
            cachedItem = ItemSerialization.deserialize(itemData);
        }
        return cachedItem.clone();
    }
}
