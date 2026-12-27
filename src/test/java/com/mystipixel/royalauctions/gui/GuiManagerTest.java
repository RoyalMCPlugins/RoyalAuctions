package com.mystipixel.royalauctions.gui;

import com.mystipixel.royalauctions.api.AuctionMenus;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.ServicesManager;
import com.mystipixel.royalauctions.api.AuctionCurrency;
import com.mystipixel.royalauctions.config.PluginConfig;
import com.mystipixel.royalauctions.currency.Currencies;
import com.mystipixel.royalauctions.data.AuctionDatabase;
import com.mystipixel.royalauctions.data.Listing;
import com.mystipixel.royalauctions.data.ListingType;
import com.mystipixel.royalauctions.message.MessageManager;
import com.mystipixel.royalauctions.service.AuctionService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import java.util.List;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class GuiManagerTest {

    private Player viewing(InventoryHolder holder) {
        Inventory top = mock(Inventory.class);
        when(top.getHolder()).thenReturn(holder);
        InventoryView view = mock(InventoryView.class);
        when(view.getTopInventory()).thenReturn(top);
        Player player = mock(Player.class);
        when(player.getOpenInventory()).thenReturn(view);
        return player;
    }

    @Test void closeMenusClosesOnlyAuctionMenus() {
        Player inMenu = viewing(mock(AuctionGui.class));
        Player inChest = viewing(mock(InventoryHolder.class));
        Player inOwnInventory = viewing(null);
        GuiManager manager = new GuiManager(null, null, null, null, null, null, null, null, null, null);
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(inMenu, inChest, inOwnInventory));
            manager.closeMenus();
        }
        verify(inMenu).closeInventory();
        verify(inChest, never()).closeInventory();
        verify(inOwnInventory, never()).closeInventory();
    }

    // Navigation tickets restart after a quit, so the first menu after a relog can carry the same
    // ticket as a load still running for the old session.
    @SuppressWarnings("unchecked")
    @Test void aLoadFromBeforeARelogDoesNotOpenAMenu() {
        UUID id = UUID.randomUUID();
        Player held = mock(Player.class), rejoined = mock(Player.class);
        when(held.getUniqueId()).thenReturn(id); when(held.isOnline()).thenReturn(true);
        when(rejoined.getUniqueId()).thenReturn(id); when(rejoined.isOnline()).thenReturn(true);
        AuctionService service = mock(AuctionService.class);
        when(service.allowed(any(), any())).thenReturn(true);
        when(service.ready(any())).thenReturn(true);
        GuiManager manager = new GuiManager(null, service, null, null, null, null, null, null, null, null);
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getServicesManager).thenReturn(mock(ServicesManager.class));
            bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(held);
            manager.openBids(held);
            manager.handleQuit(held);
            bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(rejoined);
            manager.openBids(rejoined);
            ArgumentCaptor<Consumer<List<Listing>>> loads = ArgumentCaptor.forClass(Consumer.class);
            verify(service, times(2)).loadBidListings(eq(id), loads.capture());
            loads.getAllValues().get(0).accept(List.of());
        }
        verify(held, never()).openInventory(any(org.bukkit.inventory.Inventory.class));
    }

    @SuppressWarnings("unchecked")
    @Test void aSellerFromAnotherServerIsLookedUpInTheDatabase() {
        UUID id = UUID.randomUUID(), sellerId = UUID.randomUUID();
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(id); when(player.isOnline()).thenReturn(true);
        AuctionService service = mock(AuctionService.class);
        when(service.ready(any())).thenReturn(true);
        MessageManager messages = mock(MessageManager.class);
        GuiManager manager = new GuiManager(null, service, null, null, null, messages, null, null, null, null);
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getServicesManager).thenReturn(mock(ServicesManager.class));
            bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(player);
            ArgumentCaptor<Consumer<AuctionDatabase.KnownPlayer>> found = ArgumentCaptor.forClass(Consumer.class);
            manager.openSeller(player, "qta");
            manager.openSeller(player, "nobody");
            manager.openSeller(player, "qta");
            verify(service, times(3)).findSeller(any(), found.capture());
            var seller = new AuctionDatabase.KnownPlayer(sellerId, "QtA");
            found.getAllValues().get(0).accept(seller);
            verify(service, never()).loadSellerListings(any(), any());
            found.getAllValues().get(2).accept(seller);
            verify(service).loadSellerListings(eq(sellerId), any());
            manager.openSeller(player, "nobody");
            verify(service, times(4)).findSeller(any(), found.capture());
            found.getValue().accept(null);
            verify(messages).send(player, "general.no-such-seller", "player", "nobody");
        }
    }

    // Another plugin's menus (AuctionMenus) replace a chest menu only when they accept the player.
    @Test void anotherPluginsMenusOpenInsteadWhenTheyAccept() {
        UUID id = UUID.randomUUID();
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(id);
        AuctionService service = mock(AuctionService.class);
        when(service.allowed(any(), any())).thenReturn(true);
        when(service.ready(any())).thenReturn(true);
        AuctionMenus menus = mock(AuctionMenus.class);
        ServicesManager services = mock(ServicesManager.class);
        when(services.load(AuctionMenus.class)).thenReturn(menus);
        GuiManager manager = new GuiManager(null, service, null, null, null, null, null, null, null, null);
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            when(menus.bids(player)).thenReturn(true);
            manager.openBids(player);
            verify(service, never()).loadBidListings(any(), any());
            when(menus.bids(player)).thenReturn(false);
            manager.openBids(player);
            verify(service).loadBidListings(eq(id), any());
        }
    }

    @Test void chestMenuOpensWhenAnotherPluginsMenusThrow() {
        UUID id = UUID.randomUUID();
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(id);
        AuctionService service = mock(AuctionService.class);
        when(service.allowed(any(), any())).thenReturn(true);
        when(service.ready(any())).thenReturn(true);
        AuctionMenus menus = mock(AuctionMenus.class);
        when(menus.bids(player)).thenThrow(new IllegalStateException("broken menu"));
        ServicesManager services = mock(ServicesManager.class);
        when(services.load(AuctionMenus.class)).thenReturn(menus);
        GuiManager manager = new GuiManager(null, service, null, null, null, null, null, null, null, null);
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            manager.openBids(player);
            verify(service).loadBidListings(eq(id), any());
        }
    }

    private record QuickSell(GuiManager manager, AuctionService service, MessageManager messages, Player player, ItemStack item, PluginConfig config) { }

    private QuickSell quickSellSetup() {
        ItemStack item = mock(ItemStack.class);
        when(item.clone()).thenReturn(item);
        PlayerInventory inventory = mock(PlayerInventory.class);
        when(inventory.getHeldItemSlot()).thenReturn(3);
        when(inventory.getItem(3)).thenReturn(item);
        Player player = mock(Player.class);
        when(player.getInventory()).thenReturn(inventory);
        when(player.hasPermission("royalauctions.sell")).thenReturn(true);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        PluginConfig config = mock(PluginConfig.class);
        when(config.defaultDurationHours()).thenReturn(6);
        when(config.durationMillisFor(6)).thenReturn(21_600_000L);
        Currencies currencies = mock(Currencies.class);
        when(currencies.offers(AuctionCurrency.MONEY)).thenReturn(true);
        when(currencies.scale(AuctionCurrency.MONEY)).thenReturn(OptionalInt.of(2));
        AuctionService service = mock(AuctionService.class);
        when(service.allowed(any(), any())).thenReturn(true);
        when(service.ready(any())).thenReturn(true);
        MessageManager messages = mock(MessageManager.class);
        GuiManager manager = new GuiManager(null, service, config, null, null, messages, null, currencies, null, null);
        return new QuickSell(manager, service, messages, player, item, config);
    }

    @SuppressWarnings("unchecked")
    @Test void quickSellListsTheHeldStackAtAFixedMoneyPrice() {
        QuickSell q = quickSellSetup();
        UUID collection = UUID.randomUUID();
        q.manager().quickSell(q.player(), "1k");
        ArgumentCaptor<Consumer<UUID>> captured = ArgumentCaptor.forClass(Consumer.class);
        verify(q.service()).capture(eq(q.player()), eq(3), eq(q.item()), captured.capture());
        captured.getValue().accept(collection);
        verify(q.service()).createListing(eq(q.player()), eq(collection), eq(q.item()), eq(1000.0), eq(ListingType.BIN),
                eq(21_600_000L), eq(AuctionCurrency.MONEY), anyDouble(), any(), any());
    }

    @SuppressWarnings("unchecked")
    @Test void aRefusedQuickSellGivesTheItemBack() {
        QuickSell q = quickSellSetup();
        UUID collection = UUID.randomUUID();
        q.manager().quickSell(q.player(), "50");
        ArgumentCaptor<Consumer<UUID>> captured = ArgumentCaptor.forClass(Consumer.class);
        verify(q.service()).capture(any(), anyInt(), any(), captured.capture());
        captured.getValue().accept(collection);
        ArgumentCaptor<Consumer<Boolean>> listed = ArgumentCaptor.forClass(Consumer.class);
        verify(q.service()).createListing(any(), any(), any(), anyDouble(), any(), anyLong(), any(), anyDouble(), any(), listed.capture());
        listed.getValue().accept(false);
        verify(q.service()).deliver(eq(q.player()), eq(collection), any());
    }

    @SuppressWarnings("unchecked")
    @Test void aSecondQuickSellWaitsForTheFirst() {
        QuickSell q = quickSellSetup();
        q.manager().quickSell(q.player(), "50");
        q.manager().quickSell(q.player(), "50");
        ArgumentCaptor<Consumer<UUID>> captured = ArgumentCaptor.forClass(Consumer.class);
        verify(q.service(), times(1)).capture(any(), anyInt(), any(), captured.capture());
        captured.getValue().accept(null);
        q.manager().quickSell(q.player(), "50");
        verify(q.service(), times(2)).capture(any(), anyInt(), any(), any());
    }

    @Test void aQuickSellThatThrowsDoesNotBlockTheNext() {
        QuickSell q = quickSellSetup();
        doThrow(new IllegalStateException("boom")).doNothing().when(q.service()).capture(any(), anyInt(), any(), any());
        assertThrows(IllegalStateException.class, () -> q.manager().quickSell(q.player(), "50"));
        q.manager().quickSell(q.player(), "50");
        verify(q.service(), times(2)).capture(any(), anyInt(), any(), any());
    }

    @Test void quickSellRefusesAnUnreadablePriceBeforeTakingTheItem() {
        QuickSell q = quickSellSetup();
        q.manager().quickSell(q.player(), "free");
        verify(q.messages()).send(q.player(), "sell.usage");
        verify(q.service(), never()).capture(any(), anyInt(), any(), any());
    }

    @Test void shorthandAmountsAreExact() {
        assertEquals(1001d, GuiManager.parsePositive("1.001k"));
        assertEquals(2_010_000d, GuiManager.parsePositive("2.01m"));
        assertEquals(1500d, GuiManager.parsePositive("1,500"));
        assertNull(GuiManager.parsePositive("k"));
        assertNull(GuiManager.parsePositive("0"));
        assertNull(GuiManager.parsePositive("NaN"));
        assertNull(GuiManager.parsePositive("1e999999999k"));
        assertNull(GuiManager.parsePositive("1e-999999999"));
    }

    @Test void quickSellRefusesAnUntradeableItemBeforeTakingIt() {
        QuickSell q = quickSellSetup();
        when(q.config().isUntradeable(q.item())).thenReturn(true);
        q.manager().quickSell(q.player(), "50");
        verify(q.messages()).send(q.player(), "sell.untradeable");
        verify(q.service(), never()).capture(any(), anyInt(), any(), any());
    }

    @SuppressWarnings("unchecked")
    @Test void theCreateScreenRefusesAnUntradeableItem() throws ReflectiveOperationException {
        QuickSell q = quickSellSetup();
        var field = GuiManager.class.getDeclaredField("createSessions");
        field.setAccessible(true);
        CreateSession session = new CreateSession(6, ListingType.BIN, AuctionCurrency.MONEY);
        ((java.util.Map<UUID, CreateSession>) field.get(q.manager())).put(q.player().getUniqueId(), session);
        when(q.config().isUntradeable(q.item())).thenReturn(true);
        q.manager().captureCreateItem(q.player(), 3, q.item());
        verify(q.messages()).send(q.player(), "sell.untradeable");
        verify(q.service(), never()).capture(any(), anyInt(), any(), any());
        org.junit.jupiter.api.Assertions.assertFalse(session.busy());
        when(q.config().isUntradeable(q.item())).thenReturn(false);
        q.manager().captureCreateItem(q.player(), 3, q.item());
        verify(q.service()).capture(eq(q.player()), eq(3), eq(q.item()), any());
    }

    @SuppressWarnings("unchecked")
    private CreateSession openCreate(QuickSell q) throws ReflectiveOperationException {
        var field = GuiManager.class.getDeclaredField("createSessions");
        field.setAccessible(true);
        CreateSession session = new CreateSession(6, ListingType.BIN, AuctionCurrency.MONEY);
        ((java.util.Map<UUID, CreateSession>) field.get(q.manager())).put(q.player().getUniqueId(), session);
        return session;
    }

    // RoyalJoin cancels the click itself, so captureCreateItem never runs; the player still hears why
    @Test void aRefusedCreateClickOnAnUntradeableItemExplainsWhy() throws ReflectiveOperationException {
        QuickSell q = quickSellSetup();
        openCreate(q);
        when(q.config().isUntradeable(q.item())).thenReturn(true);
        q.manager().explainRefusedCreateItem(q.player(), q.item());
        verify(q.messages()).send(q.player(), "sell.untradeable");
        verify(q.service(), never()).capture(any(), anyInt(), any(), any());
    }

    @Test void aRefusedCreateClickOnAnOrdinaryItemStaysSilent() throws ReflectiveOperationException {
        QuickSell q = quickSellSetup();
        openCreate(q);
        when(q.config().isUntradeable(q.item())).thenReturn(false);
        q.manager().explainRefusedCreateItem(q.player(), q.item());
        verify(q.messages(), never()).send(any(org.bukkit.command.CommandSender.class), anyString());
        verify(q.service(), never()).capture(any(), anyInt(), any(), any());
    }

    @Test void aRefusedClickWithNoCreateScreenOpenStaysSilent() {
        QuickSell q = quickSellSetup();
        when(q.config().isUntradeable(q.item())).thenReturn(true);
        q.manager().explainRefusedCreateItem(q.player(), q.item());
        verify(q.messages(), never()).send(any(org.bukkit.command.CommandSender.class), anyString());
    }
}
