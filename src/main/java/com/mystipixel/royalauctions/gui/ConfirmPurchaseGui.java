package com.mystipixel.royalauctions.gui;

import com.mystipixel.royalauctions.data.BidState;
import com.mystipixel.royalauctions.data.ItemPrices;
import com.mystipixel.royalauctions.data.Listing;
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

/** Confirm Purchase (Buy It Now) menu, laid out by gui/confirm-purchase.yml. */
public final class ConfirmPurchaseGui extends AuctionGui {

    private final GuiManager manager;
    private final MenuTemplate template;
    private Listing listing;
    private final String category;
    private final String search;
    private final SortOrder sort;
    private final int page;
    private ItemPrices prices;
    private boolean open;
    private boolean submitted;

    public ConfirmPurchaseGui(GuiManager manager, Listing listing, String category, String search,
                              SortOrder sort, int page) {
        this.manager = manager;
        this.template = manager.menus().confirmPurchase();
        this.listing = listing;
        this.category = category;
        this.search = search;
        this.sort = sort;
        this.page = page;
        this.inventory = Bukkit.createInventory(this, template.size(), Text.color(template.title(Map.of())));
        render();
        manager.loadPrices(listing.priceKey(), listing.currency(), found -> {
            prices = found;
            render();
        });
    }

    @Override
    public void tick() {
        if (listing.isOpen() != open) {
            render();
        }
    }

    @Override
    public Collection<UUID> watched() {
        return List.of(listing.id());
    }

    @Override
    public void update(Map<UUID, BidState> states) {
        listing = listing.with(states.get(listing.id()));
        tick();
    }

    private void render() {
        open = listing.isOpen();
        template.applyStatic(inventory, Map.of(
                "price", manager.format(listing.currency(), listing.price()),
                "seller", listing.sellerName()));
        int itemSlot = template.slotOf("item");
        if (itemSlot >= 0) {
            List<String> lore = new ArrayList<>(List.of(
                    "",
                    manager.t("price", "price", manager.format(listing.currency(), listing.price())),
                    manager.t("seller", "seller", listing.sellerName())));
            List<String> hints = manager.priceLines(prices, listing.quantity(), listing.currency());
            if (!hints.isEmpty()) {
                lore.add("");
                lore.addAll(hints);
            }
            if (!open) {
                lore.add("");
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
        Player player = (Player) event.getWhoClicked();
        switch (MenuTemplate.actionOf(event.getCurrentItem())) {
            case CONFIRM_PURCHASE -> {
                if (!submitted) {
                    submitted = true;
                    manager.service().purchase(player, listing,
                            () -> manager.openBrowse(player, category, search, sort, page));
                }
            }
            case OPEN_BROWSE, CANCEL -> manager.openBrowse(player, category, search, sort, page);
            default -> {
            }
        }
    }
}
