package org.albi.core.dashboard;

import java.io.IOException;
import java.net.InetAddress;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

final class DashboardAuth {
    private static final int MAX_FAILURES = 5;
    private static final int MAX_TRACKED_IPS = 4096;
    private static final int MAX_SESSIONS = 32;
    static final Duration SESSION_TIME = Duration.ofHours(8);
    private static final Duration LOCKOUT_TIME = Duration.ofHours(1);

    private final DashboardPasswords passwords;
    private final Clock clock;
    private final Map<InetAddress, Attempts> failures = new HashMap<>();
    private final LinkedHashMap<String, Instant> sessions = new LinkedHashMap<>();

    DashboardAuth(DashboardPasswords passwords, Clock clock) {
        this.passwords = passwords;
        this.clock = clock;
    }

    synchronized Login login(InetAddress address, String password) throws GeneralSecurityException {
        Instant now = clock.instant();
        Attempts attempts = failures.get(address);
        if (attempts != null && !attempts.expires().isAfter(now)) {
            failures.remove(address);
            attempts = null;
        }
        if (attempts != null && attempts.count() >= MAX_FAILURES) {
            Duration remaining = Duration.between(now, attempts.expires());
            return new Login(null, remaining.toSeconds() + (remaining.getNano() == 0 ? 0 : 1), false);
        }
        if (attempts == null && failures.size() >= MAX_TRACKED_IPS) {
            failures.values().removeIf(value -> !value.expires().isAfter(now));
            if (failures.size() >= MAX_TRACKED_IPS) return new Login(null, 60, true);
        }
        if (DashboardPasswords.validLength(password) && passwords.matches(password)) {
            failures.remove(address);
            return new Login(newSession(), 0, false);
        }

        int count = attempts == null ? 1 : attempts.count() + 1;
        failures.put(address, new Attempts(count, clock.instant().plus(LOCKOUT_TIME)));
        return new Login(null, count == MAX_FAILURES ? LOCKOUT_TIME.toSeconds() : 0, false);
    }

    synchronized Access access(String token) {
        Instant expiry = sessions.get(token);
        if (expiry == null || !expiry.isAfter(clock.instant())) {
            sessions.remove(token);
            return Access.SIGNED_OUT;
        }
        return passwords.needsChange() ? Access.CHANGE_PASSWORD : Access.SIGNED_IN;
    }

    synchronized String changeInitialPassword(String token, String password)
            throws IOException, GeneralSecurityException {
        if (access(token) != Access.CHANGE_PASSWORD) return null;
        if (!DashboardPasswords.validLength(password) || password.isBlank()
                || password.codePointCount(0, password.length()) < DashboardPasswords.MIN_LENGTH
                || passwords.matches(password)) {
            throw new IllegalArgumentException("Choose a different password with 16 to 128 characters.");
        }
        passwords.change(password);
        sessions.clear();
        return newSession();
    }

    synchronized void signOut(String token) {
        sessions.remove(token);
    }

    private String newSession() {
        Instant now = clock.instant();
        while (!sessions.isEmpty() && !sessions.firstEntry().getValue().isAfter(now)) sessions.pollFirstEntry();
        if (sessions.size() >= MAX_SESSIONS) sessions.pollFirstEntry();
        String token = DashboardPasswords.sessionToken();
        sessions.put(token, now.plus(SESSION_TIME));
        return token;
    }

    enum Access { SIGNED_OUT, CHANGE_PASSWORD, SIGNED_IN }

    record Login(String token, long retryAfter, boolean busy) {}

    private record Attempts(int count, Instant expires) {}
}
