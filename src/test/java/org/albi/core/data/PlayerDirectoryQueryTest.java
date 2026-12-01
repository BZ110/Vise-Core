package org.albi.core.data;

import org.albi.core.testing.TestMySql;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PlayerDirectoryQueryTest {
    @Test
    void searchesLiteralNamesAndPaginatesPersistedPlayers() throws Exception {
        var database = TestMySql.database();
        String prefix = UUID.randomUUID().toString().substring(0, 6);
        var ids = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS player_stats (
                        uuid CHAR(36) PRIMARY KEY, player_name VARCHAR(64), stats JSON NOT NULL, main JSON NOT NULL
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                    """);
            try (var insert = connection.prepareStatement("INSERT INTO player_stats (uuid, player_name, stats, main) VALUES (?,?, '{}','{}')")) {
                for (int index = 0; index < ids.size(); index++) {
                    insert.setString(1, ids.get(index).toString());
                    insert.setString(2, prefix + (index == 2 ? "XY" : "_" + index));
                    insert.executeUpdate();
                }
            }
            try {
                var sorted = ids.subList(0, 2).stream().map(UUID::toString).sorted().toList();
                var page = PlayerDirectoryQuery.search(database, true, prefix + "_", null, null, 1);
                assertEquals(sorted.getFirst(), page.getFirst().uuid().toString());
                var next = PlayerDirectoryQuery.search(database, true, prefix + "_", null, page.getFirst().uuid(), 10);
                assertEquals(List.of(sorted.getLast()), next.stream().map(row -> row.uuid().toString()).toList());
                var old = PlayerDirectoryQuery.search(database, false, "", ids.getLast(), null, 10);
                assertEquals(List.of(new StatManagement.PlayerIdentity(ids.getLast(), null)), old);
            } finally {
                try (var delete = connection.prepareStatement("DELETE FROM player_stats WHERE uuid=?")) {
                    for (UUID id : ids) {
                        delete.setString(1, id.toString());
                        delete.executeUpdate();
                    }
                }
            }
        }
    }
}
