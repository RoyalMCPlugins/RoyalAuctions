package com.mystipixel.royalauctions.service;

import com.mystipixel.royalauctions.api.AuctionBidEvent;
import com.mystipixel.royalauctions.api.AuctionCurrency;
import com.mystipixel.royalauctions.api.AuctionExpiredEvent;
import com.mystipixel.royalauctions.api.AuctionListedEvent;
import com.mystipixel.royalauctions.api.AuctionPreActionEvent;
import com.mystipixel.royalauctions.api.AuctionPreActionEvent.Action;
import com.mystipixel.royalauctions.api.AuctionSoldEvent;
import com.mystipixel.royalauctions.category.CategoryManager;
import com.mystipixel.royalauctions.config.PluginConfig;
import com.mystipixel.royalauctions.currency.Amounts;
import com.mystipixel.royalauctions.currency.Currencies;
import com.mystipixel.royalauctions.data.*;
import com.mystipixel.royalauctions.hooks.VaultHook;
import com.mystipixel.royalauctions.message.MessageManager;
import com.mystipixel.royalauctions.search.EnchantmentBackfill;
import com.mystipixel.royalauctions.search.PriceKeyBackfill;
import com.mystipixel.royalauctions.search.PriceKeys;
import com.mystipixel.royalauctions.search.EnchantmentIndex;
import com.mystipixel.royalauctions.util.Players;
import com.mystipixel.royalauctions.util.Text;
import com.mystipixel.royalcommon.storage.Lease;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.permissions.PermissionAttachmentInfo;
import org.bukkit.plugin.java.JavaPlugin;

import java.sql.SQLException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Level;

/** Auction changes use durable database reservations; inventory and currency effects start on main. */
public final class AuctionService {
    public static final String EXPIRY_JOB = "expiry";
    public static final String PRUNE_JOB = "prune";
    // listings settled per sweep; after long downtime the rest follow on the next sweeps
    static final int EXPIRY_BATCH = 200;
    private static final long EXPIRY_BUDGET_MILLIS = 20_000;
    private final JavaPlugin plugin;
    private final AuctionDatabase db;
    private final AuctionTransactions transactions;
    private final Currencies currencies;
    private final PluginConfig config;
    private final CategoryManager categories;
    private final com.mystipixel.royalauctions.tier.TierManager tiers;
    private final MessageManager messages;
    private final com.mystipixel.royalauctions.hooks.EconGuardHook econGuard;
    private final String worker = UUID.randomUUID().toString();
    private final ExternalEffectRunner effects;
    private final Workers workers;
    private final PendingPayments legacyPayments;
    private final AtomicBoolean recovering = new AtomicBoolean();
    // RoyalMayors' auction_fee multiplier for a player, 1.0 without it; read on the main thread only
    private volatile java.util.function.ToDoubleFunction<UUID> feeModifier = player -> 1.0;
    // RoyalMayors' auction_tax multiplier, likewise
    private volatile java.util.function.ToDoubleFunction<UUID> taxModifier = player -> 1.0;
    private volatile Profiles profiles = Profiles.NONE;
    // writes a player's inventory for good; completes once that is done, false when it could not be confirmed
    private volatile java.util.function.Function<Player, CompletableFuture<Boolean>> saver = player -> {
        player.saveData();
        return CompletableFuture.completedFuture(true);
    };
    // asks for a save of a player whose balance just changed, where balances are part of a saved profile
    private volatile Consumer<UUID> balanceSaver = player -> {};
    private static final long SAVE_WAIT_SECONDS = 30;
    private final Set<CompletableFuture<Boolean>> pendingSaves = java.util.concurrent.ConcurrentHashMap.newKeySet();
    // the save each player's inventory changes are waiting to share; main thread only
    private final Map<UUID, CompletableFuture<Boolean>> nextSave = new HashMap<>();
    // when each exchange a player has under way began; main thread only
    private final Map<UUID, Map<Object, Long>> unfinished = new HashMap<>();
    // an exchange that never reports back (a broken currency plugin) stops counting after this
    private static final long BUSY_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
    private final Set<UUID> collecting = new HashSet<>();
    private final BannedItems banned;
    private long lastRecoveryWarning;
    private volatile long lastRefreshError;
    private volatile boolean pricesIndexed; // until then an item may have sold without us knowing
    private volatile int activeCache;
    private Consumer<UUID> eventReady = id -> {};
    private volatile Lease lease;
    private final VaultHook vault;
    private java.util.function.ToIntFunction<Player> levels = player -> -1;

    public void eventNotifier(Consumer<UUID> notifier) { this.eventReady = notifier; }
    public void profiles(Profiles profiles) { this.profiles = profiles; }
    public void saver(java.util.function.Function<Player, CompletableFuture<Boolean>> saver) { this.saver = saver; }
    /** Where a player's level comes from; negative when there is none. */
    public void levels(java.util.function.ToIntFunction<Player> levels) { this.levels = levels; }
    public void balanceSaver(Consumer<UUID> saver) { this.balanceSaver = saver; }

    /** Whether an exchange of this player's is still under way. Main thread. */
    public boolean busy(UUID player) {
        long now = System.nanoTime();
        return unfinished.getOrDefault(player, Map.of()).values().stream().anyMatch(began -> now - began < BUSY_NANOS);
    }
    // The returned task marks the exchange finished; running it again does nothing. Main thread.
    private Runnable started(UUID player) {
        Object exchange = new Object();
        unfinished.computeIfAbsent(player, id -> new HashMap<>()).put(exchange, System.nanoTime());
        return () -> unfinished.computeIfPresent(player, (id, open) -> { open.remove(exchange); return open.isEmpty() ? null : open; });
    }

    /** Asks other plugins (RoyalSkyblock's gamemodes) whether the player may; whoever refuses tells them why. Main thread. */
    public boolean allowed(Player player, Action action) { return allowed(player, action, null, 0); }
    /** Whether it is known whose things the player uses now; tells them why not otherwise. Main thread. */
    public boolean ready(Player player) {
        String wait = profiles.wait(player.getUniqueId());
        if (wait != null) tell(player, wait);
        return wait == null;
    }
    private boolean allowed(Player player, Action action, Listing listing, double amount) {
        if (!ready(player)) return false;
        var event = new AuctionPreActionEvent(player, action, listing, amount);
        Bukkit.getPluginManager().callEvent(event);
        if (event.isCancelled()) return false;
        // RoyalSkyblock normally cancelled the event itself; this holds when it refused to gate it
        if (!profiles.blocked(player.getUniqueId(), action)) return true;
        tell(player, "exchange.profile-blocked");
        return false;
    }

