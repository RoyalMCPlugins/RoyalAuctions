package com.mystipixel.royalauctions.gui;

import com.mystipixel.royalauctions.api.AuctionCurrency;
import com.mystipixel.royalauctions.api.AuctionMenus;
import com.mystipixel.royalauctions.api.AuctionPreActionEvent.Action;
import com.mystipixel.royalauctions.data.CollectionItem;
import com.mystipixel.royalauctions.category.CategoryManager;
import com.mystipixel.royalauctions.config.PluginConfig;
import com.mystipixel.royalauctions.currency.Amounts;
import com.mystipixel.royalauctions.currency.Currencies;
import com.mystipixel.royalauctions.data.ItemPrices;
import com.mystipixel.royalauctions.data.AuctionTransactions;
import com.mystipixel.royalauctions.data.Listing;
import com.mystipixel.royalauctions.data.ListingStatus;
import com.mystipixel.royalauctions.data.ListingType;
import com.mystipixel.royalauctions.data.PlacedBid;
import com.mystipixel.royalauctions.data.SortOrder;
import com.mystipixel.royalauctions.data.TaxTerms;
import com.mystipixel.royalauctions.gui.menu.MenuManager;
import com.mystipixel.royalauctions.gui.menu.MenuTemplate;
import com.mystipixel.royalauctions.hooks.VaultHook;
import com.mystipixel.royalauctions.message.MessageManager;
import com.mystipixel.royalauctions.search.SearchTerms;
import com.mystipixel.royalauctions.service.AuctionService;
import com.mystipixel.royalauctions.util.Players;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** Opens every menu and runs the text input flows (search / price / bid). */
public final class GuiManager {

    private final JavaPlugin plugin;
    private final AuctionService service;
    private final PluginConfig config;
    private final CategoryManager categories;
    private final com.mystipixel.royalauctions.tier.TierManager tiers;
    private final MessageManager messages;
    private final VaultHook vault;
    private final Currencies currencies;
    private final MenuManager menus;
    private final TextInput textInput;
    private final SearchTerms searchTerms = new SearchTerms();

    private final Map<UUID, CreateSession> createSessions = new ConcurrentHashMap<>();
    // Sellers with a /ah sell <price> in flight: each attempt journals a capture before the slot check.
    private final Set<UUID> quickSales = ConcurrentHashMap.newKeySet();
    // Per-player navigation counter: an async-loaded menu only opens if no newer request came in,
    // so a slow load cannot pop up over the create screen or a confirmation.
    private final Map<UUID, Integer> navigation = new ConcurrentHashMap<>();

    public GuiManager(JavaPlugin plugin, AuctionService service, PluginConfig config, CategoryManager categories,
                      com.mystipixel.royalauctions.tier.TierManager tiers, MessageManager messages,
                      VaultHook vault, Currencies currencies, MenuManager menus, TextInput textInput) {
        this.plugin = plugin;
        this.service = service;
        this.config = config;
        this.categories = categories;
        this.tiers = tiers;
        this.messages = messages;
        this.vault = vault;
        this.currencies = currencies;
        this.menus = menus;
        this.textInput = textInput;
    }

    public void openHub(Player player) {
        if (!service.ready(player) || drawnElsewhere(other -> other.hub(player))) return;
        int ticket = ticket(player);
        service.loadHubCounts(player.getUniqueId(), counts -> {
            if (!current(player, ticket)) return;
            HubGui gui = new HubGui(this, player, counts.bids(), counts.winning(), counts.selling(), service.activeCache());
            player.openInventory(gui.getInventory());
            playOpen(player, "hub");
        });
    }

    public void openBids(Player player) {
        openBids(player, 0);
    }

    public void openBids(Player player, int page) {
        if (!service.ready(player) || drawnElsewhere(other -> other.bids(player))) return;
        int ticket = ticket(player);
        service.loadBidListings(player.getUniqueId(), listings -> {
            if (!current(player, ticket)) return;
            BidsGui gui = new BidsGui(this, player, listings);
            gui.populate(page);
            player.openInventory(gui.getInventory());
            playOpen(player, "bids");
            if (page == 0) service.tellOtherAuctions(player, true, listings.size());
        });
    }

