package org.albi.core.dashboard;

import org.bukkit.configuration.ConfigurationSection;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.logging.Logger;

final class ApiKeys {
    enum Scope { READ, MANAGE, ACT }

    private final List<Key> keys;

    private ApiKeys(List<Key> keys) {
        this.keys = List.copyOf(keys);
    }

    static ApiKeys from(ConfigurationSection entries, Logger logger) {
        if (entries == null) return new ApiKeys(List.of());
        var keys = new ArrayList<Key>();
        for (String name : entries.getKeys(false)) {
            var entry = entries.getConfigurationSection(name);
            if (entry == null) continue;
            String value = entry.getString("sha256", "");
            var scopes = EnumSet.noneOf(Scope.class);
            try {
                for (String scope : entry.getStringList("scopes")) scopes.add(Scope.valueOf(scope.toUpperCase(Locale.ROOT)));
                if (!value.matches("[0-9a-fA-F]{64}") || scopes.isEmpty()) throw new IllegalArgumentException();
                byte[] hash = HexFormat.of().parseHex(value);
                if (keys.stream().anyMatch(key -> MessageDigest.isEqual(hash, key.digest()))) throw new IllegalArgumentException();
                keys.add(new Key(hash, Set.copyOf(scopes)));
            } catch (IllegalArgumentException invalid) {
                logger.warning("Ignoring an invalid or duplicate dashboard API key entry. Check its digest and scopes.");
            }
        }
        return new ApiKeys(keys);
    }

    Set<Scope> authorize(String header) {
        if (header == null || header.length() != 71 || !header.regionMatches(true, 0, "Bearer ", 0, 7)) return Set.of();
        String token = header.substring(7);
        if (!token.matches("[0-9a-f]{64}")) return Set.of();
        byte[] digest = sha256(token);
        Set<Scope> scopes = Set.of();
        for (Key key : keys) if (MessageDigest.isEqual(key.digest(), digest)) scopes = key.scopes();
        return scopes;
    }

    private static byte[] sha256(String token) {
        try { return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private record Key(byte[] digest, Set<Scope> scopes) {}
}
