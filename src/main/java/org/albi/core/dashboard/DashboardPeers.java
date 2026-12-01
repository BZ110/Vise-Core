package org.albi.core.dashboard;

import redis.clients.jedis.Jedis;
import redis.clients.jedis.params.SetParams;

import java.util.Set;
import java.util.UUID;

final class DashboardPeers {
    private static final int REQUEST_SECONDS = 8;
    private static final int RESPONSE_SECONDS = 30;
    private static final long PRESENCE_MS = 15_000;

    private final String prefix;
    private final String self;
    private String lastAnswered;

    DashboardPeers(String namespace, String self) {
        if (!namespace.matches("[a-z0-9][a-z0-9_-]{0,47}") || !validServer(self)) {
            throw new IllegalArgumentException("Dashboard peer namespaces and server IDs need letters, digits, hyphens or underscores.");
        }
        this.prefix = "vise:dashboard:" + namespace + ":";
        this.self = self;
    }

    Set<String> poll(Jedis redis, String snapshot) {
        long now = System.currentTimeMillis();
        String directory = prefix + "peers";
        redis.zadd(directory, now, self);
        redis.expire(directory, 45);
        redis.zremrangeByScore(directory, 0, now - PRESENCE_MS);
        String ticket = redis.get(requestKey(self));
        if (validTicket(ticket) && !ticket.equals(lastAnswered)) {
            redis.set(responseKey(self, ticket), snapshot, SetParams.setParams().ex(RESPONSE_SECONDS));
            lastAnswered = ticket;
        }
        return Set.copyOf(redis.zrevrangeByScore(directory, now + PRESENCE_MS, now - PRESENCE_MS, 0, 250));
    }

    String request(Jedis redis, String server) {
        if (!validServer(server) || self.equals(server)) return null;
        String key = requestKey(server);
        for (int i = 0; i < 2; i++) {
            String ticket = UUID.randomUUID().toString().replace("-", "");
            if ("OK".equals(redis.set(key, ticket, SetParams.setParams().nx().ex(REQUEST_SECONDS)))) return ticket;
            String pending = redis.get(key);
            if (validTicket(pending)) return pending;
        }
        return null;
    }

    String response(Jedis redis, String server, String ticket) {
        if (!validServer(server) || !validTicket(ticket) || self.equals(server)) return null;
        return redis.get(responseKey(server, ticket));
    }

    static boolean validServer(String server) {
        return server != null && server.matches("[a-z0-9][a-z0-9_-]{0,79}");
    }

    static boolean validTicket(String ticket) {
        return ticket != null && ticket.matches("[0-9a-f]{32}");
    }

    private String requestKey(String server) {
        return prefix + "request:" + server;
    }

    private String responseKey(String server, String ticket) {
        return prefix + "response:" + server + ":" + ticket;
    }
}
