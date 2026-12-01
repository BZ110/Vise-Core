package org.albi.core.data;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class PlayerDirectoryQuery {
    private PlayerDirectoryQuery() {}

    static List<StatManagement.PlayerIdentity> search(DataSource source, boolean names, String prefix,
                                                     UUID exact, UUID after, int limit) throws SQLException {
        if (!names && !prefix.isEmpty() && exact == null) return List.of();
        String field = names ? "player_name" : "NULL";
        String condition = exact != null ? " AND uuid=?" : prefix.isEmpty() ? "" : " AND player_name LIKE ? ESCAPE '!'";
        String cursor = after == null ? "" : " AND uuid>?";
        try (var connection = source.getConnection();
             var query = connection.prepareStatement("SELECT uuid," + field
                     + " FROM player_stats WHERE 1=1" + condition + cursor + " ORDER BY uuid LIMIT ?")) {
            int parameter = 1;
            if (exact != null) query.setString(parameter++, exact.toString());
            else if (!prefix.isEmpty()) query.setString(parameter++, prefix.replace("!", "!!").replace("_", "!_").replace("%", "!%") + "%");
            if (after != null) query.setString(parameter++, after.toString());
            query.setInt(parameter, limit);
            try (var rows = query.executeQuery()) {
                List<StatManagement.PlayerIdentity> players = new ArrayList<>();
                while (rows.next()) players.add(new StatManagement.PlayerIdentity(UUID.fromString(rows.getString(1)), rows.getString(2)));
                return List.copyOf(players);
            }
        }
    }
}
