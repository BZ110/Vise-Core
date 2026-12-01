package org.albi.core.dashboard;

import com.sun.net.httpserver.Headers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class DashboardSecurityTest {
    private static final Logger LOGGER = Logger.getLogger(DashboardSecurityTest.class.getName());

    @TempDir
    Path directory;

    @Test
    void provisionsAndReplacesTheBootstrapPassword() throws Exception {
        var passwords = new DashboardPasswords(directory, LOGGER);
        Path initialFile = directory.resolve(DashboardPasswords.INITIAL_FILE);
        Path verifierFile = directory.resolve(DashboardPasswords.VERIFIER_FILE);
        String initial = Files.readString(initialFile).strip();
        assertTrue(initial.matches("[0-9a-f]{32}"));
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(initial.getBytes(StandardCharsets.UTF_8));
        assertEquals("sha256:" + HexFormat.of().formatHex(hash), Files.readString(verifierFile).strip());
        if (Files.getFileStore(directory).supportsFileAttributeView("posix")) {
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(initialFile));
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(verifierFile));
        }
        assertTrue(new DashboardPasswords(directory, LOGGER).matches(initial));

        var auth = new DashboardAuth(passwords, Clock.systemUTC());
        var address = InetAddress.getLoopbackAddress();
        String first = auth.login(address, initial).token();
        String second = auth.login(address, initial).token();
        assertEquals(DashboardAuth.Access.CHANGE_PASSWORD, auth.access(first));
        assertThrows(IllegalArgumentException.class, () -> auth.changeInitialPassword(first, initial));
        assertThrows(IllegalArgumentException.class, () -> auth.changeInitialPassword(first, "too short"));
        String newPassword = "a long dashboard passphrase 🔑";
        String updated = auth.changeInitialPassword(first, newPassword);

        assertEquals(DashboardAuth.Access.SIGNED_OUT, auth.access(first));
        assertEquals(DashboardAuth.Access.SIGNED_OUT, auth.access(second));
        assertEquals(DashboardAuth.Access.SIGNED_IN, auth.access(updated));
        assertFalse(Files.exists(initialFile));
        assertTrue(Files.readString(verifierFile).startsWith("pbkdf2-sha256:"));
        var reopened = new DashboardPasswords(directory, LOGGER);
        assertTrue(reopened.matches(newPassword));
        assertFalse(reopened.matches(initial));
    }

    @Test
    void locksOnlyTheFailingAddressForAnHour() throws Exception {
        var clock = new TestClock();
        var auth = new DashboardAuth(new DashboardPasswords(directory, LOGGER), clock);
        String initial = Files.readString(directory.resolve(DashboardPasswords.INITIAL_FILE)).strip();
        InetAddress failingAddress = InetAddress.getByName("192.0.2.1");
        InetAddress otherAddress = InetAddress.getByName("192.0.2.2");

        for (int i = 0; i < 4; i++) {
            var failure = auth.login(failingAddress, "wrong");
            assertNull(failure.token());
            assertEquals(0, failure.retryAfter());
        }
        assertEquals(3600, auth.login(failingAddress, "wrong").retryAfter());
        assertNull(auth.login(failingAddress, initial).token());
        assertNotNull(auth.login(otherAddress, initial).token());

        clock.advance(Duration.ofMinutes(59).plusSeconds(59).plusMillis(900));
        assertEquals(1, auth.login(failingAddress, initial).retryAfter());
        clock.advance(Duration.ofMillis(100));
        assertNotNull(auth.login(failingAddress, initial).token());
    }

    @Test
    void clearsFailuresOnSuccessAndExpiresSessions() throws Exception {
        var clock = new TestClock();
        var auth = new DashboardAuth(new DashboardPasswords(directory, LOGGER), clock);
        String initial = Files.readString(directory.resolve(DashboardPasswords.INITIAL_FILE)).strip();
        InetAddress address = InetAddress.getLoopbackAddress();
        for (int i = 0; i < 4; i++) auth.login(address, "wrong");
        String token = auth.login(address, initial).token();
        assertEquals(0, auth.login(address, "wrong").retryAfter());
        assertEquals(DashboardAuth.Access.CHANGE_PASSWORD, auth.access(token));

        clock.advance(DashboardAuth.SESSION_TIME);
        assertEquals(DashboardAuth.Access.SIGNED_OUT, auth.access(token));
    }

    @Test
    void acceptsTheCloudflareClientIpOnlyFromTrustedHttpsPeers() throws Exception {
        Files.writeString(directory.resolve(DashboardNetwork.CLOUDFLARE_IPS_FILE), "192.0.2.0/25\n2001:db8::/32\n");
        var network = new DashboardNetwork("dashboard.example.test", true, directory);
        var headers = new Headers();
        headers.set("CF-Connecting-IP", "2001:db8:1::1");
        headers.set("X-Forwarded-Proto", "https");
        InetAddress client = InetAddress.getByName("2001:db8:1::1");
        InetAddress proxy = InetAddress.getByName("192.0.2.127");
        InetAddress outsider = InetAddress.getByName("192.0.2.128");
        assertEquals(client, network.clientAddress(proxy, headers));
        assertEquals(client, network.clientAddress(InetAddress.getByName("2001:db8::1"), headers));
        assertNull(network.clientAddress(outsider, headers));
        assertEquals(outsider, new DashboardNetwork("", false, directory).clientAddress(outsider, headers));

        headers.set("X-Forwarded-Proto", "http");
        assertNull(network.clientAddress(proxy, headers));
        headers.set("X-Forwarded-Proto", "https");
        headers.add("CF-Connecting-IP", "192.0.2.1");
        assertNull(network.clientAddress(proxy, headers));
    }

    @Test
    void checksTheConfiguredHostAndNormalizesTheDefaultHttpsPort() throws Exception {
        var network = new DashboardNetwork("dashboard.example.test", false, directory);
        var headers = new Headers();
        headers.set("Host", "Dashboard.Example.Test:443");
        assertEquals("https://dashboard.example.test", network.requestOrigin(headers));
        headers.set("Host", "dashboard.example.test:8443");
        assertEquals("https://dashboard.example.test:8443", network.requestOrigin(headers));
        headers.set("Host", "other.example.test");
        assertNull(network.requestOrigin(headers));
        headers.set("Host", "dashboard.example.test@other.example.test");
        assertNull(network.requestOrigin(headers));
    }

    private static final class TestClock extends Clock {
        private Instant now = Instant.EPOCH;

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(now, zone);
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
