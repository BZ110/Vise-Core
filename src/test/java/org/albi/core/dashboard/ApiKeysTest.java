package org.albi.core.dashboard;

import org.bukkit.configuration.MemoryConfiguration;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class ApiKeysTest {
    @Test
    void verifiesOnlyProvisionedDigestsAndKeepsScopesSeparate() throws Exception {
        String reader = "a".repeat(64);
        String operator = "b".repeat(64);
        var config = new MemoryConfiguration();
        config.set("reader.sha256", digest(reader));
        config.set("reader.scopes", List.of("read"));
        config.set("operator.sha256", digest(operator));
        config.set("operator.scopes", List.of("manage", "act"));
        config.set("duplicate.sha256", digest(reader));
        config.set("duplicate.scopes", List.of("manage"));
        var keys = ApiKeys.from(config, Logger.getLogger("test"));

        assertEquals(Set.of(ApiKeys.Scope.READ), keys.authorize("Bearer " + reader));
        assertEquals(Set.of(ApiKeys.Scope.MANAGE, ApiKeys.Scope.ACT), keys.authorize("Bearer " + operator));
        assertTrue(keys.authorize("Bearer " + digest(reader)).isEmpty());
        assertTrue(keys.authorize("Basic " + reader).isEmpty());
        assertTrue(keys.authorize("Bearer " + "c".repeat(64)).isEmpty());
    }

    @Test
    void distinguishesPlayerAndServerMutations() {
        String playerAction = "/api/v1/players/d36f5d09-0f20-4321-a642-6aa562f14d67/actions";
        assertEquals(ApiKeys.Scope.ACT, HttpViseApi.scope("POST", playerAction));
        assertEquals(ApiKeys.Scope.MANAGE, HttpViseApi.scope("POST", "/api/v1/actions/edit-data"));
        assertEquals(ApiKeys.Scope.READ, HttpViseApi.scope("GET", "/api/v1/players"));
        assertTrue(HttpViseApi.matches("/api/v1"));
        assertFalse(HttpViseApi.matches("/api/v10"));
        assertFalse(HttpViseApi.matches("/api/plugin-data"));
    }

    private static String digest(String token) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
    }
}
