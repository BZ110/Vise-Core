package org.albi.core.dashboard;

import com.google.common.net.InetAddresses;
import com.sun.net.httpserver.Headers;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

final class DashboardNetwork {
    static final String CLOUDFLARE_IPS_FILE = "cloudflare-ips.txt";

    private final String domain;
    private final boolean cloudflare;
    private final List<Network> cloudflareNetworks;

    DashboardNetwork(String domain, boolean cloudflare, Path directory) throws IOException {
        this.domain = domain.toLowerCase(Locale.ROOT);
        if (!domain.isEmpty() && !domain.equalsIgnoreCase(hostname("https://" + domain))) {
            throw new IllegalArgumentException("dashboard.domain must be a hostname without a port.");
        }
        if (cloudflare && domain.isEmpty()) {
            throw new IllegalArgumentException("dashboard.domain is required in Cloudflare mode.");
        }
        this.cloudflare = cloudflare;
        this.cloudflareNetworks = cloudflare ? readNetworks(directory.resolve(CLOUDFLARE_IPS_FILE)) : List.of();
    }

    String requestOrigin(Headers headers) {
        String authority = singleHeader(headers, "Host");
        if (authority == null) return null;
        String origin = "https://" + authority.toLowerCase(Locale.ROOT);
        String host = hostname(origin);
        if (host == null || (!domain.isEmpty() && !domain.equals(host))) return null;
        // Browsers omit the default HTTPS port from the Origin header.
        return URI.create(origin).getPort() == 443 ? "https://" + host : origin;
    }

    InetAddress clientAddress(InetAddress peer, Headers headers) {
        if (!cloudflare) return peer;
        if (!"https".equals(singleHeader(headers, "X-Forwarded-Proto"))
                || cloudflareNetworks.stream().noneMatch(network -> network.contains(peer))) return null;

        String connectingIp = singleHeader(headers, "CF-Connecting-IP");
        if (connectingIp == null) return null;
        try {
            return InetAddresses.forString(connectingIp);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static String singleHeader(Headers headers, String name) {
        List<String> values = headers.get(name);
        return values != null && values.size() == 1 ? values.getFirst() : null;
    }

    private static String hostname(String origin) {
        try {
            URI uri = URI.create(origin);
            if (!"https".equals(uri.getScheme()) || uri.getRawUserInfo() != null || !uri.getRawPath().isEmpty()
                    || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || uri.getPort() == 0 || uri.getPort() > 65535 || origin.endsWith(":")) return null;
            return uri.getHost();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static List<Network> readNetworks(Path file) throws IOException {
        List<Network> networks = new ArrayList<>();
        for (String line : Files.readAllLines(file)) {
            String range = line.strip();
            if (range.isEmpty()) continue;
            try {
                int slash = range.indexOf('/');
                byte[] address = InetAddresses.forString(range.substring(0, slash)).getAddress();
                int bits = Integer.parseInt(range.substring(slash + 1));
                if (bits < 1 || bits > address.length * Byte.SIZE) throw new IllegalArgumentException();
                networks.add(new Network(address, bits));
            } catch (IndexOutOfBoundsException | IllegalArgumentException e) {
                throw new IOException("Invalid CIDR in " + CLOUDFLARE_IPS_FILE + ".");
            }
        }
        if (networks.isEmpty()) throw new IOException("Provide Cloudflare's IP ranges in " + CLOUDFLARE_IPS_FILE + ".");
        return List.copyOf(networks);
    }

    private record Network(byte[] address, int bits) {
        boolean contains(InetAddress candidate) {
            byte[] other = candidate.getAddress();
            int wholeBytes = bits / Byte.SIZE;
            int remainingBits = bits % Byte.SIZE;
            if (address.length != other.length || !Arrays.equals(address, 0, wholeBytes, other, 0, wholeBytes)) {
                return false;
            }
            int mask = 0xff & (0xff << (Byte.SIZE - remainingBits));
            return remainingBits == 0 || ((address[wholeBytes] ^ other[wholeBytes]) & mask) == 0;
        }
    }
}
