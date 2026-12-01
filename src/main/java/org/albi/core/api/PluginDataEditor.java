package org.albi.core.api;

import com.google.gson.Gson;
import org.albi.core.Core;
import org.albi.core.data.PluginDataStorage;
import org.albi.core.modules.CustomKit.helpers.CustomKitCategory;
import org.albi.core.modules.Duels.helpers.Arena;
import org.albi.core.modules.Duels.helpers.DuelStorage;
import org.albi.core.modules.Duels.helpers.Kit;
import org.albi.core.modules.FFA.helpers.FFAKitSetup;
import org.albi.core.modules.FFA.helpers.FFAStorage;
import org.albi.core.serializable.SerializableLocation;
import org.bukkit.World;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

final class PluginDataEditor {
    private static final Gson JSON = new Gson();
    private static final String GOTO = "gotoLocations:73b35c83-19fa-46d1-b6fe-e8ea2f144c72";
    private final Core plugin;

    PluginDataEditor(Core plugin) {
        this.plugin = plugin;
    }

    ViseApi.DataEditor read() {
        var status = plugin.getPluginDataStorage().status();
        return new ViseApi.DataEditor(new ViseApi.DataBackend(status.backend(), status.schema(), status.shared(),
                status.lastBackup(), status.busy(), status.error(), status.conflicts(), status.restartEntries()),
                plugin.getServer().getWorlds().stream().map(World::getName).sorted().toList(),
                entries().stream().map(Editable::record).toList());
    }

    CompletableFuture<String> edit(String id, String version, Map<String, String> form) {
        PluginDataStorage storage = plugin.getPluginDataStorage();
        if (storage.busy()) throw new IllegalStateException("A data operation is already running. Try again shortly.");
        Editable editable = entries().stream().filter(entry -> entry.record().id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("This data record is no longer available."));
        if (!editable.record().version().equals(version)) {
            throw new IllegalStateException("This record changed after you opened it. Refresh it and try again.");
        }
        editable.update().accept(form);
        return storage.save();
    }

    private List<Editable> entries() {
        var data = plugin.getData();
        var records = new ArrayList<Editable>();
        records.add(location("spawn", "Locations", "Lobby spawn", data.get("spawn"), value -> data.set("spawn", value)));
        if (data.contains("lavaspawn") || plugin.getConfig().getBoolean("modules.LavaRising")) {
            records.add(location("lavaspawn", "Locations", "Lava Rising spawn", data.get("lavaspawn"),
                    value -> data.set("lavaspawn", value)));
        }
        if (data.get(GOTO) instanceof Map<?, ?> destinations) {
            destinations.forEach((key, value) -> {
                if (key instanceof Integer slot && value instanceof SerializableLocation location) {
                    records.add(location("goto:" + slot, "Locations", "Travel destination " + slot, location,
                            changed -> storeDestination(slot, changed)));
                }
            });
        }
        if (data.get("duelStorage") instanceof DuelStorage duels) {
            duels.getAllKits().stream().filter(Objects::nonNull).filter(kit -> kit.getName() != null)
                    .forEach(kit -> records.add(kit(kit)));
            duels.getAllArenas().stream().filter(Objects::nonNull).filter(arena -> arena.getName() != null)
                    .forEach(arena -> records.add(arena(arena)));
        }
        if (data.get("ffa:storage") instanceof FFAStorage ffa) {
            ffa.allSetups().forEach(setup -> records.add(ffa(setup)));
        }
        if (data.get("customKitCategories") instanceof Map<?, ?> categories) {
            categories.forEach((key, value) -> {
                if (key instanceof String id && value instanceof CustomKitCategory category) {
                    records.add(entry("category:" + id, "Custom kits", category.getName(),
                            List.of(field("slot", "Menu slot", "number", category.getCategoryGuiSlot())), values -> {
                                int slot = integer(values, "slot", 0, 53);
                                boolean occupied = categories.values().stream().anyMatch(other -> other != category
                                        && other instanceof CustomKitCategory c && c.getCategoryGuiSlot() == slot);
                                if (occupied) throw new IllegalArgumentException("That category slot is already in use.");
                                category.setCategoryGuiSlot(slot);
                            }));
                }
            });
        }
        records.sort(Comparator.comparing((Editable e) -> e.record().group()).thenComparing(e -> e.record().name()));
        return records;
    }

    @SuppressWarnings("unchecked")
    private void storeDestination(int slot, SerializableLocation location) {
        var destinations = (Map<Integer, SerializableLocation>) plugin.getData().get(GOTO);
        destinations.put(slot, location);
    }

