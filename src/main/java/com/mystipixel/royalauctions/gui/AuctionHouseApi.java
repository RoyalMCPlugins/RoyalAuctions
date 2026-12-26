package com.mystipixel.royalauctions.gui;

import com.mystipixel.royalauctions.api.AuctionCategory;
import com.mystipixel.royalauctions.api.AuctionClaim;
import com.mystipixel.royalauctions.api.AuctionHouse;
import com.mystipixel.royalauctions.api.AuctionListing;
import com.mystipixel.royalauctions.api.AuctionRarity;
import com.mystipixel.royalauctions.currency.Amounts;
import com.mystipixel.royalauctions.data.ItemPrices;
import com.mystipixel.royalauctions.data.Listing;
import com.mystipixel.royalauctions.data.ListingQuery;
import com.mystipixel.royalauctions.data.ListingStatus;
import com.mystipixel.royalauctions.data.ListingType;
import com.mystipixel.royalauctions.data.SortOrder;
import com.mystipixel.royalauctions.search.SearchRequest;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.UUID;
import java.util.function.Consumer;

/** {@link AuctionHouse} over the service and settings the chest menus use. */
public final class AuctionHouseApi implements AuctionHouse {

    private final GuiManager menus;

    public AuctionHouseApi(GuiManager menus) {
        this.menus = menus;
    }

    @Override
    public List<AuctionCategory> categories() {
        return List.copyOf(menus.categories().categories());
    }

    @Override
    public List<AuctionRarity> rarities() {
        return List.copyOf(menus.tiers().tiers());
    }

    @Override
    public String category(ItemStack item) {
        return menus.categories().categorize(item);
    }

    @Override
    public boolean sellable(String category) {
        return menus.config().canSellCategory(category);
    }

    @Override
    public List<String> currencies() {
        return menus.currencies().offered();
    }

    @Override
    public String currencyName(String currency) {
        return menus.currencies().name(currency);
    }

    @Override
    public String format(String currency, double amount) {
        return menus.format(currency, amount);
    }

    @Override
    public List<Integer> durations() {
        return menus.config().durations().stream().map(d -> d.hours()).toList();
    }

    @Override
    public int defaultDuration() {
        return menus.config().defaultDurationHours();
    }

    @Override
    public Sort defaultSort() {
        return Sort.valueOf(menus.config().defaultSort().name());
    }

    @Override
    public double minimumPrice() {
        return menus.config().minPrice();
    }

    @Override
    public double fee(String currency, double price) {
        return menus.service().listingFee(currency, price);
    }

    @Override
    public double fee(Player seller, String currency, double price) {
        return menus.service().listingFee(currency, price, menus.service().feeMultiplier(seller));
    }

    @Override
    public double saleTax(Player seller, String currency, double price) {
        return menus.service().saleTax(seller, currency, price);
    }

    @Override
    public int listingLimit(Player seller) {
        return menus.service().listingLimit(seller);
    }

    @Override
    public double minimumBid(AuctionListing listing) {
        return menus.service().minimumBid(own(listing));
    }

    @Override
    public boolean manualEarnings() {
        return menus.config().manualEarnings();
    }

    @Override
    public OptionalDouble amount(String input) {
        Double value = GuiManager.parsePositive(input);
        return value == null ? OptionalDouble.empty() : OptionalDouble.of(value);
    }

    @Override
    public boolean fits(String currency, double amount) {
        return Amounts.fits(amount, menus.currencies().scale(currency).orElse(0));
    }

    @Override
    public void browse(String category, String search, Sort sort, int page, int perPage, Consumer<Page> result) {
        browse(new Filter(category, null, Kind.ANY, search), sort, page, perPage, result);
    }

    @Override
    public void browse(Filter filter, Sort sort, int page, int perPage, Consumer<Page> result) {
        ListingType type = switch (filter.kind()) {
            case ANY -> null;
            case AUCTION -> ListingType.AUCTION;
            case BUY_NOW -> ListingType.BIN;
        };
        ListingQuery query = SearchRequest.parse(filter.search(), menus.searchTerms())
                .query(filter.category(), filter.rarity(), type, SortOrder.valueOf(sort.name()));
        menus.service().loadBrowsePage(query, Math.max(0, page), Math.max(1, perPage), -1,
                found -> result.accept(new Page(List.copyOf(found.rows()), found.total())));
    }

