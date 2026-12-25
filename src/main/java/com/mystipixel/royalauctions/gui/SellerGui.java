package com.mystipixel.royalauctions.gui;

import com.mystipixel.royalauctions.data.BidState;
import com.mystipixel.royalauctions.data.Listing;
import com.mystipixel.royalauctions.gui.menu.MenuTemplate;
import com.mystipixel.royalauctions.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** One seller's active auctions ({@code /ah <username>}), laid out by gui/seller.yml. */
public final class SellerGui extends AuctionGui {

    private final GuiManager manager;
    private final MenuTemplate template;
    private final Player player;
    private final String sellerName;
    private final List<Listing> listings;
    private final ListingSlots shown;
    private int page;

    public SellerGui(GuiManager manager, Player player, String sellerName, List<Listing> listings) {
        this.manager = manager;
        this.template = manager.menus().seller();
        this.player = player;
        this.sellerName = sellerName;
        this.listings = new ArrayList<>(listings);
        this.inventory = Bukkit.createInventory(this, template.size(),
                Text.color(template.title(Map.of("seller", sellerName))));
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

        Map<String, String> ph = new HashMap<>();
        ph.put("seller", sellerName);
        ph.put("count", String.valueOf(listings.size()));
        ph.put("page", String.valueOf(page + 1));
        ph.put("pages", String.valueOf(pages));
        template.applyStatic(inventory, ph);

        int from = page * perPage;
        for (int i = 0; i < perPage && from + i < listings.size(); i++) {
            shown.put(slots.get(i), listings.get(from + i));
        }
    }

    private ItemStack icon(Listing listing) {
        List<String> lore = new ArrayList<>();
        lore.add("");
        lore.add(manager.t("seller", "seller", listing.sellerName()));
        if (listing.isAuction()) {
            lore.add(manager.t("type-line", "type", manager.t("type.auction")));
            lore.add(manager.t("bid-price-line", "label", manager.t(listing.hasBids() ? "label.current-bid" : "label.starting-bid"),
                    "price", manager.format(listing.currency(), listing.displayPrice())));
            lore.add(manager.t("bids", "bids", String.valueOf(listing.bidCount())));
            lore.add(manager.t("top-bidder", "bidder",
                    listing.topBidderName() == null ? manager.t("none") : listing.topBidderName()));
        } else {
            lore.add(manager.t("type-line", "type", manager.t("type.bin")));
            lore.add(manager.t("bin-price-line", "price", manager.format(listing.currency(), listing.price())));
        }
        lore.add("");
        lore.add(manager.t("ends-in", "time", manager.endsIn(listing)));
        lore.add("");
        lore.add(!listing.isOpen() ? manager.t("listing-ended") : listing.sellerId().equals(player.getUniqueId())
                ? manager.t("own-listing")
                : manager.t(listing.isAuction() ? "click-bid" : "click-buy"));

        return GuiUtil.appendLore(manager.listingItem(listing), lore);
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
            if (listing.sellerId().equals(player.getUniqueId()) || !listing.isOpen() || !manager.readable(listing)) {
                return; // can't buy/bid on your own, or on one that ended or no longer reads
            }
            if (listing.isAuction()) {
                manager.openBid(player, listing, null, null, manager.config().defaultSort(), 0);
            } else {
                manager.openConfirm(player, listing, null, null, manager.config().defaultSort(), 0);
            }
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
