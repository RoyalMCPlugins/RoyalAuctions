package com.mystipixel.royalauctions.hooks;

import com.mystipixel.royalauctions.api.AuctionBidEvent;
import com.mystipixel.royalauctions.api.AuctionListedEvent;
import com.mystipixel.royalauctions.api.AuctionListing;
import com.mystipixel.royalauctions.api.AuctionSoldEvent;
import com.willfp.libreforge.DispatcherKt;
import com.willfp.libreforge.triggers.Trigger;
import com.willfp.libreforge.triggers.TriggerData;
import com.willfp.libreforge.triggers.TriggerParameter;
import com.willfp.libreforge.triggers.Triggers;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The libreforge triggers {@code auction_list}, {@code auction_bid}, {@code auction_sell} and {@code auction_buy},
 * for EcoQuests, EcoSkills, EcoBattlepass and the rest. Like the Bazaar's: {@code text} is the item's id,
 * {@code value} how many, {@code alt_value} the price or bid and {@code item} the item. They only reach players on
 * this server, on the RoyalSkyblock profile that listed, bid, sold or bought. Does nothing without libreforge, which eco plugins load while the server starts, so it is waited for.
 */
public final class LibreforgeTriggers implements Listener {

    public static final String LIBREFORGE = "libreforge";

    private static final String LIST = "auction_list", BID = "auction_bid", SELL = "auction_sell", BUY = "auction_buy";

    private final Logger logger;
    private final Function<ItemStack, String> itemId;
    // whether the player is on this profile now
    private final BiPredicate<UUID, UUID> onProfile;
    // null until registered; its class needs libreforge
    private Registered registered;
    private boolean failed;

    public LibreforgeTriggers(Logger logger, Function<ItemStack, String> itemId, BiPredicate<UUID, UUID> onProfile) {
        this.onProfile = onProfile;
        this.logger = logger;
        this.itemId = itemId;
    }

    public void registerIfEnabled(Plugin libreforge) {
        if (registered != null || failed || libreforge == null || !libreforge.isEnabled()) {
            return;
        }
        try {
            registered = new Registered();
            logger.info("libreforge detected: triggers auction_list, auction_bid, auction_sell and auction_buy enabled.");
        } catch (RuntimeException | LinkageError e) {
            failed = true;
            logger.log(Level.WARNING, "Could not add the auction triggers to this version of libreforge. The auction"
                    + " house is not affected.", e);
        }
    }

    @EventHandler
    public void onPluginEnable(PluginEnableEvent event) {
        if (event.getPlugin().getName().equals(LIBREFORGE)) {
            registerIfEnabled(event.getPlugin());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onListed(AuctionListedEvent event) {
        fire(LIST, event.listing().sellerId(), event.listing().sellerProfile(), event.listing(), event.listing().price());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBid(AuctionBidEvent event) {
        fire(BID, event.bidderId(), event.bidderProfile(), event.listing(), event.amount());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onSold(AuctionSoldEvent event) {
        fire(SELL, event.sellerId(), event.sellerProfile(), event.listing(), event.price());
        fire(BUY, event.buyerId(), event.buyerProfile(), event.listing(), event.price());
    }

    private void fire(String trigger, UUID who, UUID profile, AuctionListing listing, double price) {
        if (registered == null || failed || listing == null) {
            return;
        }
        Player player = Bukkit.getPlayer(who);
        // quests and skills are the profile's, so another one gets nothing
        if (player == null || !onProfile.test(who, profile)) {
            return;
        }
        ItemStack item;
        String id;
        try {
            item = listing.item();
            id = itemId.apply(item);
        } catch (RuntimeException | LinkageError unreadable) {
            return; // nothing to match a quest against
        }
        try {
            registered.fire(trigger, player, id, item, price);
        } catch (LinkageError e) {
            failed = true;
            logger.log(Level.WARNING, "The auction triggers don't work with this version of libreforge. The auction"
                    + " house is not affected.", e);
        } catch (RuntimeException e) {
            // an effect that fails for the seller must not keep the buyer's trigger from firing
            logger.log(Level.WARNING, "An effect of the libreforge trigger " + trigger + " failed", e);
        }
    }

    // Bukkit reads the signature of every method of a listener, so libreforge types may only appear in here
    static final class Registered {

        private final Map<String, AuctionTrigger> triggers = new HashMap<>();

        Registered() {
            add(LIST, "Fires when a player lists an item on the Auction House.");
            add(BID, "Fires when a player bids on an auction.");
            add(SELL, "Fires for the seller when their listing sells, while they are online.");
            add(BUY, "Fires for the buyer of a listing or the winner of an auction, while they are online.");
        }

        private void add(String id, String description) {
            AuctionTrigger trigger = new AuctionTrigger(id, description);
            Triggers.INSTANCE.register(trigger);
            triggers.put(id, trigger);
        }

        void fire(String trigger, Player player, String itemId, ItemStack item, double price) {
            TriggerData data = data(player, itemId, item, item.getAmount(), price);
            triggers.get(trigger).dispatch(data.getDispatcher(), data, null, false);
        }

        static TriggerData data(Player player, String itemId, ItemStack item, int amount, double price) {
            return new TriggerData(DispatcherKt.toDispatcher(player), player, null, null, null, player.getLocation(),
                    null, null, item, itemId, amount, price);
        }
    }

    private static final class AuctionTrigger extends Trigger {

        private final String description;

        AuctionTrigger(String id, String description) {
            super(id);
            this.description = description;
        }

        @Override
        public Set<TriggerParameter> getParameters() {
            return Set.of(TriggerParameter.PLAYER, TriggerParameter.LOCATION, TriggerParameter.ITEM,
                    TriggerParameter.TEXT, TriggerParameter.VALUE, TriggerParameter.ALT_VALUE);
        }

        @Override
        public String getDescription() {
            return description;
        }
    }
}
