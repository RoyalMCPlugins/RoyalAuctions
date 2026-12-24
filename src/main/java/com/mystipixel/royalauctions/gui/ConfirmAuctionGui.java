package com.mystipixel.royalauctions.gui;

import com.mystipixel.royalauctions.currency.Amounts;
import com.mystipixel.royalauctions.data.ListingType;
import com.mystipixel.royalauctions.data.TaxTerms;
import com.mystipixel.royalauctions.gui.menu.MenuTemplate;
import com.mystipixel.royalauctions.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Confirm Auction menu, laid out by gui/confirm-auction.yml. */
public final class ConfirmAuctionGui extends CreateFlowGui {

    private final MenuTemplate template;
    private boolean submitted;

    public ConfirmAuctionGui(GuiManager manager, Player player) {
        super(manager, player);
        this.template = manager.menus().confirmAuction();
        this.inventory = Bukkit.createInventory(this, template.size(), Text.color(template.title(Map.of())));
        render();
    }

    private void render() {
        CreateSession s = manager.session(player.getUniqueId());
        if (s == null || !s.hasItem()) {
            return;
        }
        boolean auction = s.type() == ListingType.AUCTION;
        String currency = s.currency();
        // read once here and kept on the session: confirming charges exactly the fee shown
        s.feeMultiplier(manager.service().feeMultiplier(player));
        double fee = manager.service().listingFee(currency, s.price(), s.feeMultiplier());

        TaxTerms tax = manager.service().taxTerms(player, currency);
        s.tax(tax);
        template.applyStatic(inventory, Map.of(
                "type", manager.t(auction ? "type.auction-plain" : "type.bin-plain"),
                "price", manager.format(currency, s.price()),
                "currency", manager.currencies().name(currency),
                "duration", manager.t("time.duration", "hours", String.valueOf(s.durationHours())),
                "fee", manager.format(currency, fee),
                "tax", tax == null ? manager.t("none") : manager.service().taxText(tax, currency)));

        int itemSlot = template.slotOf("item");
        if (itemSlot >= 0) {
            List<String> lore = new ArrayList<>();
            lore.add("");
            lore.add(manager.t("type-line", "type", manager.t(auction ? "type.auction" : "type.bin")));
            lore.add(manager.t(auction ? "starting-bid" : "price", "price", manager.format(currency, s.price())));
            lore.add(manager.t("duration", "hours", String.valueOf(s.durationHours())));
            lore.add(manager.t("listing-fee", "fee", manager.format(currency, fee)));
            if (tax != null) {
                lore.add(manager.t("sale-tax", "tax", manager.service().taxText(tax, currency)));
                // an auction's final price isn't known yet
                if (!auction) {
                    lore.add(manager.t("sale-earnings", "amount",
                            manager.format(currency, Math.max(0, Amounts.sum(s.price(), -tax.taxOn(s.price()))))));
                }
            }
            inventory.setItem(itemSlot, GuiUtil.appendLore(s.item(), lore));
        }
    }

    @Override
    public void onClick(InventoryClickEvent event) {
        if (!isTopClick(event)) {
            return;
        }
        switch (MenuTemplate.actionOf(event.getCurrentItem())) {
            case CONFIRM -> {
                if (!submitted) {
                    submitted = true;
                    manager.confirmCreate(player);
                }
            }
            case BACK, CANCEL -> manager.openCreate(player);
            default -> {
            }
        }
    }
}
