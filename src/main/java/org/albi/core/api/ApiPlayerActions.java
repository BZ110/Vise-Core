package org.albi.core.api;

import org.albi.core.Core;
import org.albi.core.modules.Duels.DuelManager;
import org.albi.core.modules.ModuleManager;

import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

final class ApiPlayerActions {
    private static final Pattern PLAYER = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private static final Pattern SHARE_CODE = Pattern.compile("(?:S)?[0-9A-Fa-f]{8}");
    private ApiPlayerActions() {}

    static ViseApi.ActionResult dispatch(Core plugin, UUID id, ViseApi.PlayerAction action, String target) {
        if (id == null || action == null) throw new IllegalArgumentException("A player UUID and action are required.");
        var player = plugin.getServer().getPlayer(id);
        if (player == null) throw new IllegalStateException("That player is not online on this instance.");
        if (!plugin.getExtendedPlayer(player).isReady()) throw new IllegalStateException("That player's profile is still loading.");
        if (action == ViseApi.PlayerAction.LEAVE_QUEUES) {
            requireModule("Duels");
            if (!player.hasPermission("core.queue") && !player.hasPermission("core.ranked")) {
                return new ViseApi.ActionResult(false);
            }
            DuelManager.leaveQueues(player);
            return new ViseApi.ActionResult(true);
        }
        Command spec = command(action);
        if (spec.module() != null) requireModule(spec.module());
        String value = target == null ? "" : target.strip();
        if (spec.target() == null && !value.isEmpty()) throw new IllegalArgumentException("This action takes no target.");
        if (spec.target() != null && !spec.target().matcher(value).matches()) {
            throw new IllegalArgumentException("Provide a valid action target.");
        }
        String[] args;
        if (spec.argument() == null) args = value.isEmpty() ? new String[0] : new String[]{value};
        else args = value.isEmpty() ? new String[]{spec.argument()} : new String[]{spec.argument(), value};
        var command = plugin.getCommand(spec.command());
        if (command == null) throw new IllegalStateException("This action is unavailable.");
        if (!command.testPermissionSilent(player)) return new ViseApi.ActionResult(false);
        return new ViseApi.ActionResult(command.execute(player, spec.command(), args));
    }

    private static void requireModule(String name) {
        if (!ModuleManager.isRunning(name)) throw new IllegalStateException(name + " is unavailable.");
    }

    private static Command command(ViseApi.PlayerAction action) {
        return switch (action) {
            case SPAWN -> new Command("spawn", null, null, null);
            case GOTO -> new Command("goto", null, null, null);
            case TRAVEL_MENU -> new Command("travel", null, null, null);
            case PROFILE_MENU -> new Command("profile", null, null, null);
            case STATS_MENU -> new Command("stats", null, null, null);
            case SETTINGS_MENU -> new Command("settings", null, null, null);
            case COSMETICS_MENU -> new Command("deatheffects", null, null, null);
            case DUEL -> new Command("duel", "Duels", null, PLAYER);
            case ACCEPT_DUEL -> new Command("acceptduel", "Duels", null, PLAYER);
            case SPECTATE -> new Command("spectate", "Duels", null, PLAYER);
            case QUEUE -> new Command("queue", "Duels", null, null);
            case QUICK_QUEUE -> new Command("quickqueue", "Duels", null, null);
            case RANKED_QUEUE -> new Command("rankedqueue", "Duels", null, null);
            case CUSTOM_KITS -> new Command("customkit", "CustomKit", null, null);
            case COPY_KIT -> new Command("copykit", "CustomKit", null, SHARE_CODE);
            case PRACTICE_BOT -> new Command("automatecombat", "Duels", null, null);
            case FFA -> new Command("ffa", "FFA", null, null);
            case LAVA_RISING -> new Command("lavaspawn", "LavaRising", null, null);
            case TOURNAMENT_JOIN -> new Command("tournament", "Tournaments", "join", null);
            case TOURNAMENT_LEAVE -> new Command("tournament", "Tournaments", "leave", null);
            case PARTY_CREATE, PARTY_ACCEPT, PARTY_LEAVE, PARTY_PLAY ->
                    new Command("party", "Party", action.name().substring(6).toLowerCase(Locale.ROOT), null);
            case PARTY_INVITE, PARTY_JOIN ->
                    new Command("party", "Party", action.name().substring(6).toLowerCase(Locale.ROOT), PLAYER);
            case FRIENDS_MENU -> new Command("friends", "Friends", null, null);
            case FRIEND_ADD, FRIEND_ACCEPT, FRIEND_REMOVE ->
                    new Command("friends", "Friends", action.name().substring(7).toLowerCase(Locale.ROOT), PLAYER);
            case RTP -> new Command("rtp", null, null, null);
            case TELEPORT_REQUEST -> new Command("tpa", null, null, PLAYER);
            case TELEPORT_ACCEPT -> new Command("tpaccept", null, null, PLAYER);
            case LEAVE_QUEUES -> throw new IllegalArgumentException("Invalid command action.");
        };
    }

    private record Command(String command, String module, String argument, Pattern target) {}
}
