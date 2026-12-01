package org.albi.core.api;

import net.kyori.adventure.text.Component;
import org.albi.core.Core;
import org.albi.core.data.MainPlayer;
import org.albi.core.data.StatManagement;
import org.albi.core.managers.cosmetics.DeathEffect;
import org.albi.core.managers.cosmetics.DeathEffectManager;
import org.albi.core.modules.CustomKit.helpers.CustomKitCategory;
import org.albi.core.modules.Duels.AutomatedCombat.BotPreset;
import org.albi.core.modules.Duels.DuelManager;
import org.albi.core.modules.Duels.queue.RankedQueueModule;
import org.albi.core.modules.Duels.ranked.RankedMatchRecord;
import org.albi.core.modules.Duels.ranked.RankedRules;
import org.albi.core.modules.Duels.ranked.RankedStats;
import org.albi.core.modules.FFA.helpers.FFAStorage;
import org.albi.core.modules.LavaRising.helpers.LavaRisingStorage;
import org.albi.core.modules.ModuleManager;
import org.albi.core.modules.Tournaments.TournamentManager;
import org.albi.core.serializable.SerializableLocation;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import java.util.function.Function;

public final class PaperViseApi implements ViseApi, AutoCloseable {
    private static final String DESTINATIONS = "gotoLocations:73b35c83-19fa-46d1-b6fe-e8ea2f144c72";
    private static final Comparator<PlayerEntry> BY_ID = Comparator.comparing(row -> row.uuid().toString());
    private final Core plugin;
    private final PluginDataEditor editor;
    private final ExecutorService queries = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(24), Thread.ofPlatform().daemon().name("vise-api-", 1).factory());
    private final Set<CompletableFuture<?>> pending = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    public PaperViseApi(Core plugin) {
        this.plugin = plugin;
        this.editor = new PluginDataEditor(plugin);
    }

    @Override
    public CompletableFuture<Server> server() {
        return main(() -> {
            var paper = plugin.getServer();
            var config = plugin.getConfig();
            var modules = config.getConfigurationSection("modules");
            List<Module> active = modules == null ? List.of() : modules.getKeys(false).stream().sorted()
                    .map(key -> new Module(key, ModuleManager.isRunning(key) ? "running"
                            : modules.getBoolean(key) ? "unavailable" : "disabled")).toList();
            Runtime runtime = Runtime.getRuntime();
            return new Server(plugin.getServerName().toLowerCase(Locale.ROOT), config.getString("name", "Vise Core"),
                    config.getString("region", "EU"), plugin.getPluginMeta().getVersion(), paper.getMinecraftVersion(),
                    paper.getOnlinePlayers().size(), paper.getMaxPlayers(), finite(paper.getTPS()[0]),
                    finite(paper.getAverageTickTime()), runtime.totalMemory() - runtime.freeMemory(), runtime.maxMemory(),
                    paper.getOnlinePlayers().stream().map(this::online).sorted(Comparator.comparing(OnlinePlayer::name)).toList(),
                    paper.getWorlds().stream().map(world -> new World(world.getName(), world.getEnvironment().name(),
                            world.getPlayerCount(), world.getChunkCount())).toList(), active);
        });
    }

    @Override
    public CompletableFuture<List<Peer>> peers() {
        return blocking(() -> StatManagement.getSharedState().healthSnapshots().stream()
                .filter(row -> row.get("server") != null && integer(row.get("timestamp_ms")) != null)
                .map(row -> new Peer(row.get("server"), integer(row.get("timestamp_ms")),
                        smallInteger(row.get("players_online")), smallInteger(row.get("players_max")),
                        decimal(row.get("tps_1m")), smallInteger(row.get("mem_used_mb"))))
                .sorted(Comparator.comparing(Peer::id)).toList());
    }

    @Override
    public CompletableFuture<Directory> players(String query, UUID after, int limit) {
        String text = query == null ? "" : query.strip();
        UUID exact = uuid(text);
        if (exact == null && !text.matches("[A-Za-z0-9_]{0,16}")) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Search by a Minecraft name prefix or a UUID."));
        }
        if (limit < 1 || limit > 100) return badLimit();
        return main(() -> plugin.getServer().getOnlinePlayers().stream()
                .map(player -> new PlayerEntry(player.getUniqueId(), player.getName(), true)).toList())
                .thenCompose(live -> blocking(() -> {
                    var stored = StatManagement.searchPlayers(text, exact, after, limit + 1);
                    Map<UUID, PlayerEntry> found = new HashMap<>();
                    for (var row : stored.players()) {
                        found.put(row.uuid(), new PlayerEntry(row.uuid(), row.name(), false));
                    }
                    String prefix = text.toLowerCase(Locale.ROOT);
                    for (var player : live) {
                        if (after != null && player.uuid().toString().compareTo(after.toString()) <= 0) continue;
                        if (found.containsKey(player.uuid()) || (exact != null ? exact.equals(player.uuid())
                                : player.name().toLowerCase(Locale.ROOT).startsWith(prefix))) found.put(player.uuid(), player);
                    }
                    var page = found.values().stream().sorted(BY_ID).limit(limit + 1L).toList();
                    UUID next = page.size() > limit ? page.get(limit - 1).uuid() : null;
                    return new Directory(page.stream().limit(limit).toList(), next, stored.available());
                }));
    }

    @Override
    public CompletableFuture<PlayerProfile> player(UUID id) {
        if (id == null) return CompletableFuture.failedFuture(new IllegalArgumentException("A player UUID is required."));
        return blocking(() -> StatManagement.inspectPlayer(id)).thenCompose(saved -> main(() -> {
            Player player = plugin.getServer().getPlayer(id);
            if (player == null && saved == null) return null;
            var manager = plugin.getPartyManager();
            Party party = manager != null && player != null ? party(manager.getParty(player)) : null;
            String name = player != null ? player.getName() : saved.name();
            var live = player == null ? null : online(player);
            var stats = new TreeMap<String, GameStats>();
            if (saved != null && saved.stats() != null) {
                synchronized (saved.stats()) {
                    saved.stats().all().forEach((key, row) -> stats.put(key,
                            new GameStats(row.kills(), row.deaths(), row.wins(), row.winStreak(), row.roundsPlayed(), row.timePlayed())));
                }
            }
            MainPlayer profile = saved == null ? null : saved.main();
            if (profile == null) return new PlayerProfile(id, name, live, false, 0, 0, 0, 0, 0, 0,
                    true, null, Map.of(), Map.of(), null, Map.of(), Map.copyOf(stats), Map.of(), party);
            synchronized (profile) {
                Map<String, Rating> ranked = new TreeMap<>();
                profile.rankedKitNames().forEach(kit -> ranked.put(kit, rating(profile.getKitRankedStats(kit))));
                Map<String, FfaStats> ffa = new TreeMap<>();
                profile.ffaKitNames().forEach(kit -> ffa.put(kit,
                        new FfaStats(profile.getFFAKills(kit), profile.getFFADeaths(kit), profile.getFFAWinstreak(kit))));
                return new PlayerProfile(id, name, live, true, profile.level(), profile.xp(), profile.xpNeeded(),
                        profile.timePlayed(), profile.getFriends().size(), (int) Arrays.stream(profile.getKits()).filter(Objects::nonNull).count(),
                        profile.visibleStats(), profile.getDeathEffect(), Map.copyOf(profile.getArmorTrims()),
                        Map.of("duelInvites", profile.duelInvites(), "partyInvites", profile.partyInvites(),
                                "friendRequests", profile.friendRequests(), "spectators", profile.allowSpectators(),
                                "elytra", profile.elytra(), "globalChat", profile.isGlobalChat(), "chatMentions", profile.chatMentions()),
                        rating(profile.getOverallRankedStats()), Map.copyOf(ranked), Map.copyOf(stats), Map.copyOf(ffa), party);
            }
        }));
    }

    @Override
    public CompletableFuture<List<Standing>> leaderboard(String game, Metric metric, int limit) {
        if (limit < 1 || limit > 100) return badLimit();
        if (metric == null || (metric != Metric.RATING && (game == null || !game.matches("[A-Za-z0-9_. -]{1,64}")))) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Select a metric and a valid game name for game statistics."));
        }
        return blocking(() -> {
            var rows = metric == Metric.RATING ? StatManagement.rankedLeaderboard(limit)
                    : StatManagement.leaderboard(game, StatManagement.Field.valueOf(metric.name()), limit);
            var output = new ArrayList<Standing>(rows.size());
            for (var row : rows) output.add(new Standing(output.size() + 1, row.uuid(), row.name(), row.score()));
            return List.copyOf(output);
        });
    }

    @Override
    public CompletableFuture<Ranked> ranked() {
        return main(() -> {
            var rules = RankedRules.current();
            var queue = rankedQueue();
            return new Ranked(queue != null, queue == null ? null : queue.getTotalQueued(),
                    queue != null && DuelManager.getMatchmaking() != null, rules.startingElo(), rules.placementMatches(),
                    rules.pointsPerDivision(), rules.divisionsPerTier(), rules.initialRange(), rules.widening(), rules.widenEverySeconds());
        });
    }

    @Override
    public CompletableFuture<List<Match>> matches(UUID player, int limit) {
        if (limit < 1 || limit > 100) return badLimit();
        return blocking(() -> StatManagement.matchSummaries(player, limit).stream().map(PaperViseApi::summary).toList());
    }

    @Override
    public CompletableFuture<MatchDetails> match(String id) {
        if (!validMatchId(id)) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("A match ID must be eight alphanumeric characters."));
        }
        return blocking(() -> {
            RankedMatchRecord match = StatManagement.loadMatchRecord(id.toUpperCase(Locale.ROOT));
            if (match == null) return null;
            var hits = list(match.getHits());
            var reach = hits.stream().mapToDouble(RankedMatchRecord.HitRecord::distance).filter(Double::isFinite).summaryStatistics();
            var one = new Fighter(finite(match.getDamage1()), list(match.getClicks1()).size(),
                    match.getMaxCombo1(), averagePing(match.getPings1()));
            var two = new Fighter(finite(match.getDamage2()), list(match.getClicks2()).size(),
                    match.getMaxCombo2(), averagePing(match.getPings2()));
            return new MatchDetails(summary(match), match.getSuspicionReason(), one, two, hits.size(),
                    reach.getCount() == 0 ? null : reach.getAverage(), reach.getCount() == 0 ? null : reach.getMax());
        });
    }

    @Override
    public CompletableFuture<SampleWindow> telemetry(String id, TelemetryStream stream, int offset, int limit) {
        if (!validMatchId(id) || stream == null || offset < 0 || limit < 1 || limit > 100) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Provide a match ID, telemetry stream, nonnegative offset and limit from 1 to 100."));
        }
        return blocking(() -> {
            var record = StatManagement.loadMatchRecord(id.toUpperCase(Locale.ROOT));
            if (record == null) return null;
            return switch (stream) {
                case HITS -> window(record, stream, list(record.getHits()), offset, limit,
                        List.of("distance", "yaw", "pitch", "yDifference"), hit -> point(hit.timestamp(), hit.attacker(),
                                hit.distance(), hit.yaw(), hit.pitch(), hit.yDiff()));
                case PLAYER1_PING -> window(record, stream, list(record.getPings1()), offset, limit, List.of("ping"),
                        ping -> point(ping.timestamp(), record.getPlayer1(), ping.ping()));
                case PLAYER2_PING -> window(record, stream, list(record.getPings2()), offset, limit, List.of("ping"),
                        ping -> point(ping.timestamp(), record.getPlayer2(), ping.ping()));
                case PLAYER1_CLICKS -> window(record, stream, list(record.getClicks1()), offset, limit, List.of(),
                        at -> point(at, record.getPlayer1()));
                case PLAYER2_CLICKS -> window(record, stream, list(record.getClicks2()), offset, limit, List.of(),
                        at -> point(at, record.getPlayer2()));
                case POSITIONS -> window(record, stream, list(record.getSnapshots()), offset, limit,
                        List.of("p1X", "p1Y", "p1Z", "p1Health", "p1Ping", "p2X", "p2Y", "p2Z", "p2Health", "p2Ping"),
                        s -> point(s.timestamp(), null, s.p1X(), s.p1Y(), s.p1Z(), s.p1H(), s.p1P(),
                                s.p2X(), s.p2Y(), s.p2Z(), s.p2H(), s.p2P()));
            };
        });
    }

    private static <T> SampleWindow window(RankedMatchRecord record, TelemetryStream stream, List<T> values,
                                           int offset, int limit, List<String> columns, Function<T, TelemetryPoint> decode) {
        int from = Math.min(offset, values.size());
        int to = (int) Math.min((long) from + limit, values.size());
        return new SampleWindow(record.getMatchId(), stream, values.size(), to < values.size() ? to : null,
                columns, values.subList(from, to).stream().map(decode).toList());
    }

    private static TelemetryPoint point(long timestamp, UUID player, double... values) {
        return new TelemetryPoint(timestamp, player, Arrays.stream(values).map(PaperViseApi::finite).boxed().toList());
    }

    private static boolean validMatchId(String id) { return id != null && id.matches("[A-Za-z0-9]{8}"); }

    @Override
    public CompletableFuture<Gameplay> gameplay() {
        return main(() -> {
            var data = plugin.getData();
            var duels = data.get("duelStorage") instanceof org.albi.core.modules.Duels.helpers.DuelStorage storage ? storage : null;
            var queue = rankedQueue();
            List<Kit> kits = duels == null ? List.of() : duels.getAllKits().stream().filter(Objects::nonNull).map(kit ->
                    new Kit(kit.getName(), kit.getSlot(), kit.isBuild(), kit.isNaturalRegen(), kit.isHealthIndics(),
                            kit.isLoseHunger(), kit.getInventory() == null ? 0 : kit.getInventory().size(),
                            kit.getEnderChest() == null ? 0 : kit.getEnderChest().size(), queue == null ? null : queue.getQueued(kit))).toList();
            List<Arena> arenas = duels == null ? List.of() : duels.getAllArenas().stream().filter(Objects::nonNull).map(arena ->
                    new Arena(arena.getName(), !arena.deactivated, arena.isPolarArena(), arena.getMaxArenas(),
                            list(arena.getAllowedKits()).stream().filter(Objects::nonNull)
                                    .map(org.albi.core.modules.Duels.helpers.Kit::getName).filter(Objects::nonNull).toList(),
                            duels.getRankedArenas().entrySet().stream().filter(entry -> list(entry.getValue()).contains(arena.getName()))
                                    .map(Map.Entry::getKey).sorted().toList())).toList();
            List<Ffa> ffa = data.get("ffa:storage") instanceof FFAStorage storage ? storage.allSetups().stream()
                    .map(setup -> new Ffa(setup.getKitName(), setup.getWorldName(), setup.isAllowBuild(), setup.isNaturalRegen(),
                            setup.isHealthIndicators(), setup.isLoseHunger(), setup.getSpots().entrySet().stream()
                            .filter(entry -> entry.getValue() != null && entry.getValue().getLocation() != null)
                            .sorted(Map.Entry.comparingByKey()).map(entry -> location(String.valueOf(entry.getKey()),
                                    entry.getValue().getLocation())).toList())).toList() : List.of();
            List<LavaArena> lava = data.get("lavastor") instanceof LavaRisingStorage storage ? storage.lavaArenas.stream()
                    .filter(Objects::nonNull).map(arena -> new LavaArena(arena.getName(), arena.getSchematic(),
                            location(arena.getName(), arena.getSpawn()))).toList() : List.of();
            List<Category> categories = data.get("customKitCategories") instanceof Map<?, ?> map ? map.values().stream()
                    .filter(CustomKitCategory.class::isInstance).map(CustomKitCategory.class::cast)
                    .map(category -> new Category(category.getName(), category.getSlot(), category.getItems().size())).toList() : List.of();
            var partyManager = plugin.getPartyManager();
            List<Party> parties = partyManager == null ? List.of() : plugin.getServer().getOnlinePlayers().stream()
                    .map(partyManager::getParty).filter(Objects::nonNull).distinct().map(PaperViseApi::party).toList();
            var tournament = ModuleManager.getModule(TournamentManager.class);
            List<Tournament> tournaments = tournament == null ? List.of() : tournament.getActiveTournaments().entrySet().stream()
                    .map(entry -> {
                        var session = entry.getValue();
                        return new Tournament(entry.getKey(), session.getKit().getName(), session.getState().name(),
                                session.getCurrentRound(), session.getTeamSize(), session.getMaxTeams(),
                                session.getParticipants().size(), session.getActiveDuels().size(), session.getCompletedMatches().size());
                    }).toList();
            var destinations = new ArrayList<Location>();
            if (data.get("spawn") instanceof SerializableLocation saved) destinations.add(location("lobby", saved));
            if (data.get("lavaspawn") instanceof SerializableLocation saved) destinations.add(location("lava-rising", saved));
            if (data.get(DESTINATIONS) instanceof Map<?, ?> map) {
                map.forEach((key, value) -> {
                    if (key instanceof Integer slot && value instanceof SerializableLocation saved) {
                        destinations.add(location("goto-" + slot, saved));
                    }
                });
            }
            return new Gameplay(kits, arenas, ffa, lava, categories, parties, tournaments, List.copyOf(destinations),
                    Arrays.stream(BotPreset.values()).map(Enum::name).toList(),
                    Arrays.stream(DeathEffect.values()).filter(effect -> DeathEffectManager.isEnabled(plugin, effect)).map(Enum::name).toList(),
                    ModuleManager.isRunning("AntiGhostArrow"), ModuleManager.isRunning("KnockbackSynchronization"),
                    plugin.getConfig().getBoolean("network.global_chat", true));
        });
    }

    @Override
    public CompletableFuture<Storage> storage() {
        return main(() -> {
            var data = plugin.getPluginDataStorage().status();
            var redis = StatManagement.getRedis();
            return new Storage(StatManagement.isSqlReady() ? "connected" : "recovery", !redis.isEnabled()
                    ? "disabled" : redis.isHealthy() ? "connected" : "unavailable",
                    data.backend(), data.schema(), data.shared(), data.lastBackup(), data.conflicts(), data.restartEntries());
        });
    }

    @Override
    public CompletableFuture<DataEditor> data() { return main(editor::read); }

    @Override
    public CompletableFuture<Boolean> reloadInterface() {
        return main(() -> plugin.loadInterfaceFiles(false));
    }

    @Override
    public CompletableFuture<Integer> announce(String message) {
        if (message == null || message.isBlank() || message.length() > 200 || message.codePoints().anyMatch(Character::isISOControl)) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Enter a one-line announcement of up to 200 characters."));
        }
        return main(() -> {
            var players = plugin.getServer().getOnlinePlayers();
            var text = Component.text(message.strip());
            players.forEach(player -> player.sendMessage(text));
            plugin.getLogger().info("Vise API announcement delivered to " + players.size() + " local players.");
            return players.size();
        });
    }

    @Override
    public CompletableFuture<String> backupData() {
        return main(() -> plugin.getPluginDataStorage().backup()).thenCompose(result -> result);
    }

    @Override
    public CompletableFuture<String> migrateData() {
        return main(() -> plugin.getPluginDataStorage().migrate()).thenCompose(result -> result);
    }

    @Override
    public CompletableFuture<String> editData(String id, String version, Map<String, String> fields) {
        if (id == null || version == null || fields == null || fields.entrySet().stream()
                .anyMatch(entry -> entry.getKey() == null || entry.getValue() == null)) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Provide the record ID, version, and fields."));
        }
        var values = Map.copyOf(fields);
        return main(() -> editor.edit(id, version, values)).thenCompose(result -> result);
    }

    @Override
    public CompletableFuture<ActionResult> act(UUID player, PlayerAction action, String target) {
        return main(() -> ApiPlayerActions.dispatch(plugin, player, action, target));
    }

    private OnlinePlayer online(Player player) {
        var extended = plugin.getExtendedPlayer(player);
        List<String> activity = new ArrayList<>();
        if (extended.getPlayerDuelInstance() != null) activity.add("duel");
        if (extended.isSpectating()) activity.add("spectating");
        if (extended.isLavaRisingEvent()) activity.add("lava_rising");
        if (extended.getLastFFAWorlName() != null && extended.getLastFFAWorlName().equals(player.getWorld().getName())) activity.add("ffa");
        var ranked = rankedQueue();
        if (ranked != null && ranked.isInQueue(player)) activity.add("ranked_queue");
        var casual = ModuleManager.isRunning("Duels") ? DuelManager.getDuelQueueModule() : null;
        if (casual != null && casual.isInQueue(player)) activity.add("casual_queue");
        if (plugin.getPartyManager() != null && plugin.getPartyManager().isInParty(player)) activity.add("party");
        return new OnlinePlayer(player.getUniqueId(), player.getName(), player.getWorld().getName(), player.getPing(),
                player.getGameMode().name().toLowerCase(Locale.ROOT), List.copyOf(activity));
    }

    private static RankedQueueModule rankedQueue() {
        return ModuleManager.isRunning("Duels") ? DuelManager.getRankedQueueModule() : null;
    }

    private static Party party(org.albi.core.modules.Party.helpers.Party party) {
        return party == null ? null : new Party(party.getLeader(), party.getMembers().stream().sorted().toList(),
                party.getMax(), party.isOpen(), party.isShuffle(), party.isAutoBalance());
    }

    private static Location location(String name, SerializableLocation saved) {
        return saved == null ? null : new Location(name, saved.getWorldName(), finite(saved.getX()), finite(saved.getY()),
                finite(saved.getZ()), finite(saved.getYaw()), finite(saved.getPitch()));
    }

    private static Rating rating(RankedStats stats) {
        return new Rating(stats.getElo(), ChatColor.stripColor(stats.getTierDisplay()), stats.getWins(), stats.getLosses(),
                stats.getPlacementMatches(), RankedRules.current().placementMatches());
    }

    private static Match summary(RankedMatchRecord match) {
        return new Match(match.getMatchId(), match.getPlayer1(), match.getPlayer2(), match.getPlayer1Name(), match.getPlayer2Name(),
                match.getKitName(), match.getStartTime(), match.getEndTime(), match.getWinner(), match.getEloChange1(),
                match.getEloChange2(), match.isSuspicious());
    }

    private static Double averagePing(List<RankedMatchRecord.PingRecord> data) {
        var average = list(data).stream().mapToInt(RankedMatchRecord.PingRecord::ping).average();
        return average.isPresent() ? average.getAsDouble() : null;
    }

    private static <T> List<T> list(List<T> data) { return data == null ? List.of() : data; }
    private static <T> CompletableFuture<T> badLimit() {
        return CompletableFuture.failedFuture(new IllegalArgumentException("limit must be between 1 and 100."));
    }
    private static double finite(double value) { return Double.isFinite(value) ? value : 0; }
    private static UUID uuid(String value) {
        try { return value.length() == 36 ? UUID.fromString(value) : null; }
        catch (IllegalArgumentException invalid) { return null; }
    }
    private static Long integer(String value) {
        try { return value == null ? null : Long.parseLong(value); }
        catch (NumberFormatException invalid) { return null; }
    }
    private static Integer smallInteger(String value) {
        Long number = integer(value);
        return number != null && number >= Integer.MIN_VALUE && number <= Integer.MAX_VALUE ? number.intValue() : null;
    }
    private static Double decimal(String value) {
        try {
            double result = value == null ? Double.NaN : Double.parseDouble(value);
            return Double.isFinite(result) ? result : null;
        } catch (NumberFormatException invalid) { return null; }
    }

    private <T> CompletableFuture<T> main(Supplier<T> action) {
        return submit(action, task -> {
            if (Bukkit.isPrimaryThread()) task.run();
            else plugin.getServer().getScheduler().runTask(plugin, task);
        });
    }

    private <T> CompletableFuture<T> blocking(Supplier<T> action) { return submit(action, queries); }

    private <T> CompletableFuture<T> submit(Supplier<T> action, Executor executor) {
        var future = new CompletableFuture<T>();
        if (closed) return CompletableFuture.failedFuture(new IllegalStateException("Vise Core API is unavailable."));
        pending.add(future);
        future.whenComplete((result, failure) -> pending.remove(future));
        if (closed) future.completeExceptionally(new IllegalStateException("Vise Core API is unavailable."));
        try {
            executor.execute(() -> {
                if (future.isDone()) return;
                try { future.complete(action.get()); }
                catch (RuntimeException failure) { future.completeExceptionally(failure); }
            });
        } catch (RuntimeException failure) {
            future.completeExceptionally(failure);
        }
        return future;
    }

    @Override
    public void close() {
        closed = true;
        pending.forEach(future -> future.completeExceptionally(new IllegalStateException("Vise Core API is unavailable.")));
        queries.shutdownNow();
    }
}