    /** For a name this server doesn't know: the seller may only have been on another server of the network. */
    public void openSeller(Player player, String name) {
        if (!service.ready(player)) return;
        int ticket = ticket(player);
        service.findSeller(name, seller -> {
            if (!current(player, ticket)) return;
            if (seller == null) messages.send(player, "general.no-such-seller", "player", name);
            else openSeller(player, seller.id(), seller.name());
        });
    }

    public void openSeller(Player player, UUID sellerId, String sellerName) {
        if (!service.ready(player) || drawnElsewhere(other -> other.seller(player, sellerId, sellerName))) return;
        int ticket = ticket(player);
        service.loadSellerListings(sellerId, listings -> {
            if (!current(player, ticket)) return;
            SellerGui gui = new SellerGui(this, player, sellerName, listings);
            gui.populate(0);
            player.openInventory(gui.getInventory());
            playOpen(player, "seller");
        });
    }

    public void openBrowse(Player player) {
        openBrowse(player, null, null, config.defaultSort(), 0);
    }

    public void openBrowse(Player player, String category, String search, SortOrder sort, int page) {
        if (!service.ready(player) || drawnElsewhere(other -> other.browse(player, category, search))) return;
        // Open first, then fill: the page arrives async and the menu checks it is still open first.
        ticket(player);
        BrowseGui gui = new BrowseGui(this, player, category, search, sort);
        player.openInventory(gui.getInventory());
        playOpen(player, "browse");
        gui.populate(page);
    }

    public void openConfirm(Player player, Listing listing, String category, String search, SortOrder sort, int page) {
        ticket(player);
        if (!config.confirmPurchase()) {
            service.purchase(player, listing, () -> openBrowse(player, category, search, sort, page));
            return;
        }
        ConfirmPurchaseGui gui = new ConfirmPurchaseGui(this, listing, category, search, sort, page);
        player.openInventory(gui.getInventory());
        playOpen(player, "confirm-purchase");
    }

    /** Gates a bid (which takes the money at once) behind a confirmation, unless confirmations.bid is off. */
    public void confirmBid(Player player, Listing listing, double amount,
                           String category, String search, SortOrder sort, int page) {
        ticket(player);
        if (!config.confirmBid()) {
            service.placeBid(player, listing, amount, () -> openBrowse(player, category, search, sort, page));
            return;
        }
        ConfirmBidGui gui = new ConfirmBidGui(this, player, listing, amount, category, search, sort, page);
        player.openInventory(gui.getInventory());
        playOpen(player, "confirm-bid");
    }

    public void confirmCancel(Player player, Listing listing, int page) {
        ticket(player);
        if (!config.confirmCancel()) {
            service.cancelListing(player, listing, () -> openListings(player, page));
            return;
        }
        ConfirmCancelGui gui = new ConfirmCancelGui(this, player, listing, page);
        player.openInventory(gui.getInventory());
        playOpen(player, "confirm-cancel");
    }

    public void openBid(Player player, Listing listing, String category, String search, SortOrder sort, int page) {
        ticket(player);
        BidGui gui = new BidGui(this, player, listing, category, search, sort, page);
        player.openInventory(gui.getInventory());
        playOpen(player, "bid");
    }

    /** Whether what belongs to {@code profile} goes to another profile than the one the player is on. */
    /** Whether another profile of the player's leads, which would be refunded; a deleted one isn't. */
    boolean otherProfileLeads(Player player, Listing listing) {
        return player.getUniqueId().equals(listing.topBidderId()) && !AuctionTransactions.GONE.equals(listing.bidderProfile())
                && onOtherProfile(player, listing.bidderProfile());
    }

    public boolean onOtherProfile(Player player, UUID profile) {
        return !service.isOn(player.getUniqueId(), profile);
    }

