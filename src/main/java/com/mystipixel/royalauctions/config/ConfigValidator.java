package com.mystipixel.royalauctions.config;

import com.mystipixel.royalauctions.hooks.LevelsHook;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Warns about config values that would silently misbehave, on load and on {@code /ah reload}.
 * Warn-only: {@link PluginConfig} already applies safe fallbacks. Durations are checked while parsed.
 */
public final class ConfigValidator {

    private final JavaPlugin plugin;
    private final PluginConfig config;

    public ConfigValidator(JavaPlugin plugin, PluginConfig config) {
        this.plugin = plugin;
        this.config = config;
    }

    public void validate() {
        if (config.feePercent() < 0) {
            warn("listings.fee.percent is negative; the fee is floored at zero.");
        } else if (config.feePercent() > 1) {
            warn("listings.fee.percent is " + config.feePercent() + "; expected a fraction between 0 and 1 (e.g. 0.02 = 2%).");
        }
        double mayorMin = plugin.getConfig().getDouble("listings.fee.mayor-multiplier-min", 0.25);
        double mayorMax = plugin.getConfig().getDouble("listings.fee.mayor-multiplier-max", 1.0);
        if (!(mayorMin > 0)) {
            warn("listings.fee.mayor-multiplier-min is " + mayorMin + "; it must be above 0. Using 0.25.");
        }
        if (mayorMax < config.feeMayorMin()) {
            warn("listings.fee.mayor-multiplier-max is below mayor-multiplier-min; using " + config.feeMayorMin() + ".");
        }
        double taxPercent = plugin.getConfig().getDouble("listings.tax.percent", 0);
        if (taxPercent < 0 || taxPercent > 1) {
            warn("listings.tax.percent is " + taxPercent + "; expected a fraction between 0 and 1 (e.g. 0.01 = 1%)."
                    + " Using " + config.taxPercent() + ".");
        }
        if (plugin.getConfig().getDouble("listings.tax.minimum", 0) < 0) {
            warn("listings.tax.minimum is negative; it will act as no minimum tax.");
        }
        if (config.feeMinimum() < 0) {
            warn("listings.fee.minimum is negative; it will act as no minimum fee.");
        }
        if (config.minPrice() <= 0) {
            warn("listings.min-price is <= 0; players could list items for nothing.");
        }
        if (config.hasMaxPrice() && config.maxPrice() < config.minPrice()) {
            warn("listings.max-price (" + config.maxPrice() + ") is below listings.min-price ("
                    + config.minPrice() + "); no price would ever be valid.");
        }
        if (config.maxPerPlayer() == 0 && config.maxPerLevel().isEmpty()) {
            warn("listings.max-per-player is 0; nobody can create a listing. Use -1 for unlimited.");
        } else if (config.maxPerPlayer() < -1) {
            warn("listings.max-per-player is " + config.maxPerPlayer() + "; any negative value means unlimited."
                    + " Use -1 to say so explicitly.");
        }
        if (!config.maxPerLevel().isEmpty() && !LevelsHook.installed()) {
            warn("listings.max-per-level is set, but RoyalLevels is not installed. It is ignored.");
        }
        if (config.bidMinIncrement() <= 0) {
            warn("bidding.min-increment is <= 0; bids could be raised by nothing.");
        }
        if (config.bidIncrementPercent() < 0 || config.bidIncrementPercent() > 1) {
            warn("bidding.increment-percent is " + config.bidIncrementPercent()
                    + "; expected a fraction between 0 and 1 (e.g. 0.05 = 5%).");
        }
        int historyLines = plugin.getConfig().getInt("bidding.history-lines", 5);
        if (historyLines != config.bidHistoryLines()) {
            warn("bidding.history-lines is " + historyLines + "; it must be 0 to 20. Using " + config.bidHistoryLines() + ".");
        }
        double refresh = plugin.getConfig().getDouble("menu-refresh-seconds", 1);
        if (refresh != config.menuRefreshSeconds()) {
            warn("menu-refresh-seconds is " + refresh + "; it must be a whole number, 0 or more. Using "
                    + config.menuRefreshSeconds() + ".");
        }
        if (config.durations().isEmpty()) {
            warn("no valid listings.durations configured; falling back to a single 1-day option.");
        }
    }

    private void warn(String message) {
        plugin.getLogger().warning("Config warning: " + message);
    }
}
