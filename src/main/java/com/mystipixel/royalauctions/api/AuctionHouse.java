package com.mystipixel.royalauctions.api;

import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * The auction house for another plugin's menus ({@link AuctionMenus}). RoyalAuctions registers it with
 * Bukkit's {@code ServicesManager} once enabled. Call it on the main thread; every callback runs on the
 * main thread. Actions take the same checks, payments, journal and chat messages as the chest menus,
 * then run their callback, also after a refusal.
 */
public interface AuctionHouse {

    enum Sort { NEWEST, OLDEST, PRICE_LOW, PRICE_HIGH, ENDING_SOON }

    /** One page of listings and the number of all that match. */
    record Page(List<AuctionListing> rows, int total) {
        public Page {
            rows = List.copyOf(rows);
        }
    }

    /** Active auctions the player bid on, of which they lead {@code winning}, and their active listings. */
    record Counts(int bids, int winning, int selling) { }

    enum Kind { ANY, AUCTION, BUY_NOW }

    /**
     * What {@link #browse(Filter, Sort, int, int, Consumer)} looks for. Null category or rarity: any; null or blank
     * search: everything. The search is what a player types in the menus, so it may hold {@code seller:Name},
     * {@code min:1m} and {@code max:5m}.
     */
    record Filter(String category, String rarity, Kind kind, String search) {
        public Filter {
            kind = kind == null ? Kind.ANY : kind;
        }
    }

    /** One bid of an auction; {@code placedAt} is in epoch milliseconds. */
    record Bid(UUID bidderId, String bidderName, double amount, long placedAt) { }

    /**
     * What a single one of an item goes for: the cheapest buy-now listing up now, and the last sale of any kind.
     * {@code lastSoldAt} is in epoch milliseconds, 0 without a sale.
     */
    record Prices(OptionalDouble lowest, OptionalDouble lastSold, long lastSoldAt) { }

    // -- Settings

    List<AuctionCategory> categories();

    /** The rarities listings can be filtered by, in config order; empty without eco rarities or with the filter off. */
    List<AuctionRarity> rarities();

    /** The category {@code item} is listed under. */
    String category(ItemStack item);

    /** Whether items of the category may be listed. */
    boolean sellable(String category);

    /** Currency ids new listings may be priced in now, in config order. */
    List<String> currencies();

    /** The currency's label. */
    String currencyName(String currency);

    /** An amount in the currency's own format. */
    String format(String currency, double amount);

    /** Listing durations offered, in hours. */
    List<Integer> durations();

    int defaultDuration();

    Sort defaultSort();

    /** The lowest price a listing may ask. */
    double minimumPrice();

    /** The non-refundable fee to list at {@code price}, before any seller's mayor discount. */
    double fee(String currency, double price);

    /**
     * The fee {@code seller} pays to list at {@code price} right now, a RoyalMayors perk included. Call on the
     * main thread; {@link #sell} charges the same while the perk holds.
     */
    default double fee(Player seller, String currency, double price) {
        return fee(currency, price);
    }

    /**
     * The sale tax {@code seller} would pay if a listing made now sold at {@code price}, 0 when tax is off. It is
     * taken from the payout, not charged. Call on the main thread.
     */
    default double saleTax(Player seller, String currency, double price) {
        return 0;
    }

    /** Active listings the player may hold on one profile, negative when unlimited. */
    int listingLimit(Player seller);

    /** The lowest bid the auction accepts now. */
    double minimumBid(AuctionListing listing);

    /** Sale earnings wait in the collection until claimed, instead of being paid at once. */
    boolean manualEarnings();

    /**
     * A typed amount ({@code 1500}, {@code 1.5k}, {@code 2m}; commas are thousands separators), empty when
     * not a positive number.
     */
    OptionalDouble amount(String input);

    /** Whether the currency holds {@code amount} exactly, within its {@code scale()}. */
    boolean fits(String currency, double amount);

    // -- Reads

    /**
     * Active listings matching the filters (null: any category; null or blank: no search), {@code page}
     * from 0.
     */
    void browse(String category, String search, Sort sort, int page, int perPage, Consumer<Page> result);

    /** Active listings matching the filter, {@code page} from 0. */
    void browse(Filter filter, Sort sort, int page, int perPage, Consumer<Page> result);

    /** The auction's last {@code limit} bids, newest first. A player who raised their own bid has one per raise. */
    void bids(UUID auction, int limit, Consumer<List<Bid>> result);

    /**
     * What the item goes for in the currency. Listings compare when their items are the same apart
     * from stack size and wear. Without prices for a filled shulker box, and while existing listings are still being
     * indexed after an update.
     */
    void prices(ItemStack item, String currency, Consumer<Prices> result);

    /** The listing as stored now; empty once it is no longer active (sold, withdrawn, expired). */
    void listing(UUID id, Consumer<Optional<AuctionListing>> result);

    /** A seller's active listings, on every profile of theirs. */
    void sellerListings(UUID seller, Consumer<List<AuctionListing>> result);

    /**
     * The player's own active listings on the RoyalSkyblock profile they are on, or all of them on a server without
     * profiles. Like {@link #bidListings}, {@link #claims}, {@link #earnings} and {@link #counts}, which answer for that
     * profile too, it finds nothing while the profile is loading or the player is offline on a server with profiles.
     */
    default void ownListings(Player seller, Consumer<List<AuctionListing>> result) {
        sellerListings(seller.getUniqueId(), result);
    }

    /** Active auctions the player bid on. */
    void bidListings(UUID bidder, Consumer<List<AuctionListing>> result);

    /** Items waiting in the player's collection. */
    void claims(UUID owner, Consumer<List<AuctionClaim>> result);

    /** Sale earnings waiting for the player, per currency (empty without {@link #manualEarnings()}). */
    void earnings(UUID seller, Consumer<Map<String, Double>> result);

    void counts(UUID player, Consumer<Counts> result);

    // -- Actions

    /** Buys a buy-now listing at the price {@code shown}. */
    void buy(Player buyer, AuctionListing shown, Runnable done);

    /**
     * What a bid of {@code amount} costs the player now: the whole bid, or only the difference when they already
     * lead. A leader on another RoyalSkyblock profile than the one that bid pays it all, and that one is refunded.
     */
    double bidCharge(Player bidder, AuctionListing shown, double amount);

    /**
     * Bids on an auction and takes {@link #bidCharge}. A leader who was outbid since {@code shown} was read is
     * refused, so nobody pays more than it told them.
     */
    void bid(Player bidder, AuctionListing shown, double amount, Runnable done);

    /** Withdraws the player's own listing; the item goes to their collection. */
    void cancel(Player seller, AuctionListing shown, Runnable done);

    /** Moves a collection item into the player's inventory. */
    void claim(Player player, UUID claim, Runnable done);

    void claimEarnings(Player player, Runnable done);

    /**
     * Lists the stack in inventory {@code slot}, which must still equal {@code expected}, paying the fee.
     * {@code done} gets whether the listing was made; a refused one gives the item back (to the
     * collection when the inventory is full).
     */
    void sell(Player seller, int slot, ItemStack expected, double price, boolean auction, int hours,
              String currency, Consumer<Boolean> done);
}
