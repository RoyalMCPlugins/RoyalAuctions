package com.mystipixel.royalauctions.gui;

import com.mystipixel.royalauctions.api.AuctionCurrency;
import com.mystipixel.royalauctions.data.Listing;
import com.mystipixel.royalauctions.data.SortOrder;
import com.mystipixel.royalauctions.gui.menu.MenuTemplate;
import com.mystipixel.royalauctions.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Confirm Bid menu, laid out by gui/confirm-bid.yml. Skipped with {@code confirmations.bid: false}. */
public final class ConfirmBidGui extends AuctionGui {

    private final GuiManager manager;
    private final MenuTemplate template;
    private final Player player;
    private final Listing listing;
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
        this.amount = amount;
        this.category = category;
        this.search = search;
        this.sort = sort;
        this.page = page;

        Map<String, String> ph = new HashMap<>();
        String currency = listing.currency();
        ph.put("bid", manager.format(currency, amount));
        ph.put("current_bid", manager.format(currency, listing.displayPrice()));
        ph.put("seller", listing.sellerName());
        // Only Vault exposes a balance.
        ph.put("balance", AuctionCurrency.MONEY.equals(currency)
                ? manager.format(currency, manager.vault().balance(player)) : manager.t("balance-unknown"));

        this.inventory = Bukkit.createInventory(this, template.size(), Text.color(template.title(ph)));
        template.applyStatic(inventory, ph);

        int itemSlot = template.slotOf("item");
        if (itemSlot >= 0) {
            List<String> lore = new ArrayList<>();
            lore.add("");
            lore.add(manager.t("seller", "seller", listing.sellerName()));
            lore.add(listing.hasBids()
                    ? manager.t("current-bid", "price", manager.format(currency, listing.currentBid()))
                    : manager.t("starting-bid", "price", manager.format(currency, listing.price())));
            lore.add(manager.t("your-bid", "price", manager.format(currency, amount)));
            lore.add("");
            lore.add(manager.t("ends-in", "time", manager.timeLeft(listing.expiresAt() - System.currentTimeMillis())));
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