    private Editable location(String id, String group, String label, Object existing, Consumer<SerializableLocation> save) {
        var current = existing instanceof SerializableLocation value ? value : new SerializableLocation();
        return entry(id, group, label, List.of(
                field("world", "World", "world", current.getWorldName()),
                field("x", "X", "number", current.getX()), field("y", "Y", "number", current.getY()),
                field("z", "Z", "number", current.getZ()), field("yaw", "Yaw", "number", current.getYaw()),
                field("pitch", "Pitch", "number", current.getPitch())), values -> {
            World world = world(values.get("world"));
            var location = new SerializableLocation();
            location.setWorldName(world.getName());
            location.setX(decimal(values, "x", -30_000_000, 30_000_000));
            location.setY(decimal(values, "y", world.getMinHeight(), world.getMaxHeight() - 1));
            location.setZ(decimal(values, "z", -30_000_000, 30_000_000));
            location.setYaw(decimal(values, "yaw", -360, 360));
            location.setPitch(decimal(values, "pitch", -90, 90));
            save.accept(location);
        });
    }

    private static Editable kit(Kit kit) {
        return entry("kit:" + kit.getName(), "Duel kits", kit.getName(), List.of(
                field("build", "Allow building", "checkbox", kit.isBuild()),
                field("regeneration", "Natural regeneration", "checkbox", kit.isNaturalRegen()),
                field("health", "Show health indicators", "checkbox", kit.isHealthIndics()),
                field("hunger", "Lose hunger", "checkbox", kit.isLoseHunger())), values -> {
            boolean build = flag(values, "build"), regeneration = flag(values, "regeneration");
            boolean health = flag(values, "health"), hunger = flag(values, "hunger");
            kit.setBuild(build);
            kit.setNaturalRegen(regeneration);
            kit.setHealthIndics(health);
            kit.setLoseHunger(hunger);
        });
    }

    private static Editable arena(Arena arena) {
        return entry("arena:" + arena.getName(), "Duel arenas", arena.getName(),
                List.of(field("enabled", "Available for duels", "checkbox", !arena.deactivated)),
                values -> arena.deactivated = !flag(values, "enabled"));
    }

    private Editable ffa(FFAKitSetup setup) {
        return entry("ffa:" + setup.getKitName(), "Free-for-all", setup.getKitName(), List.of(
                field("world", "World", "world", setup.getWorldName()),
                field("build", "Allow building", "checkbox", setup.isAllowBuild()),
                field("regeneration", "Natural regeneration", "checkbox", setup.isNaturalRegen()),
                field("health", "Show health indicators", "checkbox", setup.isHealthIndicators()),
                field("hunger", "Lose hunger", "checkbox", setup.isLoseHunger())), values -> {
            String world = world(values.get("world")).getName();
            boolean build = flag(values, "build"), regeneration = flag(values, "regeneration");
            boolean health = flag(values, "health"), hunger = flag(values, "hunger");
            setup.setWorldName(world);
            setup.setAllowBuild(build);
            setup.setNaturalRegen(regeneration);
            setup.setHealthIndicators(health);
            setup.setLoseHunger(hunger);
        });
    }

    private World world(String name) {
        World world = name == null ? null : plugin.getServer().getWorld(name);
        if (world == null) throw new IllegalArgumentException("Select a world loaded on this instance.");
        return world;
    }

    private static ViseApi.EditableField field(String key, String label, String kind, Object value) {
        return new ViseApi.EditableField(key, label, kind, value == null ? "" : String.valueOf(value));
    }

    private static Editable entry(String id, String group, String name, List<ViseApi.EditableField> fields,
                                  Consumer<Map<String, String>> change) {
        try {
            byte[] version = MessageDigest.getInstance("SHA-256")
                    .digest(JSON.toJson(fields).getBytes(StandardCharsets.UTF_8));
            return new Editable(new ViseApi.EditableEntry(id, group, name == null ? id : name, fields, HexFormat.of().formatHex(version)), change);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static boolean flag(Map<String, String> values, String name) {
        String value = values.get(name);
        if ("true".equals(value)) return true;
        if ("false".equals(value)) return false;
        throw new IllegalArgumentException("Invalid checkbox " + name + ".");
    }

    private static double decimal(Map<String, String> values, String name, double min, double max) {
        try {
            double value = Double.parseDouble(values.getOrDefault(name, ""));
            if (Double.isFinite(value) && value >= min && value <= max) return value;
        } catch (NumberFormatException ignored) {}
        throw new IllegalArgumentException(name + " must be between " + min + " and " + max + ".");
    }

    private static int integer(Map<String, String> values, String name, int min, int max) {
        double value = decimal(values, name, min, max);
        if (value != Math.rint(value)) throw new IllegalArgumentException(name + " must be a whole number.");
        return (int) value;
    }

    private record Editable(ViseApi.EditableEntry record, Consumer<Map<String, String>> update) {}
}
