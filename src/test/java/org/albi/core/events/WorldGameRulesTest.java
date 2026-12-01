package org.albi.core.events;

import org.bukkit.GameRule;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class WorldGameRulesTest {
    @Test
    void bundledRulesMapToTheNewRegistryAndStillResolveOnTheBaselineApi() {
        Map.of(
                "doDaylightCycle", "minecraft:advance_time",
                "doWeatherCycle", "minecraft:advance_weather",
                "doMobSpawning", "minecraft:spawn_mobs",
                "doImmediateRespawn", "minecraft:immediate_respawn",
                "announceAdvancements", "minecraft:show_advancement_messages",
                "keepInventory", "minecraft:keep_inventory"
        ).forEach((legacyName, key) -> {
            var legacy = WorldGameRules.setting(legacyName, false);
            var namespaced = WorldGameRules.setting(key, false);
            assertEquals(key, legacy.key());
            assertNotNull(legacy.resolve(), legacyName);
            assertSame(legacy.resolve(), namespaced.resolve());
            assertEquals(false, namespaced.valueForServer());
        });
    }

    @Test
    void aliasesOverrideAndInheritTheSameRuleAcrossConfigLayers() throws Exception {
        var world = new YamlConfiguration();
        world.loadFromString("""
                gamerules:
                  minecraft:advance_time: inherit
                  minecraft:random_tick_speed: 0
                """);
        Map<String, WorldGameRules.Setting> rules = new LinkedHashMap<>();
        WorldGameRules.merge(rules, Map.of("doDaylightCycle", false, "randomTickSpeed", 3));
        WorldGameRules.merge(rules, world.getConfigurationSection("gamerules").getValues(false));

        assertFalse(rules.containsKey("minecraft:advance_time"));
        assertEquals(1, rules.size());
        var tickSpeed = rules.get("minecraft:random_tick_speed");
        assertSame(GameRule.RANDOM_TICK_SPEED, tickSpeed.resolve());
        assertEquals(0, tickSpeed.valueForServer());
    }

    @Test
    void legacyDisableFlagsKeepTheirMeaningAcrossVersions() {
        var legacy = WorldGameRules.setting("disableRaids", true);
        var namespaced = WorldGameRules.setting("minecraft:raids", false);
        assertEquals(namespaced.key(), legacy.key());
        assertEquals(false, legacy.value());
        assertEquals(true, namespaced.valueForServer());
        assertEquals(true, legacy.valueForServer());
        assertSame(GameRule.DISABLE_RAIDS, namespaced.resolve());
    }

    @Test
    void customNamespacesAndUnknownNamesNeverResolveToVanillaRulesOnTheBaselineApi() {
        var custom = WorldGameRules.setting("custom:keep_inventory", true);
        assertEquals("custom:keep_inventory", custom.key());
        assertNull(custom.resolve());
        assertNull(WorldGameRules.setting("notAGamerule", true).resolve());
    }
}
