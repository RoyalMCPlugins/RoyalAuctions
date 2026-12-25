package com.mystipixel.royalauctions.config;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MaxPerLevelTest {

    private final List<String> problems = new ArrayList<>();

    private NavigableMap<Integer, Integer> read(YamlConfiguration yaml) {
        return PluginConfig.maxPerLevel(yaml.getConfigurationSection("listings.max-per-level"), problems::add);
    }

    @Test
    void offInTheShippedConfig() {
        YamlConfiguration shipped = YamlConfiguration.loadConfiguration(new InputStreamReader(
                MaxPerLevelTest.class.getResourceAsStream("/config.yml"), StandardCharsets.UTF_8));
        assertEquals(7, shipped.getInt("listings.max-per-player"));
        assertTrue(read(shipped).isEmpty());
        assertTrue(problems.isEmpty());
    }

    @Test
    void theHighestLevelReachedCounts() throws Exception {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.loadFromString("listings:\n  max-per-level:\n    25: 12\n    10: 9\n    ten: 3\n    40: lots\n");
        NavigableMap<Integer, Integer> limits = read(yaml);
        assertEquals(Map.of(10, 9, 25, 12), limits);
        assertEquals(2, problems.size());
        assertEquals(OptionalInt.empty(), PluginConfig.maxAtLevel(limits, 9));
        assertEquals(OptionalInt.empty(), PluginConfig.maxAtLevel(limits, -2));
        assertEquals(OptionalInt.of(9), PluginConfig.maxAtLevel(limits, 24));
        assertEquals(OptionalInt.of(12), PluginConfig.maxAtLevel(limits, 60));
    }
}
