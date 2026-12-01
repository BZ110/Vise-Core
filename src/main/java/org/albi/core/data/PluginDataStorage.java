package org.albi.core.data;

import org.albi.core.Core;
import org.albi.core.util.ConfigValues;
import org.bukkit.scheduler.BukkitTask;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

public final class PluginDataStorage implements AutoCloseable {
    private static final Set<String> CACHED = Set.of("duelStorage", "ffa:storage", "lavastor");

    private final Core plugin;
    private final Path legacy;
    private final Path marker;
    private final Path cache;
    private final Path journal;
    private final Path backupDirectory;
    private final String schema;
    private final boolean shared;
    private final int keep;
    private final long interval;
    private final PluginDataSql sql;
    private final ExecutorService io = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("vise-plugin-data").factory());
    private final Data data;
    private Map<String, byte[]> base;
    private Map<String, byte[]> runtimeBase;
    private Map<String, byte[]> canonical;
    private boolean mysql;
    private boolean prepared;
    private long lastBackup;
    private long nextFlush;
    private String lastError;
    private Set<String> pendingRestart = Set.of();
    private Set<String> conflicts = Set.of();
    private CompletableFuture<Write> active;
    private BukkitTask timer;
    private boolean closed;

    public PluginDataStorage(Core plugin) throws Exception {
        this.plugin = plugin;
        var config = plugin.getConfig();
        Path directory = plugin.getDataFolder().toPath();
        this.legacy = directory.resolve("data.dat");
        this.marker = directory.resolve("plugin-data.mysql");
        this.shared = config.getBoolean("data-storage.shared-state", false);
        this.schema = schema(shared, config.getString("data-storage.server-id", "").strip(), plugin.getServerName());
        this.cache = directory.resolve("plugin-data-" + schema + ".cache");
        this.journal = directory.resolve("plugin-data-" + schema + ".pending");
        this.backupDirectory = directory.resolve("data-backups");
        this.keep = ConfigValues.integer(config, "data-storage.backup-count", 24, 1, 365);
        this.interval = ConfigValues.integer(config, "data-storage.backup-interval-minutes", 60, 1, 10_080) * 60_000L;
        this.sql = new PluginDataSql(StatManagement.getSql(), schema);
        this.lastBackup = newestBackup();
        this.mysql = Files.exists(marker) || Files.notExists(legacy);
        if (Files.exists(marker) && !Files.readString(marker).strip().equals(schema)) {
            throw new IOException("Plugin data uses a different MySQL schema. Restore the previous shared-state and server-id settings.");
        }

        if (!mysql) {
            this.data = PluginDataCodec.legacy(legacy);
            this.base = PluginDataCodec.snapshot(data);
            this.runtimeBase = base;
            this.canonical = base;
            return;
        }
        Map<String, byte[]> loaded;
        Map<String, byte[]> expected;
        try {
            prepare();
            loaded = sql.read();
            if (Files.exists(journal)) {
                var pending = readJournal();
                var result = sql.sync(pending.base(), pending.local(), false);
                if (!result.conflicts().isEmpty()) {
                    saveBackup(pending.local(), "conflict");
                    plugin.getLogger().warning("Plugin data recovery retained conflicting local entries in data-backups: "
                            + String.join(", ", result.conflicts()));
                }
                loaded = result.records();
            }
            PluginDataCodec.write(cache, PluginDataCodec.pack(loaded));
            PluginDataCodec.write(marker, (schema + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            Files.deleteIfExists(journal);
            expected = loaded;
        } catch (java.sql.SQLException e) {
            if (!Files.isRegularFile(cache)) throw e;
            lastError = "MySQL unavailable. Running from the saved recovery data.";
            plugin.getLogger().warning(lastError);
            if (Files.isRegularFile(journal)) {
                var pending = readJournal();
                loaded = pending.local();
                expected = pending.base();
            } else {
                loaded = PluginDataCodec.unpack(Files.readAllBytes(cache));
                expected = loaded;
            }
        }
        this.data = PluginDataCodec.data(loaded);
        this.base = expected;
        this.runtimeBase = PluginDataCodec.snapshot(loaded == expected ? data : PluginDataCodec.data(expected));
        this.canonical = expected;
    }

    static String schema(boolean shared, String configuredId, String fallback) {
        if (shared) return "vise_data_shared";
        String id = (configuredId.isEmpty() ? fallback : configuredId).toLowerCase(Locale.ROOT);
        if (!id.matches("[a-z0-9][a-z0-9_-]{0,42}")) {
            throw new IllegalArgumentException("data-storage.server-id must contain 1 to 43 letters, digits, hyphens, or underscores.");
        }
        return "vise_data_individual_" + id;
    }

    public Data data() { return data; }

    public void start() {
        timer = plugin.getServer().getScheduler().runTaskTimer(plugin, () -> {
            finish();
            long now = System.currentTimeMillis();
            if (active == null && now >= nextFlush) {
                nextFlush = now + 5_000;
                run(false, now - lastBackup >= interval);
            }
        }, 20, 10);
    }

    public Status status() {
        finish();
        return new Status(mysql ? "MySQL" : "data.dat", schema, shared, lastBackup, active != null, lastError,
                List.copyOf(conflicts), List.copyOf(pendingRestart));
    }

    public CompletableFuture<String> migrate() {
        finish();
        if (mysql) return CompletableFuture.completedFuture("This instance already uses MySQL.");
        return run(true, true).thenApply(Write::message);
    }

    public CompletableFuture<String> backup() {
        finish();
        return run(false, true).thenApply(Write::message);
    }

    public CompletableFuture<String> save() {
        finish();
        return run(false, false).thenApply(Write::message);
    }

    public boolean busy() {
        finish();
        return active != null;
    }

    private CompletableFuture<Write> run(boolean migration, boolean backup) {
        if (active != null || closed) return CompletableFuture.failedFuture(new IllegalStateException("A data operation is already running. Try again shortly."));
        try {
            var captured = PluginDataCodec.snapshot(data);
            var expected = base;
            var desired = new TreeMap<>(expected);
            for (String key : PluginDataCodec.changes(runtimeBase, captured)) {
                if (captured.containsKey(key)) desired.put(key, captured.get(key));
                else desired.remove(key);
            }
            var previous = canonical;
            boolean useMysql = mysql;
            active = CompletableFuture.supplyAsync(() -> {
                try {
                    return write(expected, captured, desired, previous, useMysql, migration, backup);
                } catch (Exception failure) {
                    throw new CompletionException(failure);
                }
            }, io);
            return active;
        } catch (IOException e) {
            lastError = "Could not capture the plugin data.";
            plugin.getLogger().warning(lastError);
            return CompletableFuture.failedFuture(e);
        }
    }

    private Write write(Map<String, byte[]> expected, Map<String, byte[]> captured, Map<String, byte[]> desired,
                        Map<String, byte[]> previous,
                        boolean useMysql, boolean migration, boolean backup) throws Exception {
        boolean dirty = !PluginDataCodec.changes(expected, desired).isEmpty();
        if (!useMysql && !migration) {
            if (dirty || !Files.exists(legacy)) writeData(legacy, captured);
            long backedUp = backup ? saveBackup(captured, "snapshot") : 0;
            return new Write(captured, captured, captured, Set.of(), false, backedUp, backup ? "Backup created." : "Data saved.");
        }
        if (migration) {
            // Retain the original file and also back up the current in-game state.
            saveBackup(captured, "pre-migration");
            PluginDataCodec.data(captured);
        } else if (dirty) {
            PluginDataCodec.write(journal, PluginDataCodec.pack(Map.of(
                    "base", PluginDataCodec.pack(expected), "local", PluginDataCodec.pack(desired))));
        }
        prepare();
        var sent = migration ? captured : desired;
        var result = sql.sync(migration ? Map.of() : expected, sent, migration);
        if (migration && !result.conflicts().isEmpty()) {
            throw new IOException("Migration stopped. MySQL already has different values for " + String.join(", ", result.conflicts()) + ".");
        }
        if (migration || !PluginDataCodec.changes(previous, result.records()).isEmpty() || !Files.isRegularFile(cache)) {
            PluginDataCodec.write(cache, PluginDataCodec.pack(result.records()));
        }
        long backedUp = backup ? saveBackup(result.records(), "snapshot") : 0;
        if (!Files.isRegularFile(marker)) {
            PluginDataCodec.write(marker, (schema + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        if (result.conflicts().isEmpty()) Files.deleteIfExists(journal);
        String message = migration ? "Migration completed. MySQL is now active."
                : !result.conflicts().isEmpty() ? "Concurrent edits need review before they can be saved."
                : backup ? "Backup created." : "Data saved.";
        return new Write(captured, sent, result.records(), result.conflicts(), true, backedUp, message);
    }

    private void finish() {
        if (active == null || !active.isDone()) return;
        var completed = active;
        active = null;
        try {
            apply(completed.join());
            lastError = null;
        } catch (CompletionException | IOException e) {
            String message = describe(e);
            if (!message.equals(lastError)) plugin.getLogger().warning(message);
            lastError = message;
        }
    }

    private void apply(Write result) throws IOException {
        mysql = result.mysql();
        canonical = result.records();
        conflicts = result.conflicts();
        if (result.backedUp() > 0) lastBackup = result.backedUp();

        Map<String, byte[]> updatedBase = new TreeMap<>(base);
        Map<String, byte[]> updatedRuntime = new TreeMap<>(runtimeBase);
        Set<String> deferred = new TreeSet<>();
        for (String key : PluginDataCodec.changes(result.sent(), result.records())) {
            if (conflicts.contains(key)) continue;
            if (CACHED.contains(key)) {
                deferred.add(key);
                continue;
            }
            Object live = data.get(key);
            byte[] bytes = live == null ? null : PluginDataCodec.serialize(live);
            if (!Arrays.equals(result.captured().get(key), bytes)) continue;
            Object updated = PluginDataCodec.value(result.records().get(key));
            data.set(key, updated);
            copy(updatedBase, result.records(), key);
            if (updated == null) updatedRuntime.remove(key);
            else updatedRuntime.put(key, PluginDataCodec.serialize(updated));
        }
        for (String key : PluginDataCodec.changes(runtimeBase, result.captured())) {
            if (conflicts.contains(key) || !Arrays.equals(result.sent().get(key), result.records().get(key))) continue;
            copy(updatedBase, result.sent(), key);
            copy(updatedRuntime, result.captured(), key);
        }
        base = Collections.unmodifiableMap(updatedBase);
        runtimeBase = Collections.unmodifiableMap(updatedRuntime);
        pendingRestart = deferred;
    }

    private static void copy(Map<String, byte[]> target, Map<String, byte[]> source, String key) {
        if (source.containsKey(key)) target.put(key, source.get(key));
        else target.remove(key);
    }

    private void prepare() throws java.sql.SQLException, IOException {
        if (!prepared) {
            sql.prepare();
            prepared = true;
        }
    }

    private long saveBackup(Map<String, byte[]> snapshot, String tag) throws IOException {
        long now = System.currentTimeMillis();
        String filename = tag + "-" + Instant.ofEpochMilli(now).toString().replace(':', '-') + "-" + UUID.randomUUID() + ".dat";
        writeData(backupDirectory.resolve(filename), snapshot);
        if (tag.equals("snapshot")) {
            var files = backups("snapshot-");
            for (int i = keep; i < files.size(); i++) Files.deleteIfExists(files.get(i));
        }
        return now;
    }

    private long newestBackup() throws IOException {
        var files = backups("snapshot-");
        return files.isEmpty() ? 0 : Files.getLastModifiedTime(files.getFirst()).toMillis();
    }

    private List<Path> backups(String prefix) throws IOException {
        if (!Files.isDirectory(backupDirectory)) return List.of();
        try (var names = Files.list(backupDirectory)) {
            return names.filter(path -> path.getFileName().toString().startsWith(prefix)
                    && path.getFileName().toString().endsWith(".dat")).sorted(Comparator.reverseOrder()).toList();
        }
    }

    private void writeData(Path file, Map<String, byte[]> snapshot) throws IOException {
        PluginDataCodec.write(file, PluginDataCodec.serialize(PluginDataCodec.data(snapshot, false)));
    }

    private Pending readJournal() throws IOException {
        var contents = PluginDataCodec.unpack(Files.readAllBytes(journal));
        if (!contents.containsKey("base") || !contents.containsKey("local")) throw new IOException("Invalid plugin data recovery journal.");
        return new Pending(PluginDataCodec.unpack(contents.get("base")), PluginDataCodec.unpack(contents.get("local")));
    }

    public static String describe(Throwable error) {
        while ((error instanceof CompletionException || error instanceof ExecutionException) && error.getCause() != null) error = error.getCause();
        if (error instanceof java.sql.SQLException) return "MySQL plugin data is unavailable. Check the connection and schema permissions.";
        if ((error instanceof IOException || error instanceof IllegalStateException) && error.getMessage() != null) {
            return error.getMessage();
        }
        return "The plugin data operation did not complete.";
    }

    @Override
    public void close() {
        if (timer != null) timer.cancel();
        try {
            if (active != null) {
                try { active.get(8, TimeUnit.SECONDS); } catch (ExecutionException ignored) {}
                finish();
            }
            try { run(false, false).get(8, TimeUnit.SECONDS); } catch (ExecutionException ignored) {}
            finish();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException e) {
            plugin.getLogger().warning("Plugin data did not finish saving before shutdown.");
            try {
                saveBackup(PluginDataCodec.snapshot(data), "shutdown-recovery");
            } catch (IOException backupError) {
                plugin.getLogger().warning("Could not create the shutdown recovery copy. " + backupError.getMessage());
            }
        } finally {
            closed = true;
            io.shutdownNow();
        }
    }

    public record Status(String backend, String schema, boolean shared, long lastBackup, boolean busy,
                         String error, List<String> conflicts, List<String> restartEntries) {}
    private record Pending(Map<String, byte[]> base, Map<String, byte[]> local) {}
    private record Write(Map<String, byte[]> captured, Map<String, byte[]> sent, Map<String, byte[]> records, Set<String> conflicts,
                         boolean mysql, long backedUp, String message) {}
}