    // Completes true once the inventory change just made is stored, so the journal never gets ahead of the
    // inventory: a crash in between leaves the exchange for /ah recovery instead of copying or losing the item.
    // A save that failed has the change taken back by undo (false when that isn't possible) and the exchange
    // declined; one that can't be taken back, or whose save never answers, is held too.
    private CompletableFuture<Boolean> saved(Player player, UUID profile, java.util.function.BooleanSupplier undo) {
        CompletableFuture<Boolean> outcome = new CompletableFuture<>();
        save(player).whenComplete((ok, failure) -> {
            if (failure != null) { outcome.completeExceptionally(failure); return; }
            if (Boolean.TRUE.equals(ok)) { outcome.complete(true); return; }
            sync(() -> {
                try {
                    // on another profile by now, this is another inventory
                    if (!Players.isCurrent(player) || player.isDead() || changed(player.getUniqueId(), profile) || !undo.getAsBoolean())
                        throw new IllegalStateException("The inventory of " + player.getName() + " could not be saved after an item moved");
                    plugin.getLogger().warning("The inventory of " + player.getName() + " could not be saved, so an auction item was moved back");
                    saver.apply(player);
                    outcome.complete(false);
                } catch (Throwable t) { outcome.completeExceptionally(t); }
            });
        });
        return workers.track(outcome);
    }
    // Changes made in the same go share one save, taken once they are all in: collecting everything would
    // otherwise write the player file once per item.
    private CompletableFuture<Boolean> save(Player player) {
        UUID id = player.getUniqueId();
        CompletableFuture<Boolean> waiting = nextSave.get(id);
        if (waiting != null) return waiting;
        CompletableFuture<Boolean> save = new CompletableFuture<Boolean>().orTimeout(SAVE_WAIT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
        nextSave.put(id, save);
        pendingSaves.add(save);
        save.whenComplete((ok, failure) -> pendingSaves.remove(save));
        sync(() -> {
            nextSave.remove(id, save);
            // they left in between, and leaving saved them
            if (!Players.isCurrent(player)) { save.complete(true); return; }
            try {
                saver.apply(player).whenComplete((ok, failure) -> {
                    if (failure != null) save.completeExceptionally(failure);
                    else save.complete(ok);
                });
            } catch (RuntimeException | LinkageError e) { save.completeExceptionally(e); }
        });
        return save;
    }
    // Not waited for: a bid is settled at once, and the balance is stored a moment later.
    private CompletableFuture<Boolean> moved(UUID player, CompletableFuture<Boolean> payment) {
        return workers.track(payment.whenComplete((ok, failure) -> {
            if (Boolean.TRUE.equals(ok)) sync(() -> balanceSaver.accept(player));
        }));
    }
    /**
     * Stops waiting for saves that would be confirmed on the main thread. Call from onDisable before the
     * workers stop: the server stops normally, so every inventory is saved after this.
     */
    public void finishSaves() { for (var save : List.copyOf(pendingSaves)) save.complete(true); }

    /** Servers sharing a database take turns at the expiry sweep and pruning through this lease. */
    public void lease(Lease lease) { this.lease = lease; }
    /** Takes or renews the job's lease; true when this server should run the job now. Database thread. */
    public boolean holdsLease(String job, Duration ttl) throws SQLException {
        Lease current = lease;
        return current == null || current.tryAcquireOrRenew(job, ttl);
    }
    /** Lets another server take over the jobs at once instead of after the lease runs out. Call from onDisable. */
    public void releaseLeases() {
        Lease current = lease;
        if (current == null) return;
        for (String job : List.of(EXPIRY_JOB, PRUNE_JOB)) {
            try { current.release(job); }
            catch (SQLException e) { plugin.getLogger().log(Level.WARNING, "Could not release lease " + job + "; it frees itself when it expires", e); }
        }
    }
    /** Retries file receipts created before the database journal. Main thread. */
    public void retryPayments() { legacyPayments.retryRejected(player -> profiles.payable(player, profiles.active(player))); }

    public AuctionService(JavaPlugin plugin, AuctionDatabase db, VaultHook vault, Currencies currencies, PluginConfig config,
                          CategoryManager categories, com.mystipixel.royalauctions.tier.TierManager tiers,
                          MessageManager messages, com.mystipixel.royalauctions.hooks.EconGuardHook econGuard,
                          Workers workers) {
        this.plugin = plugin; this.db = db; this.transactions = db.transactions(); this.vault = vault; this.currencies = currencies;
        this.config = config; this.categories = categories; this.tiers = tiers;
        this.messages = messages; this.econGuard = econGuard; this.workers = workers;
        transactions.announceHeldSales(config::manualEarnings);
        banned = new BannedItems(db, config, categories);
        // New exchanges use the database journal; old file receipts retain their original IDs.
        legacyPayments = new PendingPayments(new PaymentJournal(plugin.getDataFolder().toPath().resolve("payments")),
                vault, econGuard, plugin.getLogger());
        effects = new ExternalEffectRunner(transactions, workers::async, workers::sync, worker,
                e -> logError("processing an external effect; check /ah recovery", e), workers::closing);
        plugin.getLogger().info("Auction recovery worker: " + worker);
    }
    // Refused once shutdown begins; work already under way still completes.
    private void async(Runnable r) { if (!workers.closing()) workers.async(r); }
    private void sync(Runnable r) { workers.sync(r); }
    // The sold item's name in the player's language, or its stored name once the item no longer reads.
    private Component soldName(AuctionTransactions.PaymentContext context) {
        try {
            return ItemSerialization.deserialize(ItemSerialization.fromBase64(context.itemData())).effectiveName();
        } catch (RuntimeException | LinkageError e) {
            plugin.getLogger().warning("Unreadable sold item; the receipt uses its stored name (" + e.getClass().getSimpleName() + ")");
            return Component.text(context.itemName());
        }
    }
    // The listed item's name in the player's language, or its stored name once the item no longer reads.
    private Component listedName(Listing listing) {
        try {
            return listing.item().effectiveName();
        } catch (RuntimeException | LinkageError e) {
            plugin.getLogger().warning("Unreadable listed item; the message uses its stored name (" + e.getClass().getSimpleName() + ")");
            return Component.text(listing.displayName());
        }
    }
    /** A rate as a percentage for messages: 0.0125 becomes "1.25". */
    public static String percent(double rate) {
        return new java.math.BigDecimal(String.valueOf(rate * 100)).setScale(2, java.math.RoundingMode.HALF_UP)
                .stripTrailingZeros().toPlainString();
    }
    private void logError(String what, Throwable e) { plugin.getLogger().log(Level.SEVERE, "Error " + what, e); }
    private void tell(Player player, String key, String... values) { if (player.isOnline()) messages.send(player, key, values); }
    private void failure(Player player, Exception e) { failure(player, e, null); }
    // currency: formats the amounts a refusal quotes (the minimum bid)
    private void failure(Player player, Exception e, String currency) {
        if (e instanceof AuctionTransactions.Rejected r) tell(player, "exchange.rejected", "reason", reason(r, currency));
        else { logError("reserving an auction operation", e); tell(player, "exchange.unconfirmed"); }
    }
    private String reason(AuctionTransactions.Rejected r) { return reason(r, null); }
    private String reason(AuctionTransactions.Rejected r, String currency) {
        String[] values = r.values.clone();
        for (int i = 0; currency != null && i + 1 < values.length; i += 2)
            if (values[i].equals("minimum")) values[i + 1] = currencies.format(currency, Double.parseDouble(values[i + 1]));
        return messages.text("exchange.reasons." + r.key, values);
    }
    private void result(Player player, UUID operation, ExternalEffectRunner.Result result) {
        if (result == ExternalEffectRunner.Result.PENDING)
            tell(player, "exchange.pending", "operation", operation.toString());
        else if (result == ExternalEffectRunner.Result.DECLINED)
            tell(player, "exchange.declined");
    }
    // As result, but a payment that was declined because the player has too little says so. Other currencies than
    // money don't tell what a player has.
    private void paymentResult(Player player, UUID operation, ExternalEffectRunner.Result result, Action action, String currency,
                               double charge, Runnable tooLittle) {
        if (result == ExternalEffectRunner.Result.DECLINED && money(currency) && Players.isCurrent(player)
                && !profiles.blocked(player.getUniqueId(), action) && vault.balance(player) < charge) tooLittle.run();
        else result(player, operation, result);
    }
    // Looked up again when the effect starts: a currency that left meanwhile declines instead of moving anything.
    // So does a profile that may not do this, entered since the player asked.
    private CompletableFuture<Boolean> debit(Player player, Action action, UUID profile, String currency, double amount, UUID operation) {
        AuctionCurrency provider = currencies.get(currency);
        if (provider == null || !player.isOnline() || profiles.blocked(player.getUniqueId(), action)
                || changed(player.getUniqueId(), profile)) return REFUSED;
        if (amount == 0) return CompletableFuture.completedFuture(true);
        return moved(player.getUniqueId(), provider.withdraw(player.getUniqueId(), amount, operation));
    }
    // Whether the player is no longer on the profile they were on when they asked: the exchange is that one's.
    private boolean changed(UUID player, UUID profile) { return !Objects.equals(profiles.active(player), profile); }
    /** The profile the player is on, or null without profiles. */
    public UUID profile(UUID player) { return profiles.active(player); }
    /** Whether it is known whose things the player uses now. */
    public boolean isKnown(UUID player) { return profiles.wait(player) == null; }
    /** Whether what belongs to {@code profile} is the player's where they are now. */
    public boolean isOn(UUID player, UUID profile) { return profiles.reaches(player, profile); }
    private static boolean money(String currency) { return AuctionCurrency.MONEY.equals(currency); }
    /** Formats an amount in the currency. Main thread. */
    public String format(String currency, double amount) { return currencies.format(currency, amount); }
    /** Minimum raise over {@code currentBid}: the larger of the flat and the percentage increment, rounded up to the currency's scale. */
    public double bidIncrement(String currency, double currentBid) {
        return Amounts.share(currentBid, config.bidIncrementPercent(), config.bidMinIncrement(), currencies.scale(currency));
    }
    /** The lowest bid the listing accepts now, rounded up to the currency's scale (older listings may have finer amounts). */
    public double minimumBid(Listing listing) {
        double minimum = listing.nextMinBid(bidIncrement(listing.currency(), listing.currentBid()));
        OptionalInt scale = currencies.scale(listing.currency());
        return scale.isPresent() ? Amounts.roundUp(minimum, scale.getAsInt()) : minimum;
    }
    private boolean unavailable(Player player, String currency) {
        if (currencies.get(currency) != null) return false;
        tell(player, "exchange.currency-unavailable");
        return true;
    }
    // A typed bid must also be payable in the currency's smallest unit.
    private boolean unpayable(Player player, String currency, double amount) {
        if (unavailable(player, currency)) return true;
        int scale = currencies.scale(currency).orElseThrow();
        if (Amounts.fits(amount, scale)) return false;
        tooPrecise(player, scale);
        return true;
    }
    /** Tells the player the amount has more decimals than the currency allows. */
    public void tooPrecise(Player player, int scale) {
        if (scale == 0) tell(player, "general.whole-number");
        else tell(player, "general.too-many-decimals", "digits", String.valueOf(scale));
    }

    // EconGuard watches Vault money only.
    private boolean vetoed(Player player, Listing listing) {
        if (!money(listing.currency())) return false;
        if (!econGuard.allow(player.getUniqueId())) tell(player, "exchange.restricted-self");
        else if (!econGuard.allow(listing.sellerId())) tell(player, "exchange.restricted-other", "player", listing.sellerName());
        else return false;
        return true;
    }

    /** What a bid of {@code amount} costs the player now: all of it, or the difference when they already lead. */
    public double bidCharge(Listing shown, UUID player, double amount) {
        Double raise = AuctionTransactions.raise(shown, player, profiles.active(player), amount, currencies.scale(shown.currency()).orElse(Amounts.UNROUNDED));
        return raise == null ? amount : raise;
    }

    public void placeBid(Player bidder, Listing shown, double amount, Runnable onDone) {
        String currency = shown.currency();
        if (vetoed(bidder, shown) || unpayable(bidder, currency, amount)
                || !allowed(bidder, Action.BID, shown, amount)) { onDone.run(); return; }
        UUID player = bidder.getUniqueId(); String name = bidder.getName();
        UUID profile = profiles.active(player);
        double agreed = bidCharge(shown, player, amount);
        int scale = currencies.scale(currency).orElseThrow();
        Runnable finished = started(player);
        async(() -> {
            try {
                var reserved = transactions.reserveBid(shown.id(), player, name, profile, amount, agreed, scale, current -> bidIncrement(currency, current), config.antiSnipeMillis(), worker);
                UUID id = reserved.operation().id();
                double charge = reserved.operation().charge();
                effects.executeAsync(id, () -> debit(bidder, Action.BID, profile, currency, charge, id), outcome -> {
                    finished.run();
                    paymentResult(bidder, id, outcome, Action.BID, currency, charge, () -> tell(bidder, "bid.cannot-afford", "amount", format(currency, amount)));
                    if (outcome == ExternalEffectRunner.Result.COMPLETED) {
                        Listing l = reserved.listing();
                        Component itemName = listedName(l);
                        if (reserved.operation().raise() == null) messages.send(bidder, "bid.placed", itemName, "amount", format(currency, amount));
                        else messages.send(bidder, "bid.raised", itemName, "amount", format(currency, amount), "paid", format(currency, charge));
                        if (reserved.operation().expiry() > l.expiresAt())
                            messages.send(bidder, "bid.extended", "seconds", String.valueOf(Math.max(1, (reserved.operation().expiry() - System.currentTimeMillis()) / 1000)));
                        if (money(currency)) econGuard.report(player, name, "bid", charge, false, l.sellerId(), l.sellerName(), l.displayName(), profile, l.sellerProfile());
                        // a refund that waits for another profile is announced before it is paid
                        if (l.hasBids() && reserved.operation().raise() == null) eventReady.accept(l.topBidderId());
                        Player seller = Bukkit.getPlayer(l.sellerId());
                        if (seller != null) messages.send(seller, "bid.new-bid-seller", itemName, "amount", format(currency, amount), "bidder", name);
                        announce(new AuctionBidEvent(l.with(new BidState(ListingStatus.ACTIVE, amount, player, name, l.bidCount() + 1,
                                reserved.operation().expiry(), profile)), player, name, profile, amount, charge));
                    }
                    if (Players.isCurrent(bidder)) onDone.run();
                });
            } catch (Exception e) { sync(() -> { finished.run(); failure(bidder, e, currency); if (Players.isCurrent(bidder)) onDone.run(); }); }
        });
    }

    public void purchase(Player buyer, Listing shown, Runnable onDone) {
        String currency = shown.currency();
        if (vetoed(buyer, shown) || unavailable(buyer, currency)
                || !allowed(buyer, Action.BUY, shown, shown.price())) { onDone.run(); return; }
        UUID player = buyer.getUniqueId(); String name = buyer.getName();
        UUID profile = profiles.active(player);
        Runnable finished = started(player);
        async(() -> {
            try {
                var reserved = transactions.reserveBuy(shown.id(), player, name, profile, shown.price(), worker);
                UUID id = reserved.operation().id();
                effects.executeAsync(id, () -> debit(buyer, Action.BUY, profile, currency, reserved.operation().amount(), id), outcome -> {
                    finished.run();
                    paymentResult(buyer, id, outcome, Action.BUY, currency, reserved.operation().amount(), () -> tell(buyer, "buy.cannot-afford", "price", format(currency, reserved.operation().amount())));
                    if (outcome == ExternalEffectRunner.Result.COMPLETED) {
                        Listing l = reserved.listing();
                        sold(l, player, name, profile, reserved.operation().amount());
                        if (money(currency)) econGuard.report(player, name, "buy", l.price(), false, l.sellerId(), l.sellerName(), l.displayName(), profile, l.sellerProfile());
                        // after a relog, or without room, the purchase simply stays in the collection
                        if (config.instantDeliver() && Players.isCurrent(buyer) && fits(buyer, l)) {
                            // the claim tells the buyer what they received; "saved in /ah collect" would contradict it
                            deliver(buyer, settlementId(l.id()), () -> { if (Players.isCurrent(buyer)) onDone.run(); });
                        } else {
                            tell(buyer, "exchange.purchased");
                            if (Players.isCurrent(buyer)) onDone.run();
                        }
                    } else if (Players.isCurrent(buyer)) onDone.run();
                });
            } catch (Exception e) { sync(() -> { finished.run(); failure(buyer, e); if (Players.isCurrent(buyer)) onDone.run(); }); }
        });
    }
    /** An exchange applied outside its own callback (recovery, a resolution from the console) is announced here. */
    private void concluded(AuctionTransactions.Operation o) throws SQLException {
        switch (o.kind()) {
            case BUY -> {
                Listing l = db.getListing(o.listing()).orElseThrow();
                sync(() -> sold(l, o.player(), o.playerName(), o.profile(), o.amount()));
            }
            case BID -> db.getListing(o.listing()).ifPresent(l ->
                    sync(() -> announce(new AuctionBidEvent(l, o.player(), o.playerName(), o.profile(), o.amount(), o.charge()))));
            case CREATE -> db.getListing(o.listing()).ifPresent(l -> sync(() -> announce(new AuctionListedEvent(l))));
            default -> { }
        }
    }
    private static void announce(org.bukkit.event.Event event) { Bukkit.getPluginManager().callEvent(event); }

    // Main thread. The tax was fixed when the sale settled; it is read back for the event. Also while shutting
    // down, which waits for it: a finished sale is announced only here.
    private void sold(Listing l, UUID buyer, String buyerName, UUID profile, double price) {
        workers.async(() -> {
            double tax;
            try { tax = db.taxPaid(l.id()); }
            catch (SQLException e) { logError("reading the sale tax of " + l.id(), e); tax = 0; }
            double taken = tax;
            sync(() -> announceSale(l, buyer, buyerName, profile, price, taken));
        });
    }
    private void announceSale(Listing l, UUID buyer, String buyerName, UUID profile, double price, double tax) {
        Bukkit.getPluginManager().callEvent(new AuctionSoldEvent(l.id(), l.sellerId(), l.sellerName(), buyer, buyerName,
                price, l.currency(), l.displayName(), l.isAuction(), tax, l, profile));
        // with manual collection or a profile no payout may run for long, so the settlement queued the seller's notice
        if (config.manualEarnings() || l.sellerProfile() != null) eventReady.accept(l.sellerId());
        if (money(l.currency())) {
            ItemStack item = null;
            try { item = l.item(); } catch (Throwable unreadable) { /* reported without its worth */ }
            econGuard.purchased(buyer, buyerName, l.sellerId(), l.sellerName(), price, item, l.displayName(), profile, l.sellerProfile());
            // the tax took the whole price, so no payout follows to report the sale and the tax
            if (tax > 0 && tax >= price) reportIncome(l.sellerId(), l.sellerName(), l.isAuction(), price, tax, buyer, buyerName, l.displayName(), item,
                    l.sellerProfile(), profile);
        }
    }
    // The whole price as income from the buyer and the tax as its own payment to the server; a net amount
    // would leave the tax looking like money still on its way between the two players.
    private void reportIncome(UUID seller, String name, boolean auction, double price, double tax,
                              UUID buyer, String buyerName, String itemName, ItemStack item, UUID profile, UUID buyerProfile) {
        econGuard.saleIncome(seller, name, auction ? "auction-sale" : "sale", price, buyer, buyerName, itemName, item, profile, buyerProfile);
        if (tax > 0) econGuard.report(seller, name, "sale-tax", tax, false, null, null, itemName, profile, null);
    }
    private static UUID settlementId(UUID listing) {
        return UUID.nameUUIDFromBytes(("settlement/" + listing).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public void cancelListing(Player seller, Listing shown, Runnable onDone) {
        if (!ready(seller)) { onDone.run(); return; }
        UUID player = seller.getUniqueId();
        async(() -> {
            try { transactions.cancel(shown.id(), player); sync(() -> {
                messages.send(seller, profiles.reaches(player, shown.sellerProfile()) ? "cancel.success" : "cancel.other-profile"); if (Players.isCurrent(seller)) onDone.run(); }); }
            catch (Exception e) { sync(() -> { failure(seller, e); if (Players.isCurrent(seller)) onDone.run(); }); }
        });
    }

    /** Persist the item and intent before removing anything from the live inventory. */
    public void capture(Player player, int slot, ItemStack expected, Consumer<UUID> completed) {
        UUID owner = player.getUniqueId(); String name = player.getName();
        if (!ready(player)) { completed.accept(null); return; }
        UUID profile = profiles.active(owner);
        byte[] bytes = ItemSerialization.serialize(expected);
        Runnable finished = started(owner);
        async(() -> {
            try {
                var r = transactions.reserveCapture(owner, name, profile, bytes, worker);
                effects.executeAsync(r.operation().id(), () -> {
                    if (!Players.isCurrent(player) || profiles.blocked(owner, Action.SELL) || changed(owner, profile)
                            || !expected.equals(player.getInventory().getItem(slot))) return REFUSED;
                    player.getInventory().setItem(slot, null);
                    return saved(player, profile, () -> {
                        ItemStack now = player.getInventory().getItem(slot);
                        if (now == null || now.isEmpty()) player.getInventory().setItem(slot, expected.clone());
                        else if (hasRoom(player, expected)) player.getInventory().addItem(expected.clone());
                        else return false;
                        return true;
                    });
                }, outcome -> {
                    finished.run();
                    result(player, r.operation().id(), outcome);
                    completed.accept(outcome == ExternalEffectRunner.Result.COMPLETED ? r.operation().collection() : null);
                });
            } catch (Exception e) { sync(() -> { finished.run(); failure(player, e); completed.accept(null); }); }
        });
    }

    /** Where the RoyalMayors sale tax multiplier comes from; without a call every tax is the plain one. */
    public void taxModifier(java.util.function.ToDoubleFunction<UUID> source) {
        this.taxModifier = source;
    }

    /** The seller's sale tax multiplier, clamped to {@code listings.tax.mayor-multiplier-min/max}. Main thread. */
    public double taxMultiplier(Player seller) {
        if (seller == null) return 1.0;
        return clampFeeMultiplier(taxModifier.applyAsDouble(seller.getUniqueId()), config.taxMayorMin(), config.taxMayorMax());
    }

    /** The sale tax terms a listing by {@code seller} in {@code currency} gets now, or null when tax is off. Main thread. */
    public TaxTerms taxTerms(Player seller, String currency) {
        if (!config.taxEnabled()) return null;
        int scale = currencies.scale(currency).orElse(Amounts.UNROUNDED);
        return new TaxTerms(config.taxPercent(), config.taxMinimum(), taxMultiplier(seller), scale);
    }

    /** The sale tax {@code seller} would pay on a sale at {@code price} now, 0 when tax is off. Main thread. */
    public double saleTax(Player seller, String currency, double price) {
        TaxTerms terms = taxTerms(seller, currency);
        return terms == null ? 0 : terms.taxOn(price);
    }

    /** The terms in words for a message or lore line, e.g. "2% (at least $5.00)". Main thread. */
    public String taxText(TaxTerms terms, String currency) {
        String percent = percent(terms.rate() * terms.multiplier());
        double least = terms.leastTax();
        return least > 0 ? messages.text("gui.tax-rate-minimum", "percent", percent, "minimum", format(currency, least))
                : messages.text("gui.tax-rate", "percent", percent);
    }

    /** Where the RoyalMayors fee multiplier comes from; without a call every fee is the plain one. */
    public void feeModifier(java.util.function.ToDoubleFunction<UUID> source) {
        this.feeModifier = source;
    }

    /**
     * The seller's fee multiplier from RoyalMayors, clamped to {@code listings.fee.mayor-multiplier-min/max}.
     * Exactly 1.0 when no perk applies. Main thread: read it when the fee is shown and carry it to the charge.
     */
    public double feeMultiplier(Player seller) {
        if (seller == null) return 1.0;
        return clampFeeMultiplier(feeModifier.applyAsDouble(seller.getUniqueId()), config.feeMayorMin(), config.feeMayorMax());
    }

    static double clampFeeMultiplier(double raw, double min, double max) {
        if (raw == 1.0 || !(raw > 0) || Double.isInfinite(raw)) return 1.0;
        return Math.max(min, Math.min(max, raw));
    }

    /** Lists with the seller's fee multiplier read now; call on the main thread. */
    public void createListing(Player seller, UUID collection, ItemStack item, double price, ListingType type,
                              long duration, String currency, Consumer<Boolean> completed) {
        createListing(seller, collection, item, price, type, duration, currency, feeMultiplier(seller), taxTerms(seller, currency), completed);
    }

    /**
     * {@code feeMultiplier} and {@code tax} are the ones the seller was shown ({@link #feeMultiplier},
     * {@link #taxTerms}), so the charge matches the confirm screen even if the mayor's perks changed in between.
     */
    public void createListing(Player seller, UUID collection, ItemStack item, double price, ListingType type,
                              long duration, String currency, double feeMultiplier, TaxTerms tax, Consumer<Boolean> completed) {
        // callers outside this plugin may pass any value; keep it inside the configured mayor bounds
        feeMultiplier = clampFeeMultiplier(feeMultiplier, config.feeMayorMin(), config.feeMayorMax());
        if (!ready(seller)) { completed.accept(false); return; }
        // Menus reach this too, not only /ah sell, so the permission is enforced here.
        if (!seller.hasPermission("royalauctions.sell")) {
            tell(seller, "general.no-permission"); completed.accept(false); return;
        }
        if (!currencies.offers(currency)) {
            tell(seller, "exchange.currency-unavailable"); completed.accept(false); return;
        }
        if (collection == null || !Double.isFinite(price) || price < config.minPrice()
                || (config.hasMaxPrice() && price > config.maxPrice()) || duration <= 0) {
            tell(seller, "exchange.invalid-listing"); completed.accept(false); return;
        }
        int scale = currencies.scale(currency).orElseThrow();
        if (!Amounts.fits(price, scale)) { tooPrecise(seller, scale); completed.accept(false); return; }
        // the menu and /ah sell refuse these before capture; this also catches one captured before the check existed
        if (config.isUntradeable(item)) { tell(seller, "sell.untradeable"); completed.accept(false); return; }
        if (banned.refuses(item)) { tell(seller, "sell.blacklisted"); completed.accept(false); return; }
        String category = categories.categorize(item);
        if (!config.canSellCategory(category)) { messages.send(seller, "sell.category-not-allowed", "category", category); completed.accept(false); return; }
        long now = System.currentTimeMillis();
        Component itemName = item.effectiveName();
        PriceKey compare = priceKey(item);
        UUID profile = profiles.active(seller.getUniqueId());
        Listing listing = new Listing(UUID.randomUUID(), seller.getUniqueId(), seller.getName(), ItemSerialization.serialize(item),
                displayNameOf(item), category, tiers.tierOf(item), type, price, now, Math.addExact(now, duration), ListingStatus.DRAFT, 0, null, null, 0,
                EnchantmentIndex.of(item), currency, compare.key(), compare.quantity(), profile, null);
        double fee = listingFee(currency, price, feeMultiplier);
        int limit = listingLimit(seller);
        Runnable finished = started(seller.getUniqueId());
        async(() -> {
            try {
                var reserved = transactions.reserveCreate(listing, collection, fee, limit, worker, tax);
                UUID id = reserved.operation().id();
                effects.executeAsync(id, () -> debit(seller, Action.SELL, profile, currency, fee, id), outcome -> {
                    finished.run();
                    paymentResult(seller, id, outcome, Action.SELL, currency, fee, () -> tell(seller, "sell.cannot-afford-fee", "fee", format(currency, fee)));
                    if (outcome == ExternalEffectRunner.Result.COMPLETED) {
                        messages.send(seller, "sell.success", itemName, "price", format(currency, price), "fee", format(currency, fee));
                        if (tax != null) messages.send(seller, "sell.tax-notice", "tax", taxText(tax, currency));
                        // the fee leaves the seller's account, so EconGuard's ledger hears of it
                        if (money(currency) && fee > 0) econGuard.report(seller.getUniqueId(), seller.getName(), "listing-fee",
                                fee, false, null, null, listing.displayName(), profile, null);
                        listing.status(ListingStatus.ACTIVE);
                        announce(new AuctionListedEvent(listing));
                    }
                    // Even a pending operation retains the item in durable custody. The session is closed.
                    completed.accept(outcome != ExternalEffectRunner.Result.DECLINED);
                });
            } catch (Exception e) { sync(() -> { finished.run(); failure(seller, e); completed.accept(false); }); }
        });
    }

    /** The listing fee in the listing's currency, rounded up to its scale. */
    public double listingFee(String currency, double price) {
        return Amounts.share(price, config.feePercent(), config.feeMinimum(), currencies.scale(currency));
    }

    /** The listing fee times a mayor {@code multiplier} (see {@link #feeMultiplier}); the plain fee at 1. */
    public double listingFee(String currency, double price, double multiplier) {
        return Amounts.share(price, config.feePercent(), config.feeMinimum(), multiplier, currencies.scale(currency));
    }

    /**
     * Active-listing cap: unlimited for admins, else the highest {@code royalauctions.limit.<n>}
     * ({@code royalauctions.limit.unlimited} lifts it) or what {@code max-per-level} allows at the player's level,
     * whichever is more, else {@code max-per-player}. Negative = unlimited. Main thread.
     */
    public int listingLimit(Player seller) {
        if (seller.hasPermission("royalauctions.admin")) return -1;
        String prefix = "royalauctions.limit.";
        int best = Integer.MIN_VALUE;
        for (PermissionAttachmentInfo info : seller.getEffectivePermissions()) {
            String permission = info.getPermission();
            if (!info.getValue() || !permission.regionMatches(true, 0, prefix, 0, prefix.length())) continue;
            String value = permission.substring(prefix.length());
            if (value.equalsIgnoreCase("unlimited")) return -1;
            try { best = Math.max(best, Integer.parseInt(value)); } catch (NumberFormatException ignored) { }
        }
        if (best != Integer.MIN_VALUE && best < 0) return -1;
        OptionalInt byLevel = config.maxAtLevel(levels.applyAsInt(seller));
        if (byLevel.isPresent()) {
            if (byLevel.getAsInt() < 0) return -1;
            best = Math.max(best, byLevel.getAsInt());
        }
        int limit = best == Integer.MIN_VALUE ? config.maxPerPlayer() : best;
        return limit < 0 ? -1 : limit;
    }

    public void claim(Player player, CollectionItem item, Runnable onDone) { claimById(player, item.id(), onDone); }
    /** The player asks for an item in their collection. Main thread. */
    public void claimById(Player player, UUID id, Runnable onDone) {
        if (!allowed(player, Action.COLLECT)) { onDone.run(); return; }
        deliver(player, id, onDone);
    }
    private static final CompletableFuture<Boolean> REFUSED = CompletableFuture.completedFuture(false);
    /**
     * Hands an item in the collection to its owner without them asking for it: a purchase, or an item whose
     * listing was refused. It stays in the collection when their profile may not collect. Main thread.
     */
    public void deliver(Player player, UUID id, Runnable onDone) {
        deliver(player, id, false, outcome -> { if (Players.isCurrent(player)) onDone.run(); });
    }
    // An inventory holds no more stacks than this, so more claims at once could only be refused.
    static final int COLLECT_AT_ONCE = 45;
    /** Collects every item there is room for; {@code onDone} runs once all are through. Main thread. */
    public void claimAll(Player player, Runnable onDone) {
        UUID owner = player.getUniqueId();
        if (collecting.contains(owner) || !allowed(player, Action.COLLECT)) { onDone.run(); return; }
        collecting.add(owner);
        loadCollection(owner, items -> {
            // left out here, an item that can't fit costs no journal entry
            List<CollectionItem> batch = items.stream().filter(item -> fits(player, item)).limit(COLLECT_AT_ONCE).toList();
            if (batch.isEmpty()) {
                collecting.remove(owner);
                tell(player, items.isEmpty() ? "collection.empty" : "collection.full-inventory");
                if (Players.isCurrent(player)) onDone.run();
                return;
            }
            // all at once: RoyalSkyblock folds their saves into one, where one by one would take a second each
            int[] left = {batch.size()}, claimed = {0};
            for (CollectionItem item : batch) deliver(player, item.id(), true, outcome -> {
                if (outcome == ExternalEffectRunner.Result.COMPLETED) claimed[0]++;
                if (--left[0] > 0) return;
                collecting.remove(owner);
                if (claimed[0] > 0) tell(player, "collection.claimed-all", "count", String.valueOf(claimed[0]));
                if (claimed[0] < items.size()) tell(player, "collection.some-left", "count", String.valueOf(items.size() - claimed[0]));
                if (Players.isCurrent(player)) onDone.run();
            });
        });
    }
    // quiet: the caller sums up; only an exchange held for recovery is still reported. done runs on the main thread.
    private void deliver(Player player, UUID id, boolean quiet, Consumer<ExternalEffectRunner.Result> done) {
        UUID owner = player.getUniqueId(); String name = player.getName();
        // unasked for, so without a word: the item simply stays in the collection
        if (profiles.wait(owner) != null) { done.accept(ExternalEffectRunner.Result.DECLINED); return; }
        UUID profile = profiles.active(owner);
        Runnable finished = started(owner);
        async(() -> {
            try {
                var r = transactions.reserveClaim(id, owner, name, profile, worker);
                effects.executeAsync(r.operation().id(), () -> {
                    // a dead player's inventory is already dropped; added now, the item would vanish on respawn
                    if (!Players.isCurrent(player) || player.isDead()) return REFUSED;
                    // asked again here: the profile may have changed since
                    if (profiles.blocked(owner, Action.COLLECT) || changed(owner, profile)) return REFUSED;
                    ItemStack item;
                    try { item = r.item().item(); }
                    catch (RuntimeException | LinkageError unreadable) {
                        // nothing moved yet: refuse, so the item stays in the collection instead of being held
                        plugin.getLogger().warning("Collection item " + id + " of " + name + " no longer reads ("
                                + unreadable.getClass().getSimpleName() + "); it stays in the collection");
                        if (!quiet) messages.send(player, "collection.unreadable");
                        return REFUSED;
                    }
                    if (!hasRoom(player, item)) { if (!quiet) messages.send(player, "collection.full-inventory"); return REFUSED; }
                    // On the main thread, capacity cannot change between the check and the add.
                    // A copy, because adding changes the amount of the stack it is given and the undo needs all of it.
                    if (!player.getInventory().addItem(item.clone()).isEmpty())
                        throw new IllegalStateException("Partial inventory delivery; reconcile " + r.operation().id());
                    return saved(player, profile, () -> player.getInventory().containsAtLeast(item, item.getAmount())
                            && player.getInventory().removeItem(item.clone()).isEmpty());
                }, outcome -> {
                    finished.run();
                    if (!quiet || outcome == ExternalEffectRunner.Result.PENDING) result(player, r.operation().id(), outcome);
                    if (!quiet && outcome == ExternalEffectRunner.Result.COMPLETED) messages.send(player, "collection.claimed", r.item().item().effectiveName());
                    done.accept(outcome);
                });
            } catch (Exception e) { sync(() -> { finished.run(); if (!quiet) failure(player, e); else if (!(e instanceof AuctionTransactions.Rejected)) logError("collecting item " + id, e);
                done.accept(ExternalEffectRunner.Result.DECLINED); }); }
        });
    }
    // whether the listed item can go straight into the buyer's inventory; an unreadable item waits in collection
    private static boolean fits(Player player, Listing listing) { return fits(player, listing::item); }
    private static boolean fits(Player player, CollectionItem stored) { return fits(player, stored::item); }
    private static boolean fits(Player player, java.util.function.Supplier<ItemStack> item) {
        try {
            return hasRoom(player, item.get());
        } catch (RuntimeException | LinkageError e) {
            return false;
        }
    }
    static boolean hasRoom(Player player, ItemStack item) {
        int remaining = item.getAmount();
        int max = Math.min(item.getMaxStackSize(), player.getInventory().getMaxStackSize());
        for (ItemStack slot : player.getInventory().getStorageContents()) {
            if (slot == null || slot.isEmpty()) remaining -= max;
            else if (slot.isSimilar(item)) remaining -= Math.max(0, max - slot.getAmount());
            if (remaining <= 0) return true;
        }
        return false;
    }

    /**
     * One page of browse results, fetched off the main thread; stale categories on it are repaired.
     * {@code knownTotal}: the match count from an earlier fetch of the same filters, or -1 to count.
     */
    public void loadBrowsePage(ListingQuery query, int page, int perPage, int knownTotal, Consumer<ListingPage> callback) {
        async(() -> {
            try {
                ListingPage result = db.browse(query, page, perPage, knownTotal);
                sync(() -> {
                    repairStaleCategories(result.rows());
                    callback.accept(result);
                });
            } catch (Exception e) {
                logError("loading listings", e);
                sync(() -> callback.accept(ListingPage.empty()));
            }
        });
    }

    /** Repairs categories renamed in config on every active listing. Run after eco has registered its items. */
    public void repairAllCategories() {
        async(() -> {
            try {
                List<Listing> list = db.activeListings();
                sync(() -> repairStaleCategories(list));
            } catch (Exception e) {
                logError("repairing listing categories", e);
            }
        });
    }

    /** Indexes enchantments of listings from before enchantment search. Once per start, not on reload. */
    public void backfillEnchantmentIndex() {
        async(() -> {
            try {
                new EnchantmentBackfill(db, data -> EnchantmentIndex.of(ItemSerialization.deserialize(data)),
                        workers::closing, plugin.getLogger()).run();
            } catch (SQLException e) {
                logError("indexing listing enchantments for search", e);
            }
        });
    }

    /** Indexes listings from before price hints by the item they sell. Once per start, after eco has registered its items. */
    public void backfillPriceKeys() {
        new PriceKeyBackfill(db, data -> priceKey(ItemSerialization.deserialize(data)), this::async, this::sync,
                workers::closing, () -> pricesIndexed = true, plugin.getLogger()).start();
    }

    /** Which listings sell the same item as {@code item}. Main thread. */
    public PriceKey priceKey(ItemStack item) { return PriceKeys.of(item, categories.keyOf(item)); }

    /** What one of the item with this {@link PriceKey#key()} goes for; null when that isn't known, or not yet. */
    public void loadPrices(String priceKey, String currency, Consumer<ItemPrices> callback) {
        if (!pricesIndexed) { callback.accept(null); return; }
        async(() -> {
            try {
                ItemPrices prices = db.prices(priceKey, currency);
                sync(() -> callback.accept(prices));
            } catch (Exception e) {
                logError("reading prices", e);
                sync(() -> callback.accept(null));
            }
        });
    }

    /** The last {@code limit} bids of each auction, newest first. */
    public void loadRecentBids(Collection<UUID> auctions, int limit, Consumer<Map<UUID, List<PlacedBid>>> callback) {
        async(() -> {
            try {
                Map<UUID, List<PlacedBid>> bids = db.recentBids(auctions, limit);
                sync(() -> callback.accept(bids));
            } catch (Exception e) {
                logError("reading bids", e);
                sync(() -> callback.accept(Map.of()));
            }
        });
    }

    /** Bids and end times of listings on screen; empty when they can't be read. Asked every second, so a failure is logged once a minute. */
    public void loadBidStates(Collection<UUID> listings, Consumer<Map<UUID, BidState>> callback) {
        async(() -> {
            Map<UUID, BidState> states = Map.of();
            try { states = db.bidStates(listings); }
            catch (Exception | LinkageError e) {
                long now = System.currentTimeMillis();
                if (now - lastRefreshError > 60_000) { lastRefreshError = now; logError("refreshing open menus", e); }
            }
            Map<UUID, BidState> read = states;
            sync(() -> callback.accept(read));
        });
    }

    public void loadActiveListings(Consumer<List<Listing>> callback) {
        async(() -> {
            try {
                List<Listing> list = db.activeListings();
                sync(() -> {
                    repairStaleCategories(list);
                    callback.accept(list);
                });
            } catch (Exception e) {
                logError("loading listings", e);
                sync(() -> callback.accept(List.of()));
            }
        });
    }

    // Categories are stamped at creation, so a renamed category strands listings; re-derive and persist.
    // Main thread: categorising reads the item through eco.
    private void repairStaleCategories(List<Listing> listings) {
        Map<UUID, String> repaired = new LinkedHashMap<>();
        for (Listing l : listings) {
            if (categories.isKnown(l.category())) {
                continue;
            }
            try {
                String fresh = categories.categorize(l.item());
                l.category(fresh);
                repaired.put(l.id(), fresh);
            } catch (Exception e) {
                logError("categorising listing " + l.id(), e);
            }
        }
        if (repaired.isEmpty()) {
            return;
        }
        async(() -> {
            try {
                db.updateCategories(repaired);
                plugin.getLogger().info("Re-categorised " + repaired.size()
                        + " listing(s) whose category no longer exists.");
            } catch (Exception e) {
                logError("repairing listing categories", e);
            }
        });
    }

    /** A fresh copy of one listing, or empty if it no longer exists. */
    public void loadListing(UUID id, Consumer<Optional<Listing>> callback) {
        async(() -> {
            try {
                Optional<Listing> listing = db.getListing(id);
                sync(() -> callback.accept(listing));
            } catch (Exception e) {
                logError("loading listing " + id, e);
                sync(() -> callback.accept(Optional.empty()));
            }
        });
    }

    public void loadSellerListings(UUID sellerId, Consumer<List<Listing>> callback) {
        async(() -> {
            try {
                List<Listing> list = db.activeListingsBySeller(sellerId);
                sync(() -> callback.accept(list));
            } catch (Exception e) {
                logError("loading seller listings", e);
                sync(() -> callback.accept(List.of()));
            }
        });
    }

    /** A seller by name, also one who has only been on another server that shares the database; null if there is none. */
    public void findSeller(String name, Consumer<AuctionDatabase.KnownPlayer> callback) {
        async(() -> {
            AuctionDatabase.KnownPlayer found = null;
            try {
                found = db.activeSellerNamed(name);
            } catch (Exception e) {
                logError("looking up a seller", e);
            }
            AuctionDatabase.KnownPlayer seller = found;
            sync(() -> callback.accept(seller));
        });
    }

    /**
     * For staff, a name only the database knows: tells the sender which ids it is stored with. Names get changed
     * and reused, so even a single match can be someone else: only looking ({@code view}, else null) goes on with it.
     */
    public void adminFind(org.bukkit.command.CommandSender sender, String name, Consumer<UUID> view) {
        async(() -> {
            try {
                java.util.Set<UUID> found = db.playersNamed(name);
                sync(() -> {
                    if (found.isEmpty()) {
                        messages.send(sender, "general.unknown-player", "player", name);
                        return;
                    }
                    messages.send(sender, "admin.name-from-database", "player", name,
                            "ids", String.join(", ", found.stream().limit(ADMIN_PAGE).map(UUID::toString).toList()));
                    if (view != null && found.size() == 1) view.accept(found.iterator().next());
                });
            } catch (Exception e) { adminFailure(sender, e); }
        });
    }

    /** The player's own active listings on the profile they are on. Main thread. */
    public void loadOwnListings(UUID sellerId, Consumer<List<Listing>> callback) {
        if (profiles.wait(sellerId) != null) { callback.accept(List.of()); return; }
        UUID profile = profiles.active(sellerId);
        loadSellerListings(sellerId, all -> callback.accept(
                all.stream().filter(l -> AuctionTransactions.reaches(profile, l.sellerProfile())).toList()));
    }

    /** Active auctions this player has bid on from the profile they are on, winning or outbid. Main thread. */
    public void loadBidListings(UUID bidderId, Consumer<List<Listing>> callback) {
        if (profiles.wait(bidderId) != null) { callback.accept(List.of()); return; }
        UUID profile = profiles.active(bidderId);
        async(() -> {
            try {
                List<Listing> list = db.activeListingsBidOnBy(bidderId, profile);
                sync(() -> callback.accept(list));
            } catch (Exception e) {
                logError("loading bid listings", e);
                sync(() -> callback.accept(List.of()));
            }
        });
    }

    /** Counts for the profile the player is on. Main thread. */
    public void loadHubCounts(UUID player, Consumer<AuctionDatabase.HubCounts> callback) {
        if (profiles.wait(player) != null) { callback.accept(new AuctionDatabase.HubCounts(0, 0, 0)); return; }
        UUID profile = profiles.active(player);
        async(() -> {
            try {
                AuctionDatabase.HubCounts counts = db.hubCounts(player, profile);
                sync(() -> callback.accept(counts));
            } catch (Exception e) {
                logError("loading hub counts", e);
                sync(() -> callback.accept(new AuctionDatabase.HubCounts(0, 0, 0)));
            }
        });
    }

    /** What the player can collect on the profile they are on. Main thread. */
    public void loadCollection(UUID ownerId, Consumer<List<CollectionItem>> callback) {
        if (profiles.wait(ownerId) != null) { callback.accept(List.of()); return; }
        UUID profile = profiles.active(ownerId);
        async(() -> {
            try {
                List<CollectionItem> list = db.collectionItems(ownerId, profile);
                sync(() -> callback.accept(list));
            } catch (Exception e) {
                logError("loading collection", e);
                sync(() -> callback.accept(List.of()));
            }
        });
    }


    /** The items nobody may list. */
    public BannedItems banned() { return banned; }
    /** Whether the stack, or anything packed inside it, may not be listed. Main thread. */
    public boolean isBanned(ItemStack item) { return banned.refuses(item); }

    public void sweepExpired() {
        if (workers.closing()) return;
        try { banned.refresh(); } catch (Exception e) { logError("reading banned items", e); }
        try {
            // held across two sweeps, so another server only takes over when this one stops sweeping
            if (holdsLease(EXPIRY_JOB, Duration.ofMillis(config.expirySweepTicks() * 50L * 2))) {
                // rows a server still on an older version listed or bid on have no current sort price
                db.fillMissingSortPrices();
                settleExpired();
            }
            activeCache = db.countActive();
        } catch (Exception e) { logError("settling expired auctions", e); }
    }
    // Batches in (expires_at, id) order, each after the last one read, so listings expire() keeps refusing
    // (one held for /ah recovery) cannot block the rest. Stops after a time budget; the next sweep resumes.
    private void settleExpired() throws SQLException {
        long now = System.currentTimeMillis(), deadline = now + EXPIRY_BUDGET_MILLIS;
        Listing last = null;
        while (!workers.closing()) {
            List<Listing> batch = db.dueExpirations(now, last == null ? Long.MIN_VALUE : last.expiresAt(),
                    last == null ? "" : last.id().toString(), EXPIRY_BATCH);
            settle(batch);
            if (batch.size() < EXPIRY_BATCH || System.currentTimeMillis() > deadline) return;
            last = batch.getLast();
        }
    }
    private void settle(List<Listing> due) {
        for (Listing l : due) {
            try {
                if (transactions.expire(l.id())) {
                    Listing settled = db.getListing(l.id()).orElse(l);
                    if (settled.status() == ListingStatus.SOLD && settled.topBidderId() != null)
                        sync(() -> sold(settled, settled.topBidderId(), settled.topBidderName(), settled.bidderProfile(), settled.currentBid()));
                    eventReady.accept(settled.status() == ListingStatus.SOLD && settled.topBidderId() != null
                            ? settled.topBidderId() : settled.sellerId());
                    if (settled.status() == ListingStatus.EXPIRED) sync(() -> announce(new AuctionExpiredEvent(settled)));
                }
            }
            catch (Exception e) { logError("settling auction " + l.id(), e); }
        }
    }
    /** Complete safe database-only work; retry only payouts confirmed not to have moved money. */
    public void recover() { recover(null); }
    /** {@code payable}: who may be paid now ({@link Profiles#payable()}, read on the main thread); null without profiles. */
    public void recover(Map<UUID, UUID> payable) {
        if (workers.closing() || !recovering.compareAndSet(false, true)) return;
        try {
            transactions.heartbeat(worker);
            if (System.currentTimeMillis() - lastRecoveryWarning > 60_000) {
                lastRecoveryWarning = System.currentTimeMillis();
                int held = transactions.heldCount();
                if (held > 0) plugin.getLogger().warning(held + " auction exchange(s) need review. Use /ah recovery; uncertain external effects are held, never automatically repeated.");
            }
            for (var o : transactions.recoverable(50, config.manualEarnings(), payable)) {
                try {
                    switch (o.state()) {
                        case APPLIED, FAILED -> {
                            boolean finished = transactions.finish(o.id());
                            if (o.kind() == AuctionTransactions.Kind.PAYOUT) eventReady.accept(o.player());
                            // A purchase whose acknowledgement was interrupted concludes its sale here.
                            if (finished && o.state() == AuctionTransactions.State.APPLIED) concluded(o);
                        }
                        case PREPARED -> transactions.abandon(o.id());
                        case READY -> {
                            // Retried once the currency is back; meanwhile it moves aside for the rest of the queue.
                            if (currencies.get(o.currency()) == null
                                    || payable != null && !AuctionTransactions.reaches(payable.get(o.player()), o.profile())) transactions.defer(o.id());
                            else pay(o, transactions.paymentContext(o.listing()), outcome -> { });
                        }
                        default -> { }
                    }
                } catch (Exception e) {
                    logError("recovering operation " + o.id(), e);
                    // a row that keeps failing must not hold back the rest of the queue
                    try { transactions.defer(o.id()); } catch (SQLException deferral) { logError("deferring operation " + o.id(), deferral); }
                }
            }
        } catch (Exception e) { logError("reading recovery journal", e); }
        finally { recovering.set(false); }
    }
    // Goes through the journal so a READY payout moves money at most once.
    private void pay(AuctionTransactions.Operation o, AuctionTransactions.PaymentContext context,
                     Consumer<ExternalEffectRunner.Result> then) {
        Runnable[] finished = {() -> { }};
        effects.executeAsync(o.id(), () -> {
            // Never another currency: a payout whose currency is gone is declined and stays owed.
            AuctionCurrency provider = currencies.get(o.currency());
            // Nor to a profile that may not have it: declined, it waits until the player is on another one.
            if (provider == null || !profiles.payable(o.player(), o.profile())) return REFUSED;
            finished[0] = started(o.player());
            return moved(o.player(), provider.deposit(o.player(), o.amount(), o.id()));
        }, outcome -> {
            finished[0].run();
            if (outcome == ExternalEffectRunner.Result.COMPLETED) eventReady.accept(o.player());
            if (outcome == ExternalEffectRunner.Result.COMPLETED && money(o.currency())) {
                boolean refund = OfflineEvent.OUTBID.equals(o.note()) || OfflineEvent.REFUND.equals(o.note());
                UUID counterparty = refund ? null : context.buyer();
                String counterpartyName = counterparty == null ? null : Bukkit.getOfflinePlayer(counterparty).getName();
                if (refund) {
                    econGuard.report(o.player(), o.playerName(), "bid-refund", o.amount(), true, null, null, context.itemName(), o.profile(), null);
                } else {
                    ItemStack sold = null;
                    try {
                        if (context.itemData() != null) sold = ItemSerialization.deserialize(ItemSerialization.fromBase64(context.itemData()));
                    } catch (Throwable unreadable) { /* reported without its worth */ }
                    reportIncome(o.player(), o.playerName(), context.auction(), Amounts.sum(o.amount(), context.tax()), context.tax(),
                            counterparty, counterpartyName, context.itemName(), sold, o.profile(), context.buyerProfile());
                }
            }
            then.accept(outcome);
        });
    }

    /** Sale earnings waiting for {@code seller} to collect (manual-earnings-collection), totalled per currency. */
    public void loadEarnings(UUID seller, Consumer<Map<String, Double>> callback) {
        if (profiles.wait(seller) != null) { callback.accept(Map.of()); return; }
        UUID profile = profiles.active(seller);
        async(() -> {
            try {
                Map<String, Double> totals = earningsByCurrency(transactions.unclaimedEarnings(seller, profile));
                sync(() -> callback.accept(totals));
            } catch (Exception e) {
                logError("loading earnings", e);
                sync(() -> callback.accept(Map.of()));
            }
        });
    }
    /** Amounts summed per currency, never across currencies, in order of first appearance. */
    public static Map<String, Double> earningsByCurrency(List<AuctionTransactions.Operation> payouts) {
        Map<String, Double> totals = new LinkedHashMap<>();
        for (var o : payouts) totals.merge(o.currency(), o.amount(), Double::sum);
        return totals;
    }
    /** Per-currency totals as one line, e.g. "$5.00, 120 tokens". Main thread. */
    public String formatTotals(Map<String, Double> totals) {
        return currencies.formatTotals(totals, messages.text("gui.amount-separator"));
    }

    /** Tells the player what waits for them on their other profiles, one line for each. Main thread. */
    public void tellElsewhere(Player player) {
        UUID id = player.getUniqueId();
        UUID profile = profiles.active(id);
        if (profile == null) return;
        async(() -> {
            try {
                var waiting = transactions.waitingElsewhere(id, profile);
                if (waiting.isEmpty()) return;
                // what is left on a deleted profile has no name here, and nowhere to be collected
                profiles.names(id).thenAccept(names -> sync(() -> {
                    if (!Players.isCurrent(player)) return;
                    waiting.forEach((other, there) -> {
                        if (other == null) messages.send(player, "collection.no-profile", "items", String.valueOf(there.items()),
                                "earnings", formatTotals(there.money()));
                        else if (names.containsKey(other)) messages.send(player, "collection.other-profile", "profile", names.get(other),
                                "items", String.valueOf(there.items()), "earnings", formatTotals(there.money()));
                    });
                })).exceptionally(e -> { logError("reading a player's profiles", e); return null; });
            } catch (Exception e) { logError("reading what waits on other profiles", e); }
        });
    }
    /** Tells the player how many listings and bids of theirs belong to other profiles than the one they are on. Main thread. */
    public void tellOtherAuctions(Player player, boolean bids, int here) {
        UUID id = player.getUniqueId();
        if (profiles.active(id) == null) return;
        async(() -> {
            try {
                int others = (bids ? db.countBidOnBy(id) : db.countActiveBySeller(id)) - here;
                if (others > 0) sync(() -> tell(player, bids ? "bid.other-profiles" : "sell.other-profiles", "count", String.valueOf(others)));
            } catch (Exception e) { logError("counting auctions on other profiles", e); }
        });
    }

    /** Pay out every sale waiting for this player; {@code onDone} runs once all have finished. */
    public void claimEarnings(Player player, Runnable onDone) {
        if (!allowed(player, Action.COLLECT)) { onDone.run(); return; }
        UUID seller = player.getUniqueId();
        UUID profile = profiles.active(seller);
        async(() -> {
            try {
                var earnings = transactions.unclaimedEarnings(seller, profile);
                if (earnings.isEmpty()) {
                    sync(() -> { tell(player, "collection.no-earnings"); if (Players.isCurrent(player)) onDone.run(); });
                    return;
                }
                var remaining = new java.util.concurrent.atomic.AtomicInteger(earnings.size());
                Set<String> unavailable = new HashSet<>();
                for (var o : earnings) {
                    var context = transactions.paymentContext(o.listing());
                    if (currencies.get(o.currency()) == null) {
                        // stays owed; one notice per missing currency
                        boolean first = unavailable.add(o.currency());
                        sync(() -> {
                            if (first) tell(player, "collection.earnings-unavailable", "currency", currencies.name(o.currency()));
                            if (remaining.decrementAndGet() == 0 && Players.isCurrent(player)) onDone.run();
                        });
                        continue;
                    }
                    sync(() -> pay(o, context, outcome -> {
                        if (outcome != ExternalEffectRunner.Result.COMPLETED) result(player, o.id(), outcome);
                        else if (player.isOnline()) messages.send(player, "collection.earnings-claimed", soldName(context),
                                "amount", format(o.currency(), o.amount()));
                        if (remaining.decrementAndGet() == 0 && Players.isCurrent(player)) onDone.run();
                    }));
                }
            } catch (Exception e) { sync(() -> { failure(player, e); if (Players.isCurrent(player)) onDone.run(); }); }
        });
    }

    /** The numbers of the player on {@code profile} for placeholders. */
    public void loadStats(UUID player, UUID profile, Consumer<PlayerStats.Stats> callback) {
        async(() -> {
            try {
                var counts = db.hubCounts(player, profile);
                int items = db.countCollectionItems(player, profile);
                Map<String, Double> earnings = config.manualEarnings()
                        ? earningsByCurrency(transactions.unclaimedEarnings(player, profile)) : Map.of();
                sync(() -> callback.accept(new PlayerStats.Stats(counts.selling(), counts.bids(), counts.winning(), items,
                        earnings.isEmpty() ? "" : formatTotals(earnings))));
            } catch (Exception e) { logError("reading placeholder values", e); }
        });
    }

    private static final int ADMIN_PAGE = 10;
    /** Lists a player's active listings with the ids {@code /ah admin remove} takes. */
    public void adminView(org.bukkit.command.CommandSender sender, UUID seller, String name, int page) {
        async(() -> {
            try {
                List<Listing> all = db.activeListingsBySeller(seller);
                int waiting = db.countAllCollectionItems(seller);
                sync(() -> {
                    int pages = Math.max(1, (all.size() + ADMIN_PAGE - 1) / ADMIN_PAGE);
                    int shown = Math.min(page, pages);
                    messages.send(sender, "admin.view-header", "player", name, "count", String.valueOf(all.size()),
                            "items", String.valueOf(waiting), "page", String.valueOf(shown), "pages", String.valueOf(pages));
                    all.stream().skip((long) (shown - 1) * ADMIN_PAGE).limit(ADMIN_PAGE).forEach(l -> {
                        String price = format(l.currency(), l.hasBids() ? l.currentBid() : l.price());
                        Component line = messages.component("admin.view-entry", MessageManager.map("id", l.id().toString(),
                                "price", price, "bids", String.valueOf(l.bidCount()),
                                "type", messages.text(l.isAuction() ? "gui.type.auction-plain" : "gui.type.bin-plain"),
                                "ends", java.time.Instant.ofEpochMilli(l.expiresAt()).truncatedTo(java.time.temporal.ChronoUnit.MINUTES).toString()),
                                listedName(l));
                        sender.sendMessage(line.clickEvent(net.kyori.adventure.text.event.ClickEvent.suggestCommand("/ah admin remove " + l.id() + " return")));
                    });
                });
            } catch (Exception e) { adminFailure(sender, e); }
        });
    }
    /** Takes one listing down. A deleted item is written to the log, so it can still be handed back. */
    public void adminRemove(org.bukkit.command.CommandSender sender, UUID id, boolean giveBack) {
        String by = sender.getName();
        async(() -> {
            try {
                Listing l = takeDown(id, giveBack, by);
                sync(() -> messages.send(sender, giveBack ? "admin.removed" : "admin.deleted", listedName(l), "player", l.sellerName()));
            } catch (Exception e) { adminFailure(sender, e); }
        });
    }
    /** Takes every active listing down, of one seller or (null) of everyone, returning each item. */
    public void adminRemoveAll(org.bukkit.command.CommandSender sender, UUID seller) {
        String by = sender.getName();
        async(() -> {
            try {
                int removed = 0, kept = 0;
                for (UUID id : db.activeListingIds(seller)) {
                    if (workers.closing()) break;
                    try { takeDown(id, true, by); removed++; }
                    catch (AuctionTransactions.Rejected sold) { kept++; } // sold meanwhile, or a bid is just going through
                }
                activeCache = db.countActive();
                String done = String.valueOf(removed), skipped = String.valueOf(kept);
                sync(() -> messages.send(sender, "admin.removed-all", "count", done, "skipped", skipped));
            } catch (Exception e) { adminFailure(sender, e); }
        });
    }
    private Listing takeDown(UUID id, boolean giveBack, String by) throws SQLException {
        Listing l = transactions.remove(id, giveBack);
        plugin.getLogger().info(by + " took down listing " + l.id() + " (" + l.displayName() + ") of " + l.sellerName()
                + " (" + l.sellerId() + "); " + (giveBack ? "the item is in their collection."
                : "the item was deleted: " + ItemSerialization.toBase64(l.itemData())));
        eventReady.accept(l.sellerId());
        return l;
    }
    public void adminBan(org.bukkit.command.CommandSender sender, String key) {
        String by = sender.getName();
        if (!banned.known(key)) { messages.send(sender, "admin.unknown-item", "item", key); return; }
        async(() -> {
            try {
                boolean added = banned.ban(key, by);
                sync(() -> messages.send(sender, added ? "admin.banned" : "admin.already-banned", "item", key));
            } catch (Exception e) { adminFailure(sender, e); }
        });
    }
    public void adminUnban(org.bukkit.command.CommandSender sender, String key) {
        async(() -> {
            try {
                boolean removed = banned.unban(key);
                sync(() -> messages.send(sender, banned.inConfig(key) ? "admin.banned-in-config"
                        : removed ? "admin.unbanned" : "admin.not-banned", "item", key));
            } catch (Exception e) { adminFailure(sender, e); }
        });
    }
    private void adminFailure(org.bukkit.command.CommandSender sender, Exception e) {
        if (!(e instanceof AuctionTransactions.Rejected)) logError("running an admin command", e);
        sync(() -> messages.send(sender, "admin.failed", "reason",
                e instanceof AuctionTransactions.Rejected r ? reason(r) : String.valueOf(e.getMessage())));
    }

    public void recoveryCommand(org.bukkit.command.CommandSender sender, String[] args) {
        // Resolve only from console, with an explicit decision and confirmation. The store also
        // refuses operations whose originating process is still heartbeating.
        if (args.length > 1 && args[1].equalsIgnoreCase("resolve")) {
            if (!(sender instanceof org.bukkit.command.ConsoleCommandSender) || args.length != 5
                    || !Set.of("applied", "not-applied").contains(args[3]) || !args[4].equals("confirm")) {
                messages.send(sender, "recovery.resolve-usage"); return;
            }
            UUID id;
            try { id = UUID.fromString(args[2]); } catch (IllegalArgumentException e) { messages.send(sender, "recovery.invalid-id"); return; }
            async(() -> {
                try {
                    boolean applied = args[3].equals("applied");
                    // Recovery may finish it meanwhile: only the call that finished it announces the sale.
                    boolean finished = transactions.resolve(id, applied, sender.getName());
                    sync(() -> messages.send(sender, "recovery.reconciled", "operation", id.toString()));
                    if (applied && finished) {
                        try { concluded(transactions.get(id)); }
                        catch (Exception e) { logError("announcing a sale resolved from the console", e); }
                    }
                }
                catch (Exception e) { sync(() -> messages.send(sender, "recovery.refused", "reason",
                        e instanceof AuctionTransactions.Rejected r ? reason(r) : String.valueOf(e.getMessage()))); }
            });
            return;
        }
        int page;
        try { page = args.length == 1 ? 1 : Integer.parseInt(args[1]); if (page < 1 || page > 1_000_000) throw new NumberFormatException(); }
        catch (NumberFormatException e) { messages.send(sender, "recovery.usage"); return; }
        async(() -> {
            try {
                List<String[]> lines = new ArrayList<>();
                for (var o : transactions.pending(50, (page - 1) * 50)) lines.add(new String[] {
                        "id", String.valueOf(o.id()), "kind", String.valueOf(o.kind()), "state", String.valueOf(o.state()),
                        "player", String.valueOf(o.player()), "amount", String.valueOf(o.charge()), "currency", o.currency(),
                        "listing", String.valueOf(o.listing()), "collection", String.valueOf(o.collection()),
                        "origin", String.valueOf(o.worker()), "updated", String.valueOf(java.time.Instant.ofEpochMilli(o.updated()))});
                sync(() -> {
                    messages.send(sender, "recovery.header", "page", String.valueOf(page), "count", String.valueOf(lines.size()));
                    lines.forEach(values -> messages.send(sender, "recovery.entry", values));
                });
            } catch (Exception e) { logError("listing recovery operations", e); }
        });
    }
    public void refreshActiveCount() { async(() -> { try { activeCache = db.countActive(); } catch (Exception e) { logError("counting auctions", e); } }); }
    public int activeCache() { return activeCache; }
    // VARCHAR(256) in the listings and events tables; MySQL rejects longer.
    static final int MAX_NAME_LENGTH = 256;

    private String displayNameOf(ItemStack item) {
        if (item.hasItemMeta() && item.getItemMeta().hasDisplayName()) return truncate(Text.plain(item.getItemMeta().displayName()));
        // An item named by its item_name component (custom items from other plugins) has no display name.
        if (item.hasItemMeta() && item.getItemMeta().hasItemName()) return truncate(Text.plain(item.getItemMeta().itemName()));
        String name = item.getType().name().toLowerCase(Locale.ROOT).replace('_', ' ');
        return Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }
    static String truncate(String name) {
        if (name.codePointCount(0, name.length()) <= MAX_NAME_LENGTH) return name;
        return name.substring(0, name.offsetByCodePoints(0, MAX_NAME_LENGTH - 1)) + "…";
    }
}
