package org.albi.core.events;

import com.google.common.collect.ImmutableBiMap;
import org.bukkit.GameRule;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;

import java.util.Map;
import java.util.Set;

import static com.google.common.base.CaseFormat.LOWER_CAMEL;
import static com.google.common.base.CaseFormat.LOWER_UNDERSCORE;

final class WorldGameRules {
    private static final String MINECRAFT = "minecraft:";
    // Minecraft 1.21.11 renamed these rules beyond the general switch to snake case.
    private static final ImmutableBiMap<String, String> RENAMED = ImmutableBiMap.<String, String>builder()
            .put("announce_advancements", "show_advancement_messages")
            .put("command_blocks_enabled", "command_blocks_work")
            .put("command_modification_block_limit", "max_block_modifications")
            .put("disable_elytra_movement_check", "elytra_movement_check")
            .put("disable_player_movement_check", "player_movement_check")
            .put("disable_raids", "raids")
            .put("do_daylight_cycle", "advance_time")
            .put("do_entity_drops", "entity_drops")
            .put("do_immediate_respawn", "immediate_respawn")
            .put("do_insomnia", "spawn_phantoms")
            .put("do_limited_crafting", "limited_crafting")
            .put("do_mob_loot", "mob_drops")
            .put("do_mob_spawning", "spawn_mobs")
            .put("do_patrol_spawning", "spawn_patrols")
            .put("do_tile_drops", "block_drops")
            .put("do_trader_spawning", "spawn_wandering_traders")
            .put("do_vines_spread", "spread_vines")
            .put("do_warden_spawning", "spawn_wardens")
            .put("do_weather_cycle", "advance_weather")
            .put("max_command_chain_length", "max_command_sequence_length")
            .put("max_command_fork_count", "max_command_forks")
            .put("natural_regeneration", "natural_health_regeneration")
            .put("snow_accumulation_height", "max_snow_accumulation_height")
            .put("spawn_radius", "respawn_radius")
            .put("spawner_blocks_enabled", "spawner_blocks_work")
            .buildOrThrow();
    private static final Set<String> LEGACY_INVERTED = Set.of(
            "disable_elytra_movement_check", "disable_player_movement_check", "disable_raids");
    private static final Registry<?> REGISTRY = findRegistry();

    private WorldGameRules() {}

    static void merge(Map<String, Setting> rules, Map<String, Object> values) {
        values.forEach((name, value) -> {
            Setting setting = setting(name, value);
            if ("inherit".equals(value)) rules.remove(setting.key());
            else rules.put(setting.key(), setting);
        });
    }

    static Setting setting(String name, Object value) {
        if (name.contains(":") && !name.startsWith(MINECRAFT)) {
            return new Setting(name, name, null, false, value);
        }

        String path = name.startsWith(MINECRAFT) ? name.substring(MINECRAFT.length()) : name;
        String configured = LOWER_CAMEL.to(LOWER_UNDERSCORE, path);
        String current = RENAMED.getOrDefault(configured, configured);
        String legacy = RENAMED.inverse().getOrDefault(current, current);
        return new Setting(name, MINECRAFT + current, LOWER_UNDERSCORE.to(LOWER_CAMEL, legacy),
                LEGACY_INVERTED.contains(legacy), invertIfNeeded(value, LEGACY_INVERTED.contains(configured)));
    }

    private static Object invertIfNeeded(Object value, boolean invert) {
        return invert && value instanceof Boolean flag ? !flag : value;
    }

    private static Registry<?> findRegistry() {
        // This field is absent on the Paper 1.21.3 API used to compile the plugin.
        try {
            return (Registry<?>) Registry.class.getField("GAME_RULE").get(null);
        } catch (NoSuchFieldException ignored) {
            return null;
        } catch (IllegalAccessException error) {
            throw new IllegalStateException("Cannot access the Paper gamerule registry", error);
        }
    }

    record Setting(String configuredName, String key, String legacyName, boolean legacyInverted, Object value) {
        GameRule<?> resolve() {
            if (REGISTRY == null) return legacyName == null ? null : GameRule.getByName(legacyName);
            NamespacedKey registryKey = NamespacedKey.fromString(key);
            if (registryKey == null) return null;
            // GameRule implements Keyed only on the newer API.
            Object registered = REGISTRY.get(registryKey);
            return registered instanceof GameRule<?> rule ? rule : null;
        }

        Object valueForServer() {
            return invertIfNeeded(value, REGISTRY == null && legacyInverted);
        }
    }
}