    public void openCollection(Player player) {
        openCollection(player, 0);
        if (service.isKnown(player.getUniqueId())) service.tellElsewhere(player);
    }

    // Re-reads the listing so the bid screen offers the current minimum bid, not the one captured earlier.
    public void reopenBid(Player player, Listing shown, String category, String search, SortOrder sort, int page) {
        int ticket = ticket(player);
        service.loadListing(shown.id(), fresh -> {
            if (!current(player, ticket)) return;
            if (fresh.isPresent() && fresh.get().status() == ListingStatus.ACTIVE) {
                openBid(player, fresh.get(), category, search, sort, page);
            } else {
                openBrowse(player, category, search, sort, page);
            }
        });
    }

    public void openCollection(Player player, int page) {
        if (!service.ready(player) || drawnElsewhere(other -> other.collection(player))) return;
        int ticket = ticket(player);
        service.loadCollection(player.getUniqueId(), items -> {
            if (!current(player, ticket)) return;
            if (!config.manualEarnings()) {
                showCollection(player, items, Map.of(), page);
                return;
            }
            service.loadEarnings(player.getUniqueId(), earnings -> {
                if (current(player, ticket)) showCollection(player, items, earnings, page);
            });
        });
    }

    private void showCollection(Player player, List<CollectionItem> items, Map<String, Double> earnings, int page) {
        CollectionGui gui = new CollectionGui(this, player, items, earnings);
        gui.populate(page);
        player.openInventory(gui.getInventory());
        playOpen(player, "collection");
    }

    public void openListings(Player player) {
        openListings(player, 0);
    }

    public void openListings(Player player, int page) {
        if (!service.ready(player) || drawnElsewhere(other -> other.listings(player))) return;
        int ticket = ticket(player);
        service.loadOwnListings(player.getUniqueId(), listings -> {
            if (!current(player, ticket)) return;
            ListingsGui gui = new ListingsGui(this, player, listings);
            gui.populate(page);
            player.openInventory(gui.getInventory());
            if (page == 0) service.tellOtherAuctions(player, false, listings.size());
        });
    }

    public CreateSession session(UUID uuid) {
        return createSessions.get(uuid);
    }

    public void openCreate(Player player) {
        if (!player.hasPermission("royalauctions.sell")) {
            endCreateSession(player, true);
            messages.send(player, "general.no-permission");
            return;
        }
        List<String> offered = currencies.offered();
        if (offered.isEmpty()) {
            endCreateSession(player, true);
            messages.send(player, "create.no-currency");
            return;
        }
        // Only on a fresh start: the create flow's own returns keep the chest menu it began in.
        if (!createSessions.containsKey(player.getUniqueId()) && drawnElsewhere(other -> other.sell(player))) return;
        ticket(player);
        CreateSession session = createSessions.computeIfAbsent(player.getUniqueId(),
                k -> new CreateSession(config.defaultDurationHours(), config.defaultType(), offered.getFirst()));
        if (!offered.contains(session.currency())) {
            selectCurrency(session, offered.getFirst());
        }
        CreateAuctionGui gui = new CreateAuctionGui(this, player);
        player.openInventory(gui.getInventory());
    }

    /** Moves the create session to the next currency the player may list in. */
    public void toggleCurrency(Player player) {
        CreateSession s = createSessions.get(player.getUniqueId());
        List<String> offered = currencies.offered();
        if (s == null || offered.isEmpty()) {
            return;
        }
        selectCurrency(s, offered.get((offered.indexOf(s.currency()) + 1) % offered.size()));
    }

    // A price typed for another currency only stays if it can be paid in this one.
    private void selectCurrency(CreateSession s, String currency) {
        s.currency(currency);
        if (s.hasPrice() && !Amounts.fits(s.price(), currencies.scale(currency).orElse(0))) {
            s.price(0);
        }
    }

    public void openDuration(Player player) {
        ticket(player);
        DurationGui gui = new DurationGui(this, player);
        player.openInventory(gui.getInventory());
        playOpen(player, "duration");
    }

