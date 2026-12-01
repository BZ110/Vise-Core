package org.albi.core.api;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Vise Core's API v1. Load this service with Bukkit's ServicesManager after Core enables. */
public interface ViseApi {
    int VERSION = 1;

    CompletableFuture<Server> server();
    CompletableFuture<List<Peer>> peers();
    CompletableFuture<Directory> players(String query, UUID after, int limit);
    CompletableFuture<PlayerProfile> player(UUID player);
    CompletableFuture<List<Standing>> leaderboard(String game, Metric metric, int limit);
    CompletableFuture<Ranked> ranked();
    CompletableFuture<List<Match>> matches(UUID player, int limit);
    CompletableFuture<MatchDetails> match(String id);
    CompletableFuture<SampleWindow> telemetry(String id, TelemetryStream stream, int offset, int limit);
    CompletableFuture<Gameplay> gameplay();
    CompletableFuture<Storage> storage();
    CompletableFuture<DataEditor> data();
    CompletableFuture<Boolean> reloadInterface();
    CompletableFuture<Integer> announce(String message);
    CompletableFuture<String> backupData();
    CompletableFuture<String> migrateData();
    CompletableFuture<String> editData(String id, String version, Map<String, String> fields);
    CompletableFuture<ActionResult> act(UUID player, PlayerAction action, String target);

    enum Metric { RATING, KILLS, DEATHS, WINS, STREAK, ROUNDS, TIME }
    enum TelemetryStream { HITS, PLAYER1_PING, PLAYER2_PING, PLAYER1_CLICKS, PLAYER2_CLICKS, POSITIONS }
    enum PlayerAction {
        SPAWN, GOTO, TRAVEL_MENU, PROFILE_MENU, STATS_MENU, SETTINGS_MENU, COSMETICS_MENU,
        DUEL, ACCEPT_DUEL, SPECTATE, QUEUE, QUICK_QUEUE, RANKED_QUEUE, LEAVE_QUEUES,
        CUSTOM_KITS, COPY_KIT, PRACTICE_BOT, FFA, LAVA_RISING, TOURNAMENT_JOIN, TOURNAMENT_LEAVE,
        PARTY_CREATE, PARTY_INVITE, PARTY_ACCEPT, PARTY_JOIN, PARTY_LEAVE, PARTY_PLAY,
        FRIENDS_MENU, FRIEND_ADD, FRIEND_ACCEPT, FRIEND_REMOVE, RTP, TELEPORT_REQUEST, TELEPORT_ACCEPT
    }

    record Server(String id, String name, String region, String pluginVersion, String minecraftVersion,
                  int online, int capacity, double tps, double mspt, long heapUsed, long heapMax,
                  List<OnlinePlayer> players, List<World> worlds, List<Module> modules) {}
    record OnlinePlayer(UUID uuid, String name, String world, int ping, String mode, List<String> activity) {}
    record World(String name, String environment, int players, int chunks) {}
    record Module(String name, String status) {}
    record Peer(String id, long sampledAt, Integer online, Integer capacity, Double tps, Integer heapUsedMiB) {}
    record Directory(List<PlayerEntry> players, UUID next, boolean persistentAvailable) {}
    record PlayerEntry(UUID uuid, String name, boolean online) {}
    record PlayerProfile(UUID uuid, String name, OnlinePlayer online, boolean profileAvailable, int level,
                         int xp, int xpNeeded, int timePlayed, int friends, int personalKits, boolean visibleStats,
                         String deathEffect, Map<String, String> armorTrims, Map<String, Boolean> preferences,
                         Rating rating, Map<String, Rating> kitRatings, Map<String, GameStats> games,
                         Map<String, FfaStats> ffa, Party party) {}
    record Rating(int elo, String tier, int wins, int losses, int placements, int placementsRequired) {}
    record GameStats(int kills, int deaths, int wins, int winStreak, int roundsPlayed, int timePlayed) {}
    record FfaStats(int kills, int deaths, int winStreak) {}
    record Standing(int rank, UUID uuid, String name, long score) {}
    record Ranked(boolean available, Integer waiting, boolean globalMatchmaking, int startingElo, int placementsRequired,
                  int pointsPerDivision, int divisionsPerTier, int initialRange, int widening, int widenEverySeconds) {}
    record Match(String id, UUID player1, UUID player2, String player1Name, String player2Name, String kit,
                 long startedAt, long endedAt, UUID winner, int eloChange1, int eloChange2, boolean flagged) {}
    record MatchDetails(Match match, String flagReason, Fighter fighter1, Fighter fighter2,
                        int hitCount, Double averageReach, Double maximumReach) {}
    record Fighter(double damage, int clicks, int maxCombo, Double averagePing) {}
    record SampleWindow(String matchId, TelemetryStream stream, int total, Integer next, List<String> columns,
                        List<TelemetryPoint> points) {}
    record TelemetryPoint(long timestamp, UUID player, List<Double> values) {}
    record Gameplay(List<Kit> kits, List<Arena> arenas, List<Ffa> ffa, List<LavaArena> lavaRising,
                    List<Category> customKitCategories, List<Party> parties, List<Tournament> tournaments,
                    List<Location> destinations, List<String> practicePresets, List<String> deathEffects,
                    boolean antiGhostArrow, boolean knockbackSynchronization, boolean networkChat) {}
    record Kit(String name, int slot, boolean build, boolean regeneration, boolean healthIndicators, boolean loseHunger,
               int inventorySlots, int enderChestSlots, Integer rankedWaiting) {}
    record Arena(String name, boolean enabled, boolean polar, int maxArenas, List<String> allowedKits,
                 List<String> rankedKits) {}
    record Ffa(String kit, String world, boolean build, boolean regeneration, boolean healthIndicators,
               boolean loseHunger, List<Location> spawns) {}
    record LavaArena(String name, String schematic, Location spawn) {}
    record Category(String name, int slot, int items) {}
    record Party(UUID leader, List<UUID> members, int capacity, boolean open, boolean shuffle, boolean autoBalance) {}
    record Tournament(String id, String kit, String state, int round, int teamSize, int capacity,
                      int participants, int activeMatches, int completedMatches) {}
    record Location(String name, String world, double x, double y, double z, double yaw, double pitch) {}
    record Storage(String mysql, String redis, String pluginData, String schema, boolean shared, long lastBackup,
                   List<String> conflictingEntries, List<String> restartEntries) {}
    record DataEditor(DataBackend storage, List<String> worlds, List<EditableEntry> entries) {}
    record DataBackend(String backend, String schema, boolean shared, long lastBackup, boolean busy, String error,
                       List<String> conflicts, List<String> restartEntries) {}
    record EditableEntry(String id, String group, String name, List<EditableField> fields, String version) {}
    record EditableField(String key, String label, String kind, String value) {}
    record ActionResult(boolean dispatched) {}
}
