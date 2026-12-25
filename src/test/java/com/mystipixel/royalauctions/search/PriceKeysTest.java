package com.mystipixel.royalauctions.search;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PriceKeysTest {

    @Test
    void theOrderOfTheDataDoesNotMatter() {
        Map<String, Object> one = new LinkedHashMap<>(), two = new LinkedHashMap<>();
        one.put("enchants", Map.of("sharpness", 5)); one.put("lore", List.of("a", "b"));
        two.put("lore", List.of("a", "b")); two.put("enchants", Map.of("sharpness", 5));
        assertEquals(PriceKeys.text(one), PriceKeys.text(two));
        two.put("lore", List.of("b", "a"));
        assertNotEquals(PriceKeys.text(one), PriceKeys.text(two));
    }

    @Test
    void keysFitTheColumn() {
        assertEquals("minecraft:diamond", PriceKeys.key("minecraft:diamond", ""));
        assertTrue(PriceKeys.key("minecraft:diamond", "lore").startsWith("minecraft:diamond#"));
        assertTrue(PriceKeys.key("x".repeat(500), "lore").length() <= 190);
    }
}
