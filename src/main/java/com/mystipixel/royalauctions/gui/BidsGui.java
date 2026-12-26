package com.mystipixel.royalauctions.gui;

import com.mystipixel.royalauctions.data.BidState;
import com.mystipixel.royalauctions.data.Listing;
import com.mystipixel.royalauctions.data.ListingStatus;
import com.mystipixel.royalauctions.gui.menu.MenuTemplate;
import com.mystipixel.royalauctions.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * View Bids: active auctions the player has bid on, marked TOP BIDDER or OUTBID (gui/bids.yml).
 * OUTBID is not proof a refund was paid; rejected credits stay in the payment journal for retry.
 */
public final class BidsGui extends AuctionGui {

    private final GuiManager manager;
    private final MenuTemplate template;
    private final Player player;
    private final List<Listing> listings;
    private final ListingSlots shown;
    private int page;

    public BidsGui(GuiManager manager, Player player, List<Listing> listings) {
        this.manager = manager;
        this.template = manager.menus().bids();
        this.player = player;
        this.listings = new ArrayList<>(listings);
        this.inventory = Bukkit.createInventory(this, template.size(), Text.color(template.title(Map.of())));
        this.shown = new ListingSlots(manager, inventory, this::icon);
    }

    public void populate(int page) {
        this.page = Math.max(0, page);
        render();
    }

    private void render() {
        inventory.clear();
        shown.clear();

        List<Integer> slots = template.slots("content-slots");
        int perPage = Math.max(1, slots.size());
        int pages = Math.max(1, (int) Math.ceil(listings.size() / (double) perPage));
        if (page >= pages) {
            page = pages - 1;
        }

        int top = topBidCount();
        template.applyStatic(inventory, Map.of(
                "count", String.valueOf(listings.size()),
                "top", String.valueOf(top),
                "outbid", String.valueOf(Math.max(0, listings.size() - top)),
                "page", String.valueOf(page + 1),
                "pages", String.valueOf(pages)));

        int from = page * perPage;
        for (int i = 0; i < perPage && from + i < listings.size(); i++) {
            shown.put(slots.get(i), listings.get(from + i));
        }
    }

    private ItemStack icon(Listing listing) {
        boolean winning = isTopBidder(listing);
        List<String> lore = new ArrayList<>();
        lore.add("");
        lore.add(manager.t(!winning ? "outbid-badge" : listing.status() == ListingStatus.SOLD ? "won-badge" : "top-bidder-badge"));
        lore.add(manager.t("seller", "seller", listing.sellerName()));
        lore.add(manager.t("current-bid", "price", manager.format(listing.currency(), listing.displayPrice())));
        lore.add(manager.t("bids", "bids", String.valueOf(listing.bidCount())));
        if (!winning) {
            lore.add(manager.t("leader", "bidder", listing.topBidderName() == null ? manager.t("no-leader") : listing.topBidderName()));
        }
        lore.add("");
        lore.add(manager.t("ends-in", "time", manager.endsIn(listing)));
        lore.add("");
        if (!winning && player.getUniqueId().equals(listing.topBidderId())) {
            lore.add(manager.t("other-profile-leads"));
        }
        lore.add(manager.t(winning && listing.status() == ListingStatus.SOLD ? "won" : !listing.isOpen() ? "listing-ended" : winning ? "winning" : "click-bid-again"));
        return GuiUtil.appendLore(manager.listingItem(listing), lore);
    }

    private boolean isTopBidder(Listing listing) {
        return listing.topBidderId() != null && listing.topBidderId().equals(player.getUniqueId())
                && !manager.onOtherProfile(player, listing.bidderProfile());
    }

    private int topBidCount() {
        int n = 0;
        for (Listing l : listings) {
            if (isTopBidder(l)) {
                n++;
            }
        }
        return n;
    }

    @Override
    public void tick() {
        shown.tick();
    }

    @Override
    public Collection<UUID> watched() {
        return shown.ids();
    }

    @Override
    public void update(Map<UUID, BidState> states) {
        boolean changed = false;
        for (int i = 0; i < listings.size(); i++) {
            Listing fresh = listings.get(i).with(states.get(listings.get(i).id()));
            changed |= fresh != listings.get(i);
            listings.set(i, fresh);
        }
        if (changed) {
            render();
        }
    }

    @Override
    public void onClick(InventoryClickEvent event) {
        if (!isTopClick(event)) {
            return;
        }
        Listing listing = shown.at(event.getSlot());
        if (listing != null) {
            if (listing.isOpen() && manager.readable(listing)) manager.openBid(player, listing, null, null, manager.config().defaultSort(), 0);
            return;
        }
        switch (MenuTemplate.actionOf(event.getCurrentItem())) {
            case PREV_PAGE -> {
                if (page > 0) {
                    page--;
                    render();
                }
            }
            case NEXT_PAGE -> {
                page++;
                render();
            }
            case OPEN_HUB -> manager.openHub(player);
            case OPEN_BROWSE -> manager.openBrowse(player);
            case CLOSE -> player.closeInventory();
            default -> {
            }
        }
    }
}
