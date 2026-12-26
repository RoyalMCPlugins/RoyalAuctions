package com.mystipixel.econguard.api;

import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;

/** Stand-in for EconGuard's reflective bridge, so EconGuardHook can be tested without the plugin. */
public final class EconGuard {
    public static Predicate<UUID> veto = player -> true;

    private EconGuard() {
    }

    /** What was reported last, by method; the profiles are the last two. */
    public static final List<List<Object>> reports = new ArrayList<>();

    public static void record(UUID player, String playerName, String source, String action,
                              double amount, boolean incoming, double balanceAfter,
                              UUID counterparty, String counterpartyName, String item, String note) {
        reports.add(Arrays.asList("record", player, action, amount, null, null));
    }

    public static void record(UUID player, String playerName, String source, String action,
                              double amount, boolean incoming, double balanceAfter,
                              UUID counterparty, String counterpartyName, String item, String note,
                              String profile, String counterpartyProfile) {
        reports.add(Arrays.asList("record", player, action, amount, profile, counterpartyProfile));
    }

    public static void recordPurchase(UUID buyer, String buyerName, UUID seller, String sellerName, String source,
                                      double paid, List<ItemStack> items, String description,
                                      String buyerProfile, String sellerProfile) {
        reports.add(Arrays.asList("purchase", buyer, source, paid, buyerProfile, sellerProfile));
    }

    public static boolean allowTrade(UUID player) {
        return veto.test(player);
    }
}
