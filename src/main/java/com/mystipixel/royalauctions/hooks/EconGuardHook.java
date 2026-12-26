package com.mystipixel.royalauctions.hooks;

import com.mystipixel.royalauctions.data.AuctionTransactions;
import com.mystipixel.royalcommon.hooks.EconGuardReporter;
import org.bukkit.Bukkit;
import org.bukkit.inventory.ItemStack;

import java.lang.reflect.Method;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Optional EconGuard integration. Every call is a no-op when EconGuard is absent or too old. Bids and purchases first
 * pass {@link #allow}, EconGuard's {@code allowTrade} veto. Reports carry the RoyalSkyblock profile the money or item
 * was on and the other player's, null where there is none or it isn't known; an older EconGuard gets them without.
 */
public final class EconGuardHook {

    private static final String SOURCE_AUCTION = "auction";

    private final EconGuardReporter reporter;
    private final Method veto;
    private final Logger logger;
    private final AtomicBoolean vetoFailureLogged = new AtomicBoolean();

    public EconGuardHook(Logger logger) {
        this.logger = logger;
        this.reporter = new EconGuardReporter(logger);
        Method resolved = null;
        if (reporter.isPresent()) {
            try {
                resolved = Bukkit.getPluginManager().getPlugin("EconGuard").getClass().getClassLoader()
                        .loadClass("com.mystipixel.econguard.api.EconGuard").getMethod("allowTrade", UUID.class);
            } catch (ReflectiveOperationException | LinkageError oldEconGuard) {
                // Predates the veto bridge: reporting still works, allow() permits.
            }
        }
        this.veto = resolved;
    }

    public boolean isPresent() {
        return reporter.isPresent();
    }

    /** Whether the installed EconGuard exposes the pre-trade veto (its enforcement decides the rest). */
    public boolean hasVeto() {
        return veto != null;
    }

    /** Any failure to answer permits. */
    public boolean allow(UUID player) {
        if (veto == null) {
            return true;
        }
        try {
            return (boolean) veto.invoke(null, player);
        } catch (Throwable failure) {
            if (vetoFailureLogged.compareAndSet(false, true)) {
                logger.log(Level.WARNING, "EconGuard's trade veto failed; auctions are allowed until it answers again."
                        + " Further failures are not logged.", failure);
            }
            return true;
        }
    }

    /**
     * Tells EconGuard what a buyer got for {@code paid}, so an item sold far below its worth is seen as
     * the gift it is. Does nothing on an EconGuard that does not weigh sales. Never throws.
     */
    public void purchased(UUID buyer, String buyerName, UUID seller, String sellerName, double paid,
                          ItemStack item, String itemName, UUID buyerProfile, UUID sellerProfile) {
        if (item != null) {
            reporter.recordPurchase(buyer, buyerName, seller, sellerName, SOURCE_AUCTION, paid, List.of(item),
                    describe(item, itemName), text(buyerProfile), text(sellerProfile));
        }
    }

    /**
     * Reports a seller's payout with the item it was for, so EconGuard checks what was paid above the
     * item's worth. Sends the plain money report when EconGuard is older or the item is unknown;
     * not when this one failed, which could store the sale twice.
     */
    public void saleIncome(UUID seller, String sellerName, String action, double amount, UUID buyer, String buyerName,
                           String itemName, ItemStack item, UUID sellerProfile, UUID buyerProfile) {
        if (item == null || !reporter.recordSaleIncome(seller, sellerName, SOURCE_AUCTION, action, amount, buyer, buyerName,
                itemName, List.of(item), text(sellerProfile), text(buyerProfile))) {
            report(seller, sellerName, action, amount, true, buyer, buyerName, itemName, sellerProfile, buyerProfile);
        }
    }

    private static String describe(ItemStack item, String itemName) {
        String text = item.getAmount() + "x " + item.getType().name();
        return itemName == null || itemName.isBlank() ? text : text + " \"" + itemName + "\"";
    }

    // GONE stands for a deleted profile whose id is no longer known
    private static String text(UUID profile) {
        return profile == null || AuctionTransactions.GONE.equals(profile) ? null : profile.toString();
    }

    /**
     * Fire-and-forget report of a money movement. {@code amount} is positive; {@code incoming} is true
     * when the money goes to {@code player}; {@code counterparty} may be null. Never throws.
     */
    public void report(UUID player, String playerName, String action, double amount, boolean incoming, UUID counterparty,
                       String counterpartyName, String item, UUID profile, UUID counterpartyProfile) {
        reporter.record(player, playerName, SOURCE_AUCTION, action, amount, incoming, Double.NaN, counterparty,
                counterpartyName, item, null, text(profile), text(counterpartyProfile));
    }
}