    public void setDuration(Player player, int hours) {
        CreateSession s = createSessions.get(player.getUniqueId());
        if (s != null) {
            s.durationHours(hours);
        }
        openCreate(player);
    }

    public void openConfirmAuction(Player player) {
        CreateSession s = createSessions.get(player.getUniqueId());
        if (s == null || !s.isReady()) {
            openCreate(player);
            return;
        }
        ticket(player);
        ConfirmAuctionGui gui = new ConfirmAuctionGui(this, player);
        player.openInventory(gui.getInventory());
        playOpen(player, "confirm-auction");
    }

    public void confirmCreate(Player player) {
        UUID uuid = player.getUniqueId();
        CreateSession s = createSessions.get(uuid);
        if (s == null || !s.isReady()) {
            openCreate(player);
            return;
        }
        // asked again: the profile may have changed since the item went in
        if (!service.allowed(player, Action.SELL)) {
            openCreate(player);
            return;
        }
        ItemStack item = s.item();
        double price = s.price();
        ListingType type = s.type();
        long durationMillis = config.durationMillisFor(s.durationHours());
        s.busy(true);
        service.createListing(player, s.collectionId(), item, price, type, durationMillis, s.currency(),
                s.feeMultiplier(), s.tax(), listed -> {
            s.busy(false);
            if (createSessions.get(uuid) != s) return;
            if (listed) {
                createSessions.remove(uuid);
                if (Players.isCurrent(player)) openListings(player);
            } else if (Players.isCurrent(player)) openCreate(player);
        });
    }

    /**
     * {@code /ah sell <price>}: lists the held stack at a fixed price in money, without the menus. Like the
     * create menu, the item goes into collection custody first and comes back if the listing is refused.
     */
    public void quickSell(Player player, String rawPrice) {
        if (!player.hasPermission("royalauctions.sell")) {
            messages.send(player, "general.no-permission");
            return;
        }
        Double price = parsePositive(rawPrice);
        if (price == null) {
            messages.send(player, "sell.usage");
            return;
        }
        String currency = AuctionCurrency.MONEY;
        if (!currencies.offers(currency)) {
            messages.send(player, "exchange.currency-unavailable");
            return;
        }
        int scale = currencies.scale(currency).orElse(0);
        if (!Amounts.fits(price, scale)) {
            service.tooPrecise(player, scale);
            return;
        }
        int slot = player.getInventory().getHeldItemSlot();
        ItemStack held = player.getInventory().getItem(slot);
        if (held == null || held.isEmpty()) {
            messages.send(player, "sell.hand-empty");
            return;
        }
        sell(player, slot, held.clone(), price, ListingType.BIN, config.defaultDurationHours(), currency, listed -> { });
    }

    /**
     * Lists the stack in {@code slot}, still equal to {@code item}, without the create menu. Like the
     * create menu, the item goes into collection custody first and comes back if the listing is refused.
     * {@code done} gets whether it was listed; false at once while the seller has another sale in flight.
     */
    public void sell(Player player, int slot, ItemStack item, double price, ListingType type, int hours,
                     String currency, java.util.function.Consumer<Boolean> done) {
        if (config.isUntradeable(item)) {
            messages.send(player, "sell.untradeable");
            done.accept(false);
            return;
        }
        if (service.isBanned(item)) {
            messages.send(player, "sell.blacklisted");
            done.accept(false);
            return;
        }
        if (!service.allowed(player, Action.SELL)) { done.accept(false); return; }
        UUID seller = player.getUniqueId();
        // Each attempt journals a capture before the slot check.
        if (!quickSales.add(seller)) { done.accept(false); return; }
        long duration = config.durationMillisFor(hours);
        // read now, on the main thread; the listing is made after the item is in custody
        double feeMultiplier = service.feeMultiplier(player);
        TaxTerms tax = service.taxTerms(player, currency);
        try {
            service.capture(player, slot, item, collection -> {
                if (collection == null) { quickSales.remove(seller); done.accept(false); return; }
                try {
                    service.createListing(player, collection, item, price, type, duration, currency, feeMultiplier, tax, listed -> {
                        quickSales.remove(seller);
                        if (listed) done.accept(true);
                        else service.deliver(player, collection, () -> done.accept(false));
                    });
                } catch (RuntimeException e) {
                    quickSales.remove(seller);
                    throw e;
                }
            });
        } catch (RuntimeException e) {
            quickSales.remove(seller);
            throw e;
        }
    }

