package com.mystipixel.royalauctions.category;

import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class MatchRuleTest {

    @Test
    void matchesCustomItemsByTheNamespaceOfTheirModel() {
        assertEquals("item-model-namespace 'myserver'", reason("myserver", null));
    }

    @Test
    void leavesOtherModelsToTheNextRules() {
        assertEquals("material STICK", reason("minecraft", null));
        assertEquals("material STICK", reason(null, null));
    }

    @Test
    void ecoNamespaceComesFirst() {
        assertEquals("eco-namespace 'ecoitems'", reason("myserver", "ecoitems"));
    }

    private static String reason(String modelNamespace, String ecoNamespace) {
        YamlConfiguration config = new YamlConfiguration();
        config.set("eco-namespaces", List.of("ecoitems"));
        config.set("item-model-namespaces", List.of("MyServer"));
        config.set("materials", List.of("STICK"));
        MatchRule rule = MatchRule.fromConfig(config, warning -> { });
        ItemStack item = mock(ItemStack.class);
        when(item.getType()).thenReturn(Material.STICK);
        // reading a data component needs a running server
        try (MockedStatic<Materials> materials = mockStatic(Materials.class, CALLS_REAL_METHODS)) {
            materials.when(() -> Materials.itemModelNamespace(item)).thenReturn(modelNamespace);
            return rule.reason(item, ecoNamespace);
        }
    }
}
