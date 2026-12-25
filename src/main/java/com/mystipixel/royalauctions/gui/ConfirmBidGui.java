package com.mystipixel.royalauctions.gui;

import com.mystipixel.royalauctions.api.AuctionCurrency;
import com.mystipixel.royalauctions.data.BidState;
import com.mystipixel.royalauctions.data.Listing;
import com.mystipixel.royalauctions.data.SortOrder;
import com.mystipixel.royalauctions.gui.menu.MenuTemplate;
import com.mystipixel.royalauctions.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Confirm Bid menu, laid out by gui/confirm-bid.yml. Skipped with {@code confirmations.bid: false}. */
public final class ConfirmBidGui extends AuctionGui {

    private final GuiManager manager;
    private final MenuTemplate template;
    private final Player player;
    // the auction the player agreed to bid on: what they pay is worked out from it
    private final Listing listing;
    // the same auction as it is now, for the lore
    private Listing live;
    private String time;
    private final double pay;
    private final double amount;
    private final String category;
    private final String search;
    private final SortOrder sort;
    private final int page;
    private boolean submitted;

    public ConfirmBidGui(GuiManager manager, Player player, Listing listing, double amount,
                         String category, String search, SortOrder sort, int page) {
        this.manager = manager;
        this.template = manager.menus().confirmBid();
        this.player = player;
        this.listing = listing;
        this.live = listing;
        this.pay = manager.service().bidCharge(listing, player.getUniqueId(), amount);
        this.amount = amount;
        this.category = category;
        this.search = search;
        this.sort = sort;
        this.page = page;

        Map<String, String> ph = new HashMap<>();
        String currency = listing.currency();
        ph.put("bid", manager.format(currency, amount));
        ph.put("pay", manager.format(currency, pay));
        ph.put("current_bid", manager.format(currency, listing.displayPrice()));
        ph.put("seller", listing.sellerName());
        // Only Vault exposes a balance.
        ph.put("balance", AuctionCurrency.MONEY.equals(currency)
                ? manager.format(currency, manager.vault().balance(player)) : manager.t("balance-unknown"));

        this.inventory = Bukkit.createInventory(this, template.size(), Text.color(template.title(ph)));
        template.applyStatic(inventory, ph);
        renderItem();
    }

    @Override
    public void tick() {
        if (!manager.endsIn(live).equals(time)) {
            renderItem();
        }
    }

    @Override
    public Collection<UUID> watched() {
        return List.of(listing.id());
    }

    @Override
    public void update(Map<UUID, BidState> states) {
        Listing fresh = live.with(states.get(listing.id()));
        if (fresh != live) {
            live = fresh;
            renderItem();
        }
    }

    private void renderItem() {
        String currency = listing.currency();
        time = manager.endsIn(live);
        int itemSlot = template.slotOf("item");
        if (itemSlot >= 0) {
            List<String> lore = new ArrayList<>();
            lore.add("");
            lore.add(manager.t("seller", "seller", listing.sellerName()));
            lore.add(live.hasBids()
                    ? manager.t("current-bid", "price", manager.format(currency, live.currentBid()))
                    : manager.t("starting-bid", "price", manager.format(currency, listing.price())));
            lore.add(manager.t("your-bid", "price", manager.format(currency, amount)));
            if (pay < amount) {
                lore.add(manager.t("raise-pay", "price", manager.format(currency, pay)));
            }
            lore.add("");
            lore.add(manager.t("ends-in", "time", time));
            if (!live.isOpen()) {
                lore.add(manager.t("listing-ended"));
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
            case CONFIRM_BID -> {
                if (!submitted) {
                    submitted = true;
                    manager.service().placeBid(player, listing, amount,
                            () -> manager.openBrowse(player, category, search, sort, page));
                }
            }
            case BACK, CANCEL -> manager.reopenBid(player, listing, category, search, sort, page);
            case OPEN_BROWSE -> manager.openBrowse(player, category, search, sort, page);
            case CLOSE -> player.closeInventory();
            default -> {
            }
        }
    }
}