    /**
     * Whether another plugin's menus (AuctionMenus) took this one. If that plugin throws, the chest menu
     * opens as if none were registered.
     */
    private boolean drawnElsewhere(java.util.function.Predicate<AuctionMenus> open) {
        AuctionMenus other = Bukkit.getServicesManager().load(AuctionMenus.class);
        if (other == null) return false;
        try {
            return open.test(other);
        } catch (RuntimeException | LinkageError e) {
            if (plugin != null) plugin.getLogger().log(java.util.logging.Level.WARNING,
                    "The plugin drawing the auction menus failed; opening the chest menu instead.", e);
            return false;
        }
    }

    public void cancelCreate(Player player) {
        endCreateSession(player, true);
        openBrowse(player);
    }

    // Create items are already journalled in collection; shutdown never copies them again.
    public void clearCreateSessions() { createSessions.clear(); }

    public void closeMenus() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player.getOpenInventory().getTopInventory().getHolder() instanceof AuctionGui) {
                player.closeInventory();
            }
        }
    }

    public void captureCreateItem(Player player, int slot, ItemStack expected) {
        CreateSession s = createSessions.get(player.getUniqueId());
        if (s == null || s.busy() || s.hasItem()) return;
        if (config.isUntradeable(expected)) { messages.send(player, "sell.untradeable"); return; }
        if (service.isBanned(expected)) { messages.send(player, "sell.blacklisted"); return; }
        if (!service.allowed(player, Action.SELL)) return;
        s.busy(true);
        service.capture(player, slot, expected, id -> {
            s.busy(false);
            if (createSessions.get(player.getUniqueId()) != s) return; // Stored in collection on close/quit.
            if (id != null) { s.collectionId(id); s.item(expected); }
            if (Players.isCurrent(player)) openCreate(player);
        });
    }
    /**
     * A create-screen deposit click another plugin already cancelled: nothing is taken, but an
     * untradeable item gets the same message a normal click on it would.
     */
    public void explainRefusedCreateItem(Player player, ItemStack clicked) {
        CreateSession s = createSessions.get(player.getUniqueId());
        if (s == null || s.busy() || s.hasItem()) return;
        if (clicked == null || clicked.isEmpty()) return;
        if (config.isUntradeable(clicked)) messages.send(player, "sell.untradeable");
        else if (service.isBanned(clicked)) messages.send(player, "sell.blacklisted");
    }

    public void removeCreateItem(Player player) {
        CreateSession s = createSessions.get(player.getUniqueId());
        if (s == null || s.busy() || s.collectionId() == null) return;
        UUID id = s.collectionId();
        s.collectionId(null); s.item(null);
        service.deliver(player, id, () -> { if (Players.isCurrent(player)) openCreate(player); });
    }
    /**
     * The player is changing profile: a prompt waiting for text, such as a bid, is called off, and the item in the create screen stays in the collection, because the menu
     * closing would hand it to the profile they are going to.
     */
    public void leaveProfile(Player player) {
        ticket(player);
        textInput.cancel(player);
        CreateSession s = createSessions.remove(player.getUniqueId());
        if (s != null && s.collectionId() != null) messages.send(player, "collection.waiting");
    }
    public void endCreateSession(Player player, boolean refund) {
        CreateSession s = createSessions.remove(player.getUniqueId());
        // a dead player's item stays in /ah collect: their inventory was already dropped
        if (s != null && refund && s.collectionId() != null && !s.busy() && player.isOnline() && !player.isDead()) {
            service.deliver(player, s.collectionId(), () -> {});
        }
    }

    public void beginSearch(Player player, String category, SortOrder sort) {
        ticket(player);
        textInput.request(player, List.of(t("sign.search-1"), t("sign.search-2")), input -> {
            if (input == null) {
                if (canReopen(player)) openBrowse(player, category, null, sort, 0);
            } else {
                openBrowse(player, category, input.isBlank() ? null : input, sort, 0);
            }
        });
    }

    public void beginPriceInput(Player player) {
        CreateSession s = createSessions.get(player.getUniqueId());
        if (s == null) {
            return;
        }
        // Stops the create screen's close from returning the item while the dialog is up. The prompt
        // always answers, null included, which clears this again.
        ticket(player);
        s.awaitingPrice(true);
        textInput.request(player, List.of(t("sign.price-1"), t("sign.price-2")), input -> {
            s.awaitingPrice(false);
            if (input == null) {
                // The item stays in the collection and in the session, so /ah sell picks it up again.
                if (canReopen(player)) openCreate(player);
                return;
            }
            if (!input.isBlank() && !input.equalsIgnoreCase("cancel")) {
                Double price = parsePositive(input);
                int scale = currencies.scale(s.currency()).orElse(0);
                if (price == null) {
                    messages.send(player, "general.invalid-number");
                } else if (!Amounts.fits(price, scale)) {
                    service.tooPrecise(player, scale);
                } else {
                    s.price(price);
                    messages.send(player, "create.price-set", "price", format(s.currency(), price));
                }
            }
            openCreate(player);
        });
    }

    public void beginBidInput(Player player, Listing listing, String category, String search, SortOrder sort, int page) {
        ticket(player);
        textInput.request(player, List.of(t("sign.bid-1"), t("sign.bid-2")), input -> {
            if (input == null) {
                if (canReopen(player)) openBrowse(player, category, search, sort, page);
                return;
            }
            if (input.isBlank() || input.equalsIgnoreCase("cancel")) {
                openBrowse(player, category, search, sort, page);
                return;
            }
            Double amount = parsePositive(input);
            int scale = currencies.scale(listing.currency()).orElse(0);
            if (amount == null) {
                messages.send(player, "general.invalid-number");
                openBrowse(player, category, search, sort, page);
            } else if (!Amounts.fits(amount, scale)) {
                service.tooPrecise(player, scale);
                openBrowse(player, category, search, sort, page);
            } else {
                // A typed amount is easy to fat-finger, so it gets the same confirmation.
                if (!config.confirmBid()) {
                    // no screen would show what it costs now, so it is held to what they saw
                    confirmBid(player, listing, amount, category, search, sort, page);
                    return;
                }
                // Someone may have bid while they typed, which changes what theirs costs.
                int ticket = ticket(player);
                service.loadListing(listing.id(), fresh -> {
                    if (!current(player, ticket)) return;
                    confirmBid(player, fresh.orElse(listing), amount, category, search, sort, page);
                });
            }
        });
    }

    // After a null answer: the player may have quit, died, opened another menu or started a newer
    // prompt, and none of those should be covered by our menu.
    private boolean canReopen(Player player) {
        if (!Players.isCurrent(player) || player.isDead() || textInput.isWaiting(player)) {
            return false;
        }
        InventoryType top = player.getOpenInventory().getTopInventory().getType();
        return top == InventoryType.CRAFTING || top == InventoryType.CREATIVE;
    }

    public void handleQuit(Player player) {
        // Persisted collection and pending operations survive the session. No offline inventory edits.
        createSessions.remove(player.getUniqueId());
        navigation.remove(player.getUniqueId());
    }

    private int ticket(Player player) {
        return navigation.merge(player.getUniqueId(), 1, Integer::sum);
    }

    private boolean current(Player player, int ticket) {
        return Players.isCurrent(player) && navigation.getOrDefault(player.getUniqueId(), 0) == ticket;
    }

    static Double parsePositive(String input) {
        return Amounts.parse(input);
    }

    public AuctionService service() {
        return service;
    }

    public PluginConfig config() {
        return config;
    }

    public CategoryManager categories() {
        return categories;
    }

    public com.mystipixel.royalauctions.tier.TierManager tiers() {
        return tiers;
    }

    public MessageManager messages() {
        return messages;
    }

    public VaultHook vault() {
        return vault;
    }

    public Currencies currencies() {
        return currencies;
    }

    /** An amount in the currency's own format. */
    public String format(String currency, double amount) {
        return currencies.format(currency, amount);
    }

    /** Several per-currency totals as one line. */
    public String formatTotals(Map<String, Double> totals) {
        return service.formatTotals(totals);
    }

    /** Translated item names and enchantment names that searches also match. */
    public SearchTerms searchTerms() {
        return searchTerms;
    }

    // stored items that failed to read, logged once each per run
    private final java.util.Set<UUID> unreadableLogged = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** The stored item, or null when it no longer reads (corrupt row, data from a newer server). */
    private ItemStack read(UUID id, java.util.function.Supplier<ItemStack> item) {
        try {
            return item.get();
        } catch (RuntimeException | LinkageError e) {
            if (unreadableLogged.add(id)) plugin.getLogger().warning("Stored auction item " + id
                    + " no longer reads (" + e.getClass().getSimpleName() + "); it is shown as a barrier");
            return null;
        }
    }

    /** Whether the listing's item reads; a listing that doesn't is shown but can't be bought or bid on. */
    public boolean readable(Listing listing) {
        return read(listing.id(), listing::item) != null;
    }

    /** Whether the collection item reads. */
    public boolean readable(CollectionItem item) {
        return read(item.id(), item::item) != null;
    }

    /** The listing's item for a menu, or a barrier named after it when it no longer reads. */
    public ItemStack listingItem(Listing listing) {
        ItemStack item = read(listing.id(), listing::item);
        return item != null ? item : GuiUtil.button(Material.BARRIER,
                t("unreadable.name", "item", listing.displayName()), List.of(t("unreadable.lore")));
    }

    /** The collection item for a menu, or a barrier when it no longer reads. */
    public ItemStack collectionItem(CollectionItem ci) {
        ItemStack item = read(ci.id(), ci::item);
        return item != null ? item : GuiUtil.button(Material.BARRIER,
                t("unreadable.name", "item", t("unreadable.unknown")), List.of(t("unreadable.lore")));
    }

    /** Menu text from {@code messages.yml} ({@code gui.<key>}), placeholders filled in. */
    public String t(String key, String... kv) {
        return messages.text("gui." + key, kv);
    }

    /** The time left on a listing, or that it ended. */
    public String endsIn(Listing listing) {
        return timeLeft(listing.status() == ListingStatus.ACTIVE ? listing.expiresAt() - System.currentTimeMillis() : 0);
    }

    /** Lore lines for an auction's last bids, newest first; none without bids. */
    public List<String> historyLines(List<PlacedBid> bids, String currency) {
        if (bids == null || bids.isEmpty()) {
            return List.of();
        }
        long now = System.currentTimeMillis();
        List<String> lines = new ArrayList<>();
        lines.add(t("bid-history"));
        for (PlacedBid bid : bids) {
            lines.add(t("bid-history-line", "bidder", bid.bidderName(), "price", format(currency, bid.amount()),
                    "time", timeLeft(Math.max(1000, now - bid.placedAt()))));
        }
        return lines;
    }

    /** Lore lines for what {@code quantity} of an item goes for; none until {@code prices} were read. */
    public List<String> priceLines(ItemPrices prices, int quantity, String currency) {
        if (prices == null) {
            return List.of();
        }
        String sold = prices.lastSold().isEmpty() ? t("last-sold-none") : t("last-sold",
                "price", priceFor(prices.lastSold().getAsDouble(), quantity, currency),
                "time", timeLeft(Math.max(1000, System.currentTimeMillis() - prices.lastSoldAt())));
        return List.of(prices.lowest().isEmpty() ? t("lowest-price-none")
                : t("lowest-price", "price", priceFor(prices.lowest().getAsDouble(), quantity, currency)), sold);
    }

    // Other stacks may be larger or smaller, so their price per item is worked out for this stack.
    private String priceFor(double each, int quantity, String currency) {
        double total = java.math.BigDecimal.valueOf(each * Math.max(1, quantity))
                .setScale(6, java.math.RoundingMode.HALF_UP).doubleValue();
        String price = format(currency, total);
        return quantity > 1 ? t("price-for", "price", price, "amount", String.valueOf(quantity)) : price;
    }

    /** What the item goes for, for {@link #priceLines}. Not called back when price hints are off or nothing compares. */
    public void loadPrices(ItemStack item, String currency, Consumer<ItemPrices> callback) {
        if (config.priceHints()) loadPrices(service.priceKey(item).key(), currency, callback);
    }

    public void loadPrices(String priceKey, String currency, Consumer<ItemPrices> callback) {
        if (config.priceHints() && priceKey != null && !priceKey.isEmpty()) service.loadPrices(priceKey, currency, callback);
    }

    /** The last bids of these auctions; not called back when {@code bidding.history-lines} is 0. */
    public void loadHistory(Collection<UUID> auctions, Consumer<Map<UUID, List<PlacedBid>>> callback) {
        if (config.bidHistoryLines() > 0 && !auctions.isEmpty()) service.loadRecentBids(auctions, config.bidHistoryLines(), callback);
    }

    private boolean refreshing;
    private long lastRefreshError;

    /** Brings every open menu up to date: times at once, bids with one read for all of them. Main thread. */
    public void refreshMenus() {
        Set<UUID> watched = new HashSet<>();
        for (AuctionGui gui : openMenus()) {
            safely(gui, () -> {
                gui.tick();
                watched.addAll(gui.watched());
            });
        }
        // a slow database skips a turn instead of queueing reads
        if (watched.isEmpty() || refreshing) return;
        refreshing = true;
        service.loadBidStates(watched, states -> {
            refreshing = false;
            if (states.isEmpty()) return;
            for (AuctionGui gui : openMenus()) safely(gui, () -> gui.update(states));
        });
    }

    // One menu that can't be drawn (a currency plugin failing to format) must not stop the others.
    private void safely(AuctionGui gui, Runnable refresh) {
        try {
            refresh.run();
        } catch (RuntimeException | LinkageError e) {
            long now = System.currentTimeMillis();
            if (now - lastRefreshError > 60_000) {
                lastRefreshError = now;
                plugin.getLogger().log(java.util.logging.Level.WARNING, "Could not refresh an open " + gui.getClass().getSimpleName(), e);
            }
        }
    }

    private static List<AuctionGui> openMenus() {
        List<AuctionGui> open = new ArrayList<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            // no snapshot: asking a chest for one every second would copy its contents
            if (player.getOpenInventory().getTopInventory().getHolder(false) instanceof AuctionGui gui) open.add(gui);
        }
        return open;
    }

    /** Remaining time, e.g. "1d 3h", "45m 2s", in the gui.time formats. */
    public String timeLeft(long millis) {
        if (millis <= 0) {
            return t("time.expired");
        }
        long seconds = millis / 1000;
        String days = String.valueOf(seconds / 86400);
        String hours = String.valueOf((seconds % 86400) / 3600);
        String minutes = String.valueOf((seconds % 3600) / 60);
        String secs = String.valueOf(seconds % 60);
        if (seconds >= 86400) {
            return t("time.days", "days", days, "hours", hours);
        }
        if (seconds >= 3600) {
            return t("time.hours", "hours", hours, "minutes", minutes);
        }
        if (seconds >= 60) {
            return t("time.minutes", "minutes", minutes, "seconds", secs);
        }
        return t("time.seconds", "seconds", secs);
    }

    private void playOpen(Player player, String menuId) {
        MenuTemplate template = menus.get(menuId);
        if (template != null) {
            template.playSound(player, "open");
        }
    }

    public MenuManager menus() {
        return menus;
    }
}
