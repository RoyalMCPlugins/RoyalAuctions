package com.mystipixel.royalauctions.gui;

import com.mystipixel.royalauctions.data.BidState;
import com.mystipixel.royalauctions.data.Listing;
import com.mystipixel.royalauctions.data.PlacedBid;
import com.mystipixel.royalauctions.data.SortOrder;
import com.mystipixel.royalauctions.gui.menu.MenuTemplate;
import com.mystipixel.royalauctions.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Place Bid menu, laid out by gui/bid.yml. */
public final class BidGui extends AuctionGui {

    private final GuiManager manager;
    // how long the minimum bid must have stood before one click may pay it without a confirm screen
    private static final long SETTLE_MILLIS = 1000;

    private final MenuTemplate template;
    private final Player player;
    private Listing listing;
    private final String category;
    private final String search;
    private final SortOrder sort;
    private final int page;
    private double minBid;
    private long minBidChanged;
    private String time;
    private List<PlacedBid> history = List.of();

    public BidGui(GuiManager manager, Player player, Listing listing, String category, String search, SortOrder sort, int page) {
        this.manager = manager;
        this.template = manager.menus().bid();
        this.player = player;
        this.listing = listing;
        this.category = category;
        this.search = search;
        this.sort = sort;
        this.page = page;
        this.minBid = manager.service().minimumBid(listing);
        this.inventory = Bukkit.createInventory(this, template.size(), Text.color(template.title(Map.of())));
        render();
        loadHistory();
    }

    private void loadHistory() {
        if (!listing.hasBids()) {
            return;
        }
        manager.loadHistory(List.of(listing.id()), bids -> {
            history = bids.getOrDefault(listing.id(), history);
            render();
        });
    }

    @Override
    public void tick() {
        if (!manager.endsIn(listing).equals(time)) {
            render();
        }
    }

    @Override
    public Collection<UUID> watched() {
        return List.of(listing.id());
    }

    @Override
    public void update(Map<UUID, BidState> states) {
        Listing fresh = listing.with(states.get(listing.id()));
        if (fresh == listing) {
            return;
        }
        boolean bid = fresh.bidCount() != listing.bidCount();
        listing = fresh;
        double minimum = manager.service().minimumBid(listing);
        if (minimum != minBid) {
            minBid = minimum;
            minBidChanged = System.currentTimeMillis();
        }
        render();
        if (bid) {
            loadHistory();
        }
    }

    private void render() {
        time = manager.endsIn(listing);
        double pay = manager.service().bidCharge(listing, player.getUniqueId(), minBid);
        template.applyStatic(inventory, Map.of(
                "min_bid", manager.format(listing.currency(), minBid),
                "pay", manager.format(listing.currency(), pay),
                "current_bid", manager.format(listing.currency(), listing.displayPrice()),
                "seller", listing.sellerName()));

        int itemSlot = template.slotOf("item");
        if (itemSlot >= 0) {
            List<String> lore = new ArrayList<>();
            lore.add("");
            lore.add(manager.t("seller", "seller", listing.sellerName()));
            if (listing.hasBids()) {
                lore.add(manager.t("current-bid", "price", manager.format(listing.currency(), listing.currentBid())));
                lore.add(manager.t("top-bidder", "bidder", listing.topBidderName()));
                lore.add(manager.t("bids", "bids", String.valueOf(listing.bidCount())));
            } else {
                lore.add(manager.t("starting-bid", "price", manager.format(listing.currency(), listing.price())));
                lore.add(manager.t("no-bids"));
            }
            lore.add(manager.t("ends-in", "time", time));
            if (pay < minBid) {
                lore.add("");
                lore.add(manager.t("raise-hint"));
            }
            List<String> bids = manager.historyLines(history, listing.currency());
            if (!bids.isEmpty()) {
                lore.add("");
                lore.addAll(bids);
            }
            inventory.setItem(itemSlot, GuiUtil.appendLore(manager.listingItem(listing), lore));
        }
    }

    @Override
    public void onClick(InventoryClickEvent event) {
        if (!isTopClick(event)) {
            return;
        }
        switch (MenuTemplate.actionOf(event.getCurrentItem())) {
            case BID_MIN -> {
                // without a confirm screen, a click aimed at the old price must not pay the new one
                if (manager.config().confirmBid() || System.currentTimeMillis() - minBidChanged >= SETTLE_MILLIS) {
                    manager.confirmBid(player, listing, minBid, category, search, sort, page);
                }
            }
            case BID_CUSTOM -> manager.beginBidInput(player, listing, category, search, sort, page);
            case OPEN_BROWSE, BACK -> manager.openBrowse(player, category, search, sort, page);
            default -> {
            }
        }
    }
}
