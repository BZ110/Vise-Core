package org.albi.core.data;

import org.albi.core.modules.Duels.helpers.Arena;
import org.albi.core.modules.Duels.helpers.DuelStorage;
import org.albi.core.modules.Duels.helpers.Kit;
import org.albi.core.serializable.SerializableLocation;
import org.albi.core.testing.TestMySql;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PluginDataStorageTest {
    @TempDir Path directory;

    @Test
    void preservesLegacyDataAndItsKitReferences() throws Exception {
        var old = new Data();
        var stored = new DuelStorage();
        var kit = new Kit();
        kit.setName("Crystal");
        stored.registerKit(kit);
        var arena = new Arena();
        arena.setName("Overworld");
        arena.addAllowedKit(kit);
        stored.registerArena(arena);
        var spawn = new SerializableLocation();
        spawn.setWorldName("world");
        spawn.setY(65);
        old.set("duelStorage", stored);
        old.set("spawn", spawn);

        Path file = directory.resolve("data.dat");
        PluginDataCodec.write(file, PluginDataCodec.serialize(old));
        var packed = PluginDataCodec.pack(PluginDataCodec.snapshot(PluginDataCodec.legacy(file)));
        var reread = PluginDataCodec.data(PluginDataCodec.unpack(packed));
        var duels = (DuelStorage) reread.get("duelStorage");
        assertSame(duels.getKitByName("Crystal"), duels.getArenaByName("Overworld").getAllowedKits().getFirst());
        assertEquals("world", ((SerializableLocation) reread.get("spawn")).getWorldName());
        assertEquals(65, ((SerializableLocation) reread.get("spawn")).getY());
    }

    @Test
    void mergesIndependentEditsAndRejectsConflictingMigrationAtomically() throws Exception {
        var base = Map.of("spawn", value("one"));
        var local = Map.of("spawn", value("two"), "arena", value("north"));
        var current = Map.of("spawn", value("other"), "item", value("compass"));
        var normal = PluginDataSql.merge(base, local, current, false);
        assertEquals(Set.of("spawn"), normal.conflicts());
        assertEquals("other", PluginDataCodec.value(normal.records().get("spawn")));
        assertEquals("north", PluginDataCodec.value(normal.records().get("arena")));
        assertEquals("compass", PluginDataCodec.value(normal.records().get("item")));
        assertSame(current, PluginDataSql.merge(Map.of(), local, current, true).records());
    }

    @Test
    void keepsSharedAndIndividualSchemasDistinct() {
        assertEquals("vise_data_shared", PluginDataStorage.schema(true, "ignored", "EU-1"));
        assertEquals("vise_data_individual_eu-1", PluginDataStorage.schema(false, "", "EU-1"));
        assertNotEquals(PluginDataStorage.schema(false, "alpha-1", ""), PluginDataStorage.schema(false, "alpha_1", ""));
        assertThrows(IllegalArgumentException.class, () -> PluginDataStorage.schema(false, "unsafe/id", ""));
    }

    @Test
    void separateMysqlClientsMergeWithoutOverwritingEachOther() throws Exception {
        var source = TestMySql.database();
        var first = new PluginDataSql(source, "vise_integration");
        var second = new PluginDataSql(source, "vise_integration");
        first.prepare();
        second.prepare();
        var base = first.read();
        String key = "test-" + UUID.randomUUID();
        var one = new TreeMap<>(base);
        var two = new TreeMap<>(base);
        one.put(key, value("first"));
        two.put(key + "-two", value("second"));
        assertTrue(first.sync(base, one, false).conflicts().isEmpty());
        assertTrue(second.sync(base, two, false).conflicts().isEmpty());
        var merged = first.read();
        assertEquals("first", PluginDataCodec.value(merged.get(key)));
        assertEquals("second", PluginDataCodec.value(merged.get(key + "-two")));
        assertEquals(Set.of(key), second.sync(Map.of(), Map.of(key, value("stale")), true).conflicts());
        var clean = new TreeMap<>(merged);
        clean.remove(key);
        clean.remove(key + "-two");
        first.sync(merged, clean, false);
    }

    private byte[] value(String value) throws Exception { return PluginDataCodec.serialize(value); }
}
