package org.albi.core.dashboard;

import com.google.gson.Gson;
import org.albi.core.Core;
import org.albi.core.api.ViseApi;
import org.albi.core.data.SharedState;
import org.albi.core.data.StatManagement;
import org.albi.core.modules.Duels.DuelManager;
import org.albi.core.modules.Duels.helpers.Arena;
import org.albi.core.modules.Duels.helpers.Kit;
import org.albi.core.modules.ModuleManager;
import org.albi.core.util.ConfigValues;
import org.bukkit.scheduler.BukkitTask;
import redis.clients.jedis.exceptions.JedisDataException;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

final class DashboardData {
    private static final Gson JSON = new Gson();
    private static final List<String> REDIS_FIELDS = List.of("redis_version", "redis_mode", "role", "uptime_in_seconds",
            "connected_clients", "blocked_clients", "used_memory", "maxmemory", "instantaneous_ops_per_sec",
            "total_connections_received", "keyspace_hits", "keyspace_misses", "evicted_keys");

    private final Core plugin;
    private final String id;
    private final String name;
    private final String region;
    private final long staleAfter;
    private final boolean redisTls;
    private final StatManagement.RedisWrapper redis;
    private final SharedState shared;
    private final DashboardPeers peers;
    private final ViseApi api;
    private final AtomicBoolean pollingPeers = new AtomicBoolean();
    private final AtomicBoolean pollingStorage = new AtomicBoolean();
    private volatile Local local;
    private volatile Set<String> reachable = Set.of();
    private volatile Storage storage;
    private BukkitTask localTask;
    private BukkitTask storageTask;

    DashboardData(Core plugin) {
        this.plugin = plugin;
        var config = plugin.getConfig();
        this.id = plugin.getServerName().toLowerCase(Locale.ROOT);
        this.name = config.getString("name", "Vise Core");
        this.region = config.getString("region", "EU");
        this.staleAfter = ConfigValues.integer(config, "network.travel.offline_after_seconds", 10, 1, 3600) * 1000L;
        this.redisTls = config.getBoolean("redis.ssl");
        this.redis = StatManagement.getRedis();
        this.shared = StatManagement.getSharedState();
        this.peers = config.getBoolean("dashboard.network.enabled") ? new DashboardPeers(
                config.getString("dashboard.network.namespace", "default").strip().toLowerCase(Locale.ROOT), id) : null;
        this.local = capture();
        this.api = plugin.getViseApi();
        this.storage = new Storage(List.of(), redisStatus());
    }

    void start() {
        var scheduler = plugin.getServer().getScheduler();
        localTask = scheduler.runTaskTimer(plugin, this::sample, 1, 40);
        storageTask = scheduler.runTaskTimerAsynchronously(plugin, this::sampleStorage, 1, 300);
    }

    void close() {
        if (localTask != null) localTask.cancel();
        if (storageTask != null) storageTask.cancel();
    }

    String state() {
        Storage current = storage;
        return JSON.toJson(new State(local, collectServers(current.heartbeats(), reachable), current.redis(), peers != null,
                StatManagement.isSqlReady() ? "Connected" : "Recovery mode"));
    }

    String request(String server) {
        return peers != null && reachable.contains(server) ? redis.withJedis(j -> peers.request(j, server)) : null;
    }

    String response(String server, String ticket) {
        return peers != null ? redis.withJedis(j -> peers.response(j, server, ticket)) : null;
    }

    boolean reloadInterface() throws InterruptedException, ExecutionException, TimeoutException {
        return api.reloadInterface().get(5, TimeUnit.SECONDS);
    }

    int announce(String message) throws InterruptedException, ExecutionException, TimeoutException {
        return api.announce(message).get(5, TimeUnit.SECONDS);
    }

    String pluginData() throws InterruptedException, ExecutionException, TimeoutException {
        return JSON.toJson(api.data().get(5, TimeUnit.SECONDS));
    }

    String editPluginData(Map<String, String> values) throws InterruptedException, ExecutionException, TimeoutException {
        return awaitWrite(api.editData(values.get("id"), values.get("version"), values));
    }

    String migratePluginData() throws InterruptedException, ExecutionException, TimeoutException {
        return awaitWrite(api.migrateData());
    }

    String backupPluginData() throws InterruptedException, ExecutionException, TimeoutException {
        return awaitWrite(api.backupData());
    }

    private static String awaitWrite(Future<String> result) throws InterruptedException, ExecutionException, TimeoutException {
        return JSON.toJson(Map.of("message", result.get(25, TimeUnit.SECONDS)));
    }

