package com.mystipixel.royalauctions;

import com.mystipixel.royalauctions.api.AuctionCurrency;
import com.mystipixel.royalauctions.category.Category;
import com.mystipixel.royalauctions.category.CategoryManager;
import com.mystipixel.royalauctions.command.AuctionCommand;
import com.mystipixel.royalauctions.config.PluginConfig;
import com.mystipixel.royalauctions.currency.Currencies;
import com.mystipixel.royalauctions.data.AuctionDatabase;
import com.mystipixel.royalauctions.gui.AuctionGuiListener;
import com.mystipixel.royalauctions.gui.BrowseGui;
import com.mystipixel.royalauctions.gui.GuiManager;
import com.mystipixel.royalauctions.gui.TextInput;
import com.mystipixel.royalauctions.gui.menu.MenuManager;
import com.mystipixel.royalauctions.hooks.AuctionPlaceholderExpansion;
import com.mystipixel.royalauctions.hooks.EcoHook;
import com.mystipixel.royalauctions.hooks.LevelsHook;
import com.mystipixel.royalauctions.hooks.LibreforgeTriggers;
import com.mystipixel.royalauctions.hooks.VaultHook;
import com.mystipixel.royalauctions.message.MessageManager;
import com.mystipixel.royalauctions.search.SearchTerms;
import com.mystipixel.royalauctions.service.AuctionService;
import com.mystipixel.royalauctions.service.OfflineEventNotifier;
import com.mystipixel.royalauctions.service.Workers;
import com.mystipixel.royalauctions.util.CommandAlias;
import com.mystipixel.royalcommon.storage.DuplicateServerCheck;
import com.mystipixel.royalcommon.config.MissingKeys;
import com.mystipixel.royalcommon.storage.ServerId;
import net.milkbowl.vault.economy.Economy;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.ServiceRegisterEvent;
import org.bukkit.event.server.ServiceUnregisterEvent;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.ServicePriority;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.enchantments.Enchantment;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.Objects;

import com.mystipixel.royalauctions.command.ProfileAdmin;
import com.mystipixel.royalauctions.hooks.SkyblockProfiles;
import com.mystipixel.royalauctions.service.InOrder;
import com.mystipixel.royalcommon.hooks.MayorsModifiers;
import com.mystipixel.royalcommon.hooks.SkyblockSave;
import com.mystipixel.royalcommon.config.BadYamlException;
import com.mystipixel.royalcommon.config.ConfigFile;
import com.mystipixel.royalcommon.util.Startup;
import org.bstats.bukkit.Metrics;
import org.bstats.charts.SimplePie;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.logging.Level;

public final class RoyalAuctionsPlugin extends JavaPlugin {

    // bStats project id: names this plugin, not the server, so it is not configurable.
    private static final int BSTATS_PLUGIN_ID = 32735;
    // How long shutdown waits for in-flight exchanges before leaving them to /ah recovery.
    private static final long SHUTDOWN_WAIT_MILLIS = 10_000L;

    private PluginConfig config;
    private MessageManager messages;
    private VaultHook vault;
    private Currencies currencies;
    private CategoryManager categories;
    private com.mystipixel.royalauctions.hooks.RarityRegistry rarities;
    private com.mystipixel.royalauctions.tier.TierManager tiers;
    private AuctionDatabase database;
    private AuctionService service;
    private MenuManager menus;
    private GuiManager guiManager;
    private TextInput textInput;
    private Workers workers;
    private SkyblockProfiles profiles;
    private OfflineEventNotifier notifier;

    private BukkitTask expiryTask;
    private BukkitTask recoveryTask;
    private BukkitTask pruneTask;
    private BukkitTask menuTask;
    // longer than the daily period, so the server that pruned last keeps the job; another takes it over a day
    // after that server stops
    private static final long SERVER_ID_CHECK_TICKS = 30 * 20L;
    private static final Duration PRUNE_LEASE = Duration.ofHours(25);
    private BukkitTask eventPollTask;
    private String serverId;
    private AuctionPlaceholderExpansion placeholderExpansion;
    private boolean fullyEnabled;

