package com.mystipixel.royalauctions.message;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TranslatableComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

// Placeholder values are text, never formatting or further placeholders.
class MessageManagerTest {
    @TempDir Path folder;

    private MessageManager manager() throws Exception {
        Files.writeString(folder.resolve("messages.yml"), "prefix: '&6[AH] '\n"
                + "sold: '{prefix}&e{item} &7sold for &a{amount}'\n");
        return new MessageManager(plugin());
    }

    private JavaPlugin plugin() {
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getDataFolder()).thenReturn(folder.toFile());
        when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));
        return plugin;
    }

    private static boolean anyGreen(Component component) {
        if (NamedTextColor.GREEN.equals(component.color()) && component instanceof net.kyori.adventure.text.TextComponent t
                && t.content().contains("Staff")) return true;
        return component.children().stream().anyMatch(MessageManagerTest::anyGreen);
    }

    @Test void itemNamesCannotInjectFormattingOrPlaceholders() throws Exception {
        Component message = manager().component("sold", MessageManager.map(
                "item", "&a[Staff] {amount}", "amount", "5 coins"));
        String plain = PlainTextComponentSerializer.plainText().serialize(message);
        assertEquals("[AH] &a[Staff] {amount} sold for 5 coins", plain);
        assertFalse(anyGreen(message), "the item name must keep the template's colour, not its own codes");
    }

    @Test void unknownPlaceholdersAreLeftAsWritten() throws Exception {
        String plain = PlainTextComponentSerializer.plainText().serialize(
                manager().component("sold", MessageManager.map("amount", "5")));
        assertEquals("[AH] {item} sold for 5", plain);
    }

    private static boolean hasTranslation(Component component, String key) {
        if (component instanceof TranslatableComponent t && t.key().equals(key)) return true;
        return component.children().stream().anyMatch(child -> hasTranslation(child, key));
    }

    @Test void itemComponentsStayTranslatable() throws Exception {
        Component message = manager().component("sold", MessageManager.map("amount", "5 coins"),
                Component.translatable("item.minecraft.diamond_helmet"));
        assertTrue(hasTranslation(message, "item.minecraft.diamond_helmet"), "the client translates the item name");
        assertTrue(PlainTextComponentSerializer.plainText().serialize(message).endsWith(" sold for 5 coins"));
    }

    @Test void aBrokenFileKeepsTheLastGoodText() throws Exception {
        MessageManager messages = manager();
        Files.writeString(folder.resolve("messages.yml"), "prefix: 'x'\n\tsold: broken\n");
        assertFalse(messages.reload().ok());
        assertEquals("&6[AH] ", messages.optional("prefix"));
        JavaPlugin plugin = plugin();
        when(plugin.getResource("messages.yml")).thenAnswer(i -> new java.io.ByteArrayInputStream("prefix: shipped".getBytes()));
        MessageManager started = new MessageManager(plugin);
        assertFalse(started.reload().ok());
        assertEquals("shipped", started.optional("prefix"), "a broken file at startup uses the shipped text");
    }
}