    @Override
    public void bids(UUID auction, int limit, Consumer<List<Bid>> result) {
        menus.service().loadRecentBids(List.of(auction), Math.clamp(limit, 1, 100), found -> result.accept(
                found.getOrDefault(auction, List.of()).stream()
                        .map(b -> new Bid(b.bidderId(), b.bidderName(), b.amount(), b.placedAt())).toList()));
    }

    @Override
    public void prices(ItemStack item, String currency, Consumer<Prices> result) {
        menus.service().loadPrices(menus.service().priceKey(item).key(), currency,
                found -> {
                    ItemPrices prices = found == null ? ItemPrices.NONE : found;
                    result.accept(new Prices(prices.lowest(), prices.lastSold(), prices.lastSoldAt()));
                });
    }

    @Override
    public void listing(UUID id, Consumer<Optional<AuctionListing>> result) {
        menus.service().loadListing(id, found -> result.accept(
                found.filter(l -> l.status() == ListingStatus.ACTIVE).map(l -> l)));
    }

    @Override
    public void sellerListings(UUID seller, Consumer<List<AuctionListing>> result) {
        menus.service().loadSellerListings(seller, found -> result.accept(List.copyOf(found)));
    }

    @Override
    public void ownListings(Player seller, Consumer<List<AuctionListing>> result) {
        menus.service().loadOwnListings(seller.getUniqueId(), found -> result.accept(List.copyOf(found)));
    }

    @Override
    public void bidListings(UUID bidder, Consumer<List<AuctionListing>> result) {
        menus.service().loadBidListings(bidder, found -> result.accept(List.copyOf(found)));
    }

    @Override
    public void claims(UUID owner, Consumer<List<AuctionClaim>> result) {
        menus.service().loadCollection(owner, found -> result.accept(List.copyOf(found)));
    }

    @Override
    public void earnings(UUID seller, Consumer<Map<String, Double>> result) {
        if (!manualEarnings()) {
            result.accept(Map.of());
            return;
        }
        menus.service().loadEarnings(seller, result);
    }

    @Override
    public void counts(UUID player, Consumer<Counts> result) {
        menus.service().loadHubCounts(player,
                counts -> result.accept(new Counts(counts.bids(), counts.winning(), counts.selling())));
    }

    @Override
    public void buy(Player buyer, AuctionListing shown, Runnable done) {
        if (unreadable(buyer, own(shown), done)) return;
        menus.service().purchase(buyer, own(shown), done);
    }

    @Override
    public double bidCharge(Player bidder, AuctionListing shown, double amount) {
        return menus.service().bidCharge(own(shown), bidder.getUniqueId(), amount);
    }

    @Override
    public void bid(Player bidder, AuctionListing shown, double amount, Runnable done) {
        if (unreadable(bidder, own(shown), done)) return;
        menus.service().placeBid(bidder, own(shown), amount, done);
    }

    // The chest menus never offer these; another plugin's menu might. The buyer would pay for an item
    // they can't claim.
    private boolean unreadable(Player player, Listing listing, Runnable done) {
        if (menus.readable(listing)) return false;
        menus.messages().send(player, "exchange.unreadable");
        done.run();
        return true;
    }

    @Override
    public void cancel(Player seller, AuctionListing shown, Runnable done) {
        menus.service().cancelListing(seller, own(shown), done);
    }

    @Override
    public void claim(Player player, UUID claim, Runnable done) {
        menus.service().claimById(player, claim, done);
    }

    @Override
    public void claimEarnings(Player player, Runnable done) {
        menus.service().claimEarnings(player, done);
    }

    @Override
    public void sell(Player seller, int slot, ItemStack expected, double price, boolean auction, int hours,
                     String currency, Consumer<Boolean> done) {
        // The chest menus only ever pass a real slot holding the item, and a configured duration.
        if (expected == null || expected.isEmpty() || slot < 0 || slot >= seller.getInventory().getSize()
                || !durations().contains(hours)) {
            menus.messages().send(seller, "exchange.invalid-listing");
            done.accept(false);
            return;
        }
        menus.sell(seller, slot, expected, price, auction ? ListingType.AUCTION : ListingType.BIN, hours,
                currency, done);
    }

    // Only RoyalAuctions makes listings; the stored listing is checked again by every action.
    private static Listing own(AuctionListing listing) {
        if (listing instanceof Listing own) return own;
        throw new IllegalArgumentException("Not a listing read from AuctionHouse: " + listing.getClass().getName());
    }
}