    private final ConfigFile configFile = ConfigFile.of(this, "config.yml").build();
    private String configProblem;

    /** The copy in use: the last config.yml that parsed. */
    @Override
    public FileConfiguration getConfig() {
        return configFile.yaml();
    }

    @Override
    public void reloadConfig() {
        configProblem = configFile.reload().problem();
    }

    @Override
    public void onEnable() {
        try {
            configFile.load();
            addNewSettings();
        } catch (BadYamlException e) {
            // never on the shipped defaults instead: those would open an empty SQLite auction house beside a MySQL one
            Startup.fail(this, "Could not read the configuration", e);
            return;
        }
        this.messages = new MessageManager(this);
        this.config = new PluginConfig(this);
        validateConfig();
        this.vault = new VaultHook();

        EcoHook eco = new EcoHook();
        if (eco.isPresent()) {
            getLogger().info("eco detected - custom item categories enabled.");
        }
        // Menu templates resolve their item lookups through eco, so this must be set before they load.
        com.mystipixel.royalauctions.gui.menu.MenuTemplate.EcoHookHolder.set(eco);
        this.categories = new CategoryManager(eco, getLogger());
        this.categories.load(config.categoriesSection(), config.categoryOptionsSection());

        // Tiers are eco's rarities. EcoItems' rarities/ folder is the suite-wide registry (a rarity's
        // items: list can claim items from any eco plugin), so it is the single source of truth.
        this.rarities = new com.mystipixel.royalauctions.hooks.RarityRegistry(
                getDataFolder().getParentFile(), getLogger());
        this.tiers = new com.mystipixel.royalauctions.tier.TierManager(eco, rarities, getLogger());
        this.tiers.load(config.tiersSection());

        this.database = new AuctionDatabase(getDataFolder(), config.storageSection(), getLogger());
        try {
            serverId = ServerId.resolve(config.storageSection().getString("server-id", ""), getDataFolder().toPath());
        } catch (IOException | IllegalArgumentException e) {
            getLogger().log(Level.SEVERE, "Could not work out this server's id (storage.server-id), disabling RoyalAuctions.", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        try {
            database.init();
        } catch (Exception e) {
            getLogger().log(Level.SEVERE, "Failed to initialise storage, disabling RoyalAuctions.", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        // not in finishEnable: libreforge must know the triggers before it reads the configs that use them
        LibreforgeTriggers triggers = new LibreforgeTriggers(getLogger(), categories::keyOf,
                (player, profile) -> service != null && service.isOn(player, profile));
        getServer().getPluginManager().registerEvents(triggers, this);
        triggers.registerIfEnabled(getServer().getPluginManager().getPlugin(LibreforgeTriggers.LIBREFORGE));

        // The economy provider is a separate plugin and may register after we enable, so wait for it
        // rather than disabling over load order. The listener also follows later provider changes.
        getServer().getPluginManager().registerEvents(new EconomyWaiter(), this);
        if (vault.setup()) {
            finishEnable();
        } else {
            getLogger().warning("No Vault economy provider found yet. RoyalAuctions is waiting for one to"
                    + " register (install an economy plugin, e.g. EssentialsX). /ah is unavailable until then.");
            // In case the provider registered before the listener was active.
            getServer().getScheduler().runTaskLater(this, this::tryLateEnable, 100L);
        }
    }

    // Everything that needs a working economy. Idempotent: runs once, whenever the provider shows up.
    private void finishEnable() {
        if (fullyEnabled) {
            return;
        }
        fullyEnabled = true;

        com.mystipixel.royalauctions.hooks.EconGuardHook econGuard =
                new com.mystipixel.royalauctions.hooks.EconGuardHook(getLogger());
        if (econGuard.isPresent()) {
            getLogger().info("EconGuard detected - auction money movements will be reported to the central audit core"
                    + (econGuard.hasVeto()
                    ? "; flagged players can't bid or buy when EconGuard's enforcement.block-flagged-trades is on."
                    : "; this EconGuard predates the pre-trade veto, so nothing is blocked."));
        }
        this.currencies = new Currencies(vault, config, messages, getLogger());
        refreshCurrencies(null);
        // At least two, so a long job (enchantment backfill, language files) cannot hold up exchanges on SQLite.
        this.workers = new Workers(this, Math.max(2, database.poolSize()));
        try {
            this.service = new AuctionService(this, database, vault, currencies, config, categories, tiers, messages, econGuard, workers);
        } catch (RuntimeException e) {
            getLogger().log(Level.SEVERE, "Cannot load payment records safely; disabling RoyalAuctions", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        MayorsModifiers mayors = new MayorsModifiers(getLogger());
        service.feeModifier(player -> mayors.multiplier(player, "auction_fee"));
        service.taxModifier(player -> mayors.multiplier(player, "auction_tax"));
        if (getServer().getPluginManager().getPlugin("RoyalMayors") != null) {
            getLogger().info("RoyalMayors detected: mayor perks can change listing fees, within "
                    + config.feeMayorMin() + " to " + config.feeMayorMax() + " of the configured fee"
                    + (config.taxEnabled() ? ", and the sale tax, within " + config.taxMayorMin() + " to "
                    + config.taxMayorMax() : "") + ".");
        }
        service.levels(new LevelsHook(getLogger())::level);
        SkyblockSave skyblockSave = new SkyblockSave(getLogger());
        service.saver(player -> {
            // a running RoyalSkyblock too old to confirm a save answers false after starting one
            boolean cannotTell = skyblockSave.isActive() && !skyblockSave.canConfirm();
            return skyblockSave.saveNowAsync(player.getUniqueId()).thenApply(saved -> saved || cannotTell);
        });
        // economies that keep their data in eco are saved with the profile; does nothing without RoyalSkyblock
        service.balanceSaver(skyblockSave::saveNow);
        var stats = new com.mystipixel.royalauctions.service.PlayerStats(service);
        this.profiles = new SkyblockProfiles(this, new SkyblockProfiles.Handler() {
            @Override
            public String waitReason(Player player) {
                return service.busy(player.getUniqueId()) ? messages.text("exchange.finish-first") : null;
            }

            @Override
            public void leaving(Player player) {
                guiManager.leaveProfile(player);
            }

            @Override
            public void entered(Player player, boolean join) {
                stats.forget(player.getUniqueId());
                notifier.entered(player.getUniqueId(), join);
            }

            @Override
            public void oldDataWaits(Player player) {
                messages.send(player, "collection.old-waits");
            }
        });
        service.profiles(profiles);
        this.menus = new MenuManager(this);
        warnAboutHiddenCategories();
        this.textInput = new TextInput(this, messages);
        getServer().getPluginManager().registerEvents(textInput, this);
        this.guiManager = new GuiManager(this, service, config, categories, tiers, messages, vault, currencies, menus, textInput);
        loadSearchTerms();
        getServer().getPluginManager().registerEvents(new AuctionGuiListener(guiManager), this);
        this.notifier = new OfflineEventNotifier(this, database, messages, currencies, config, workers, profiles);
        service.eventNotifier(notifier::notifyOnline);
        try {
            // everything the callbacks use exists by now, and nothing below runs without knowing whose things are whose
            profiles.start(database.tx(), database.transactions(), new InOrder(workers::async), workers::sync, serverId);
        } catch (SQLException | IOException | RuntimeException e) {
            getLogger().log(Level.SEVERE, "Can't tell which auctions belong to which profile; disabling RoyalAuctions", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        // For plugins drawing their own menus (AuctionMenus); Bukkit unregisters it on disable.
        getServer().getServicesManager().register(com.mystipixel.royalauctions.api.AuctionHouse.class,
                new com.mystipixel.royalauctions.gui.AuctionHouseApi(guiManager), this, ServicePriority.Normal);
        getServer().getPluginManager().registerEvents(profiles, this);
        getServer().getPluginManager().registerEvents(notifier, this);
        // Bukkit cancels this main-thread task on disable. No async Vault calls.
        getServer().getScheduler().runTaskTimer(this, service::retryPayments, 600L, 600L);
        service.lease(database.lease(serverId));
        if (database.type() == AuctionDatabase.Type.MYSQL) {
            // a sale or outbid on another server leaves its notice in the database for whoever is online here
            long period = 20L * Math.max(1, config.storageSection().getInt("refresh-seconds", 5));
            eventPollTask = getServer().getScheduler().runTaskTimer(this, () -> notifier.pollOnline(
                    getServer().getOnlinePlayers().stream().map(org.bukkit.entity.Player::getUniqueId).toList()), period, period);
            getLogger().info("Sharing the auction database as server " + serverId + ".");
            watchForSameServerId();
        }

        AuctionCommand command = new AuctionCommand(this, guiManager, messages,
                new ProfileAdmin(profiles.scope(), database.transactions(), workers, messages, getLogger()));
        if (getCommand("auctionhouse") != null) {
            getCommand("auctionhouse").setExecutor(command);
            getCommand("auctionhouse").setTabCompleter(command);
            CommandAlias.registerAll(this, getCommand("auctionhouse"), config.commandAliases());
        }

        scheduleExpiryTask();
        schedulePruneTask();
        scheduleMenuRefresh();
        // Timers only enqueue: the work runs on the plugin's own database threads, which shutdown
        // waits for, instead of Bukkit async tasks that could still be running as storage closes.
        recoveryTask = getServer().getScheduler().runTaskTimer(this, () -> {
            var payable = profiles.payable(); // read here: it asks about online players
            workers.async(() -> service.recover(payable));
        }, 1L, 100L);
        service.refreshActiveCount();
        workers.async(() -> {
            try { service.banned().refresh(); }
            catch (java.sql.SQLException e) { getLogger().log(Level.WARNING, "Could not read the banned items; trying again with the next sweep", e); }
        });

        // eco plugins register their items in a delayed task, so the audit and category repair wait;
        // run earlier, custom items would be filed by base material.
        getServer().getScheduler().runTaskLater(this, () -> {
            categories.auditCustomItems();
            service.repairAllCategories();
            service.backfillEnchantmentIndex();
            service.backfillPriceKeys();
        }, 100L);

        if (getServer().getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            getServer().getPluginManager().registerEvents(new Listener() {
                @EventHandler
                public void onQuit(org.bukkit.event.player.PlayerQuitEvent event) {
                    stats.forget(event.getPlayer().getUniqueId());
                }
            }, this);
            this.placeholderExpansion = new AuctionPlaceholderExpansion(
                    service, stats, config, vault, getPluginMeta().getVersion());
            placeholderExpansion.register();
            getLogger().info("Registered PlaceholderAPI expansion.");
        }

        setupMetrics();
        getLogger().info("RoyalAuctions enabled.");
    }

    private void tryLateEnable() {
        if (fullyEnabled) {
            return;
        }
        if (vault.setup()) {
            finishEnable();
        } else {
            getLogger().severe("Still no Vault economy provider after waiting. Install an economy plugin"
                    + " (e.g. EssentialsX) and restart. RoyalAuctions is loaded but inactive.");
        }
    }

    // Main thread. leaving: a registration being removed, in case it is still listed while its event runs.
    private void refreshCurrencies(RegisteredServiceProvider<?> leaving) {
        List<AuctionCurrency> providers = new ArrayList<>();
        for (RegisteredServiceProvider<AuctionCurrency> registration
                : getServer().getServicesManager().getRegistrations(AuctionCurrency.class)) {
            if (registration != leaving) {
                providers.add(registration.getProvider());
            }
        }
        currencies.refresh(providers);
    }

    // Completes a late startup, then follows Vault's choice of provider so a higher-priority one
    // registering later (e.g. an EcoBits currency) is not ignored. Also follows auction currency providers.
    private final class EconomyWaiter implements Listener {
        @EventHandler
        public void onServiceRegister(ServiceRegisterEvent event) {
            if (event.getProvider().getService() == AuctionCurrency.class) {
                if (fullyEnabled) onMain(() -> refreshCurrencies(null));
                return;
            }
            if (event.getProvider().getService() != Economy.class) {
                return;
            }
            if (!fullyEnabled) {
                if (vault.setup()) {
                    getLogger().info("Vault economy provider detected. Finishing RoyalAuctions startup.");
                    finishEnable();
                }
                return;
            }
            refreshEconomy();
        }

        @EventHandler
        public void onServiceUnregister(ServiceUnregisterEvent event) {
            if (fullyEnabled && event.getProvider().getService() == AuctionCurrency.class) {
                RegisteredServiceProvider<?> leaving = event.getProvider();
                onMain(() -> refreshCurrencies(leaving));
            } else if (fullyEnabled && event.getProvider().getService() == Economy.class) {
                refreshEconomy();
            }
        }

        private void refreshEconomy() {
            String before = vault.providerName();
            if (vault.setup() && !Objects.equals(before, vault.providerName())) {
                getLogger().info("Vault economy provider changed from " + before + " to "
                        + vault.providerName() + "; auctions now use it.");
                refreshCurrencies(null); // money's scale comes from the provider
            }
        }

        // A provider may register from its own thread; the currency list is only changed on main.
        private void onMain(Runnable task) {
            if (getServer().isPrimaryThread()) task.run();
            else getServer().getScheduler().runTask(RoyalAuctionsPlugin.this, task);
        }
    }

    @Override
    public void onDisable() {
        // First, so nothing below can be answered by a prompt callback reopening a menu.
        if (textInput != null) textInput.shutdown();
        if (expiryTask != null) {
            expiryTask.cancel();
        }
        if (pruneTask != null) {
            pruneTask.cancel();
        }
        if (menuTask != null) menuTask.cancel();
        if (recoveryTask != null) recoveryTask.cancel();
        if (eventPollTask != null) eventPollTask.cancel();
        // Finish (or durably decline) every in-flight exchange before storage closes.
        if (profiles != null) profiles.stop();
        if (service != null) service.finishSaves();
        if (workers != null) workers.shutdown(SHUTDOWN_WAIT_MILLIS);
        if (service != null) service.releaseLeases();
        // Create-session items are already durable. Do not duplicate pending listings on shutdown.
        if (guiManager != null) guiManager.clearCreateSessions();
        // Last: drained callbacks can reopen menus, and with sessions cleared the close refunds nothing.
        if (guiManager != null) guiManager.closeMenus();
        if (placeholderExpansion != null) {
            placeholderExpansion.unregister();
        }
        if (database != null) {
            database.close();
        }
    }

    // currencies and tier icons are the server's own lists
    private void addNewSettings() {
        MissingKeys missing = MissingKeys.in(configFile).keepAsIs("currencies").leaveOut("tiers.icons");
        if (getConfig().isSet("expiry-sweep-minutes")) {
            missing.leaveOut("expiry-sweep-seconds");   // it would replace the interval the server set
        }
        missing.applyAndLog();
    }

    // A copied server folder brings its server-id.txt along, and both servers would then hold the same leases.
    private void watchForSameServerId() {
        DuplicateServerCheck check = database.duplicateServerCheck(serverId);
        getServer().getScheduler().runTaskTimer(this, () -> workers.async(() -> {
            try {
                check.beat();
            } catch (SQLException e) {
                getLogger().log(Level.WARNING, "Could not check for a second server with this server's id", e);
            }
        }), 20L, SERVER_ID_CHECK_TICKS);
    }

    private void scheduleExpiryTask() {
        if (expiryTask != null) {
            expiryTask.cancel();
        }
        long interval = config.expirySweepTicks();
        this.expiryTask = getServer().getScheduler()
                .runTaskTimer(this, () -> workers.async(service::sweepExpired), interval, interval);
    }

    // Countdowns and bids in open menus. 0 in config leaves menus as they were when opened.
    private void scheduleMenuRefresh() {
        if (menuTask != null) {
            menuTask.cancel();
            menuTask = null;
        }
        long period = config.menuRefreshSeconds() * 20L;
        if (period > 0) {
            this.menuTask = getServer().getScheduler().runTaskTimer(this, guiManager::refreshMenus, period, period);
        }
    }

    // Daily prune, first pass 5 minutes after start. 0 in config keeps everything.
    private void schedulePruneTask() {
        if (pruneTask != null) {
            pruneTask.cancel();
            pruneTask = null;
        }
        if (config.closedRetentionDays() <= 0) {
            return;
        }
        this.pruneTask = getServer().getScheduler().runTaskTimer(this, () -> workers.async(() -> {
            long cutoff = System.currentTimeMillis()
                    - config.closedRetentionDays() * 24L * 60L * 60L * 1000L;
            try {
                if (!service.holdsLease(AuctionService.PRUNE_JOB, PRUNE_LEASE)) {
                    return;
                }
                int removed = database.pruneClosed(cutoff);
                if (removed > 0) {
                    getLogger().info("Pruned " + removed + " closed listing(s) older than "
                            + config.closedRetentionDays() + " days (and their bid history).");
                }
            } catch (Exception e) {
                getLogger().log(Level.WARNING, "Retention prune failed", e);
            }
        }), 20L * 300L, 20L * 60L * 60L * 24L);
    }

    /**
     * Reload config, messages and categories. Storage-backend changes still need a restart.
     *
     * @return what is wrong with each file that doesn't parse and so kept its values from before; empty when none
     */
    public List<String> reloadEverything() {
        configProblem = null;
        config.reload();
        validateConfig();
        List<String> problems = new ArrayList<>();
        if (configProblem != null) problems.add(configProblem);
        ConfigFile.Reload text = messages.reload();
        if (!text.ok()) problems.add(text.problem());
        categories.load(config.categoriesSection(), config.categoryOptionsSection());
        // Re-read eco's rarities too, so adding a rarity file is picked up by /ah reload.
        this.rarities = new com.mystipixel.royalauctions.hooks.RarityRegistry(
                getDataFolder().getParentFile(), getLogger());
        this.tiers.rebind(rarities);
        this.tiers.load(config.tiersSection());
        if (!fullyEnabled) {
            return problems; // /ah is not registered until then, but keep this safe to call
        }
        menus.reload();
        warnAboutHiddenCategories();
        refreshCurrencies(null);
        loadSearchTerms();
        scheduleExpiryTask();
        schedulePruneTask();
        scheduleMenuRefresh();
        categories.auditCustomItems();
        // Categories may have been renamed: refile listings whose category id no longer exists.
        service.repairAllCategories();
        return problems;
    }

    private void warnAboutHiddenCategories() {
        int slots = menus.browse().slots("category-slots").size();
        List<Category> hidden = BrowseGui.withoutButton(categories.categories(), slots);
        if (!hidden.isEmpty()) {
            getLogger().warning("gui/browse.yml has " + slots + " category-slots for " + categories.categories().size()
                    + " categories, so these have no button in /ah: "
                    + hidden.stream().map(Category::id).collect(Collectors.joining(", "))
                    + ". Add the letter of category-slots to more places in the pattern, or remove categories.");
        }
    }

    // Registry read here on the main thread; the language files are read on a worker.
    private void loadSearchTerms() {
        List<String> enchantments = new ArrayList<>();
        for (Enchantment enchantment : RegistryAccess.registryAccess().getRegistry(RegistryKey.ENCHANTMENT)) {
            enchantments.add(enchantment.getKey().toString());
        }
        File dir = new File(getDataFolder(), "lang");
        workers.async(() -> guiManager.searchTerms().load(SearchTerms.readLanguageFiles(dir, getLogger()), enchantments));
    }

    private void validateConfig() {
        new com.mystipixel.royalauctions.config.ConfigValidator(this, config).validate();
    }

    public PluginConfig pluginConfig() {
        return config;
    }
    // Opting out is done globally in plugins/bStats/config.yml.
    private void setupMetrics() {
        Metrics metrics = new Metrics(this, BSTATS_PLUGIN_ID);
        metrics.addCustomChart(new SimplePie("storage_backend",
                () -> getConfig().getString("storage.type", "SQLITE").toUpperCase(Locale.ROOT)));
        metrics.addCustomChart(new SimplePie("confirm_purchase",
                () -> String.valueOf(getConfig().getBoolean("confirmations.purchase", true))));
        metrics.addCustomChart(new SimplePie("eco_items_hooked",
                () -> String.valueOf(getServer().getPluginManager().isPluginEnabled("EcoItems"))));
    }

}
