package org.albi.core.data;

import javax.sql.DataSource;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

final class PluginDataSql {
    private final DataSource source;
    private final String schema;
    private final String table;

    PluginDataSql(DataSource source, String schema) {
        if (!schema.matches("[a-z0-9_-]{1,64}")) throw new IllegalArgumentException("Invalid plugin data schema name.");
        this.source = source;
        this.schema = schema;
        this.table = "`" + schema + "`.plugin_data";
    }

    void prepare() throws SQLException, IOException {
        try (var connection = source.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS `" + schema + "`");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS %s (
                        id TINYINT NOT NULL PRIMARY KEY,
                        payload LONGBLOB NOT NULL,
                        updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
                            ON UPDATE CURRENT_TIMESTAMP(3)
                    ) ENGINE=InnoDB
                    """.formatted(table));
            try (var insert = connection.prepareStatement("INSERT IGNORE INTO " + table + " (id,payload) VALUES (1,?)")) {
                insert.setBytes(1, PluginDataCodec.pack(Map.of()));
                insert.executeUpdate();
            }
        }
    }

    Map<String, byte[]> read() throws SQLException, IOException {
        try (var connection = source.getConnection()) { return read(connection, false); }
    }

    Result sync(Map<String, byte[]> base, Map<String, byte[]> local, boolean migration) throws SQLException, IOException {
        if (PluginDataCodec.changes(base, local).isEmpty()) return new Result(read(), Set.of());
        try (var connection = source.getConnection()) {
            connection.setAutoCommit(false);
            try {
                Map<String, byte[]> current = read(connection, true);
                Result merged = merge(base, local, current, migration);
                if (!PluginDataCodec.changes(current, merged.records()).isEmpty()) {
                    try (var update = connection.prepareStatement("UPDATE " + table + " SET payload=? WHERE id=1")) {
                        update.setBytes(1, PluginDataCodec.pack(merged.records()));
                        update.executeUpdate();
                    }
                }
                connection.commit();
                return merged;
            } catch (SQLException | IOException | RuntimeException failure) {
                try { connection.rollback(); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
                throw failure;
            }
        }
    }

    static Result merge(Map<String, byte[]> base, Map<String, byte[]> local,
                        Map<String, byte[]> current, boolean migration) {
        Map<String, byte[]> records = new TreeMap<>(current);
        Set<String> conflicts = new TreeSet<>();
        for (String key : PluginDataCodec.changes(base, local)) {
            byte[] wanted = local.get(key);
            if (Arrays.equals(wanted, current.get(key))) continue;
            if (!Arrays.equals(base.get(key), current.get(key))) {
                conflicts.add(key);
            } else if (wanted == null) {
                records.remove(key);
            } else {
                records.put(key, wanted);
            }
        }
        return new Result(migration && !conflicts.isEmpty() ? current : Collections.unmodifiableMap(records),
                Collections.unmodifiableSet(conflicts));
    }

    private Map<String, byte[]> read(Connection connection, boolean lock) throws SQLException, IOException {
        try (var query = connection.createStatement();
             var rows = query.executeQuery("SELECT payload FROM " + table + " WHERE id=1" + (lock ? " FOR UPDATE" : ""))) {
            if (!rows.next()) throw new SQLException("Plugin data storage is not initialized.");
            return PluginDataCodec.unpack(rows.getBytes(1));
        }
    }

    record Result(Map<String, byte[]> records, Set<String> conflicts) {}
}
