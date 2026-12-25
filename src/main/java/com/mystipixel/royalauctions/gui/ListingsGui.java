package com.mystipixel.royalauctions.gui;

import com.mystipixel.royalauctions.data.BidState;
import com.mystipixel.royalauctions.data.Listing;
import com.mystipixel.royalauctions.data.ListingStatus;
import com.mystipixel.royalauctions.data.PlacedBid;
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

/** Manage Auctions menu (gui/manage.yml); right-click a listing to cancel (blocked once bid on). */
public final class ListingsGui extends AuctionGui {

    private final GuiManager manager;
    private final MenuTemplate template;
    private final Player player;
    private final List<Listing> listings;
    private final ListingSlots shown;
    // the last bids of each auction, and how many bids it had when they were read
    private final Map<UUID, List<PlacedBid>> history = new HashMap<>();
    private final Map<UUID, Integer> historyAt = new HashMap<>();
    private int page;

    public ListingsGui(GuiManager manager, Player player, List<Listing> listings) {
        this.manager = manager;
        this.template = manager.menus().manage();
        this.player = player;
        this.listings = new ArrayList<>(listings);
        this.inventory = Bukkit.createInventory(this, template.size(), Text.color(template.title(Map.of())));
        this.shown = new ListingSlots(inventory, this::icon, l -> manager.endsIn(l)
                + manager.historyLines(history.get(l.id()), l.currency()));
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

        template.applyStatic(inventory, Map.of(
                "count", String.valueOf(listings.size()),
                "page", String.valueOf(page + 1),
                "pages", String.valueOf(pages)));

        int from = page * perPage;
        for (int i = 0; i < perPage && from + i < listings.size(); i++) {
            shown.put(slots.get(i), listings.get(from + i));
        }
        loadHistory();
    }

    private void loadHistory() {
        Collection<UUID> onScreen = shown.ids();
        List<UUID> changed = new ArrayList<>();
        for (Listing listing : listings) {
            if (listing.hasBids() && onScreen.contains(listing.id())
                    && !Integer.valueOf(listing.bidCount()).equals(historyAt.put(listing.id(), listing.bidCount()))) {
                changed.add(listing.id());
            }
        }
        manager.loadHistory(changed, bids -> {
            // read again with the next change on screen
            changed.stream().filter(id -> !bids.containsKey(id)).forEach(historyAt::remove);
            history.putAll(bids);
            shown.redraw(bids.keySet());
        });
    }

    private ItemStack icon(Listing listing) {
        List<String> lore = new ArrayList<>();
        lore.add("");
        if (listing.isAuction()) {
            lore.add(manager.t("type-line", "type", manager.t("type.auction")));
            lore.add(manager.t("current-bid", "price", manager.format(listing.currency(), listing.displayPrice())));
            lore.add(manager.t("bids", "bids", String.valueOf(listing.bidCount())));
            lore.addAll(manager.historyLines(history.get(listing.id()), listing.currency()));
        } else {
            lore.add(manager.t("type-line", "type", manager.t("type.bin")));
            lore.add(manager.t("price", "price", manager.format(listing.currency(), listing.price())));
        }
        lore.add(manager.t("ends-in", "time", manager.endsIn(listing)));
        lore.add("");
        if (manager.onOtherProfile(player, listing.sellerProfile())) {
            lore.add(manager.t("other-profile"));
        }
        lore.add(manager.t(listing.status() != ListingStatus.ACTIVE ? "listing-ended" : listing.hasBids() ? "cannot-cancel" : "right-click-cancel"));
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
            if (!event.isRightClick() || listing.status() != ListingStatus.ACTIVE) {
                return;
            }
            if (listing.hasBids()) {
                manager.messages().send(player, "cancel.has-bids");
                return;
            }
            manager.confirmCancel(player, listing, page);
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