    private void sample() {
        Local sample = capture();
        local = sample;
        if (peers == null || !pollingPeers.compareAndSet(false, true)) return;
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                Set<String> online = redis.withJedis(j -> peers.poll(j, JSON.toJson(sample)));
                reachable = online == null ? Set.of() : online;
            } finally {
                pollingPeers.set(false);
            }
        });
    }

    private void sampleStorage() {
        if (!pollingStorage.compareAndSet(false, true)) return;
        try {
            storage = new Storage(shared.healthSnapshots(), readRedis());
        } finally {
            pollingStorage.set(false);
        }
    }

    private Local capture() {
        var server = plugin.getServer();
        var players = server.getOnlinePlayers().stream().map(player -> new PlayerRow(player.getName(),
                player.getUniqueId().toString(), player.getWorld().getName(), player.getPing(),
                player.getGameMode().name().toLowerCase(Locale.ROOT)))
                .sorted(Comparator.comparing(PlayerRow::name, String.CASE_INSENSITIVE_ORDER)).toList();
        var worlds = server.getWorlds().stream().map(world -> new WorldRow(world.getName(), world.getEnvironment().name(),
                world.getPlayerCount(), world.getChunkCount())).toList();
        var config = plugin.getConfig().getConfigurationSection("modules");
        var modules = config == null ? List.<ModuleRow>of() : config.getKeys(false).stream().sorted()
                .map(key -> new ModuleRow(key, ModuleManager.isRunning(key) ? "Running"
                        : config.getBoolean(key) ? "Unavailable" : "Disabled")).toList();
        var storage = ModuleManager.isRunning("Duels") ? DuelManager.stor : null;
        var kits = storage == null ? List.<KitRow>of() : storage.getAllKits().stream()
                .map(kit -> new KitRow(kit.getName(), kit.getSlot(), kit.isBuild(), kit.isNaturalRegen())).toList();
        var arenas = storage == null ? List.<ArenaRow>of() : storage.getAllArenas().stream()
                .map(DashboardData::arena).toList();
        var ranked = storage == null ? null : DuelManager.getRankedQueueModule();
        Runtime runtime = Runtime.getRuntime();
        double tps = server.getTPS()[0];
        double mspt = server.getAverageTickTime();
        return new Local(id, name, region, plugin.getPluginMeta().getVersion(), server.getMinecraftVersion(),
                System.currentTimeMillis(), players.size(), server.getMaxPlayers(), Double.isFinite(tps) ? tps : null,
                Double.isFinite(mspt) ? mspt : null, runtime.totalMemory() - runtime.freeMemory(), runtime.maxMemory(),
                plugin.playersInDuel, ranked == null ? null : ranked.getTotalQueued(), players, worlds, modules, kits, arenas);
    }

    private static ArenaRow arena(Arena arena) {
        List<Kit> kits = arena.getAllowedKits();
        return new ArenaRow(arena.getName(), kits == null ? 0 : kits.size());
    }

    private List<ServerRow> collectServers(List<Map<String, String>> heartbeats, Set<String> reachable) {
        Map<String, ServerRow> result = new TreeMap<>();
        long now = System.currentTimeMillis();
        for (var heartbeat : heartbeats) {
            String server = heartbeat.get("server");
            if (!DashboardPeers.validServer(server) || id.equals(server)) continue;
            Long timestamp = number(heartbeat.get("timestamp_ms"));
            if (timestamp == null || timestamp <= 0) continue;
            boolean contact = reachable.contains(server);
            result.put(server, new ServerRow(server, contact || now - timestamp < Math.max(staleAfter, 15_000) ? "Online" : "Stale",
                    timestamp, number(heartbeat.get("players_online")), number(heartbeat.get("players_max")),
                    decimal(heartbeat.get("tps_1m")), contact));
        }
        for (String server : reachable) {
            if (!id.equals(server) && DashboardPeers.validServer(server)) {
                result.putIfAbsent(server, new ServerRow(server, "Online", null, null, null, null, true));
            }
        }
        return List.copyOf(result.values());
    }

    private RedisInfo readRedis() {
        if (!redis.isEnabled()) return redisStatus();
        RedisInfo info = redis.withJedis(j -> {
            long start = System.nanoTime();
            String reply = j.ping();
            long latency = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            if (!"PONG".equalsIgnoreCase(reply)) return new RedisInfo("Unavailable", null, redisTls, false, Map.of());
            Map<String, String> fields = new LinkedHashMap<>();
            try {
                String raw = j.info();
                for (String line : raw.split("\\R")) {
                    int colon = line.indexOf(':');
                    if (colon < 1) continue;
                    String key = line.substring(0, colon);
                    if (REDIS_FIELDS.contains(key)) fields.put(key, line.substring(colon + 1).strip());
                }
            } catch (JedisDataException restricted) {
                return new RedisInfo("Connected", latency, redisTls, false, Map.of());
            }
            return new RedisInfo("Connected", latency, redisTls, true, Map.copyOf(fields));
        });
        return info == null ? redisStatus() : info;
    }

    private RedisInfo redisStatus() {
        String status = !redis.isEnabled() ? "Disabled" : redis.isHealthy() ? "Connecting" : "Unavailable";
        return new RedisInfo(status, null, redisTls, false, Map.of());
    }

    private static Long number(String value) {
        try { return value == null ? null : Long.parseLong(value); }
        catch (NumberFormatException invalid) { return null; }
    }

    private static Double decimal(String value) {
        try {
            double number = value == null ? Double.NaN : Double.parseDouble(value);
            return Double.isFinite(number) ? number : null;
        } catch (NumberFormatException invalid) { return null; }
    }

    record State(Local local, List<ServerRow> servers, RedisInfo redis, boolean peerContact, String mysql) {}
    private record Storage(List<Map<String, String>> heartbeats, RedisInfo redis) {}
    record Local(String id, String name, String region, String pluginVersion, String minecraftVersion, long sampledAt,
                 int online, int capacity, Double tps, Double mspt, long heapUsed, long heapMax, int dueling,
                 Integer rankedQueue, List<PlayerRow> players, List<WorldRow> worlds, List<ModuleRow> modules,
                 List<KitRow> kits, List<ArenaRow> arenas) {}
    record ServerRow(String id, String status, Long sampledAt, Long online, Long capacity, Double tps, boolean contact) {}
    record RedisInfo(String status, Long latency, boolean tls, boolean info, Map<String, String> fields) {}
    record PlayerRow(String name, String uuid, String world, int ping, String mode) {}
    record WorldRow(String name, String environment, int players, int chunks) {}
    record ModuleRow(String name, String status) {}
    record KitRow(String name, int slot, boolean build, boolean regeneration) {}
    record ArenaRow(String name, int kits) {}
}
