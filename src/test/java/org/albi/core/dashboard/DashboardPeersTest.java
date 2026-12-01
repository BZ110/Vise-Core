package org.albi.core.dashboard;

import org.junit.jupiter.api.Test;
import redis.clients.jedis.Jedis;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class DashboardPeersTest {
    @Test
    void directsExpiringRequestsToTheSelectedPeerWithinTheNamespace() {
        String port = System.getenv("VISE_TEST_REDIS_PORT");
        assumeTrue(port != null, "Set VISE_TEST_REDIS_PORT to run Redis integration tests.");
        String network = "test-" + UUID.randomUUID();
        var east = new DashboardPeers(network, "east-1");
        var west = new DashboardPeers(network, "west-1");
        var other = new DashboardPeers(network + "-2", "west-1");
        var prefix = "vise:dashboard:" + network + ":";

        try (var redis = new Jedis("127.0.0.1", Integer.parseInt(port))) {
            String ticket = null;
            try {
                assertEquals(Set.of("west-1"), west.poll(redis, "old"));
                assertEquals(Set.of("east-1", "west-1"), east.poll(redis, "east"));
                assertNull(east.request(redis, "east-1"));
                ticket = east.request(redis, "west-1");
                assertTrue(DashboardPeers.validTicket(ticket));
                assertEquals(ticket, east.request(redis, "west-1"));
                assertNull(east.response(redis, "west-1", ticket));
                assertTrue(redis.ttl(prefix + "request:west-1") > 0);

                other.poll(redis, "wrong namespace");
                assertNull(east.response(redis, "west-1", ticket));
                west.poll(redis, "latest west snapshot");
                assertEquals("latest west snapshot", east.response(redis, "west-1", ticket));
                assertTrue(redis.ttl(prefix + "response:west-1:" + ticket) > 0);
                west.poll(redis, "new snapshot");
                assertEquals("latest west snapshot", east.response(redis, "west-1", ticket));
            } finally {
                redis.del(prefix + "peers", prefix + "request:west-1", prefix + "response:west-1:" + ticket,
                        "vise:dashboard:" + network + "-2:peers");
            }
        }
    }
}
