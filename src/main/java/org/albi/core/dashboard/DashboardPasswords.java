package org.albi.core.dashboard;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.logging.Logger;

final class DashboardPasswords {
    static final String INITIAL_FILE = "initial-password.txt";
    static final String VERIFIER_FILE = "password.verifier";
    static final int MIN_LENGTH = 16;
    static final int MAX_LENGTH = 128;
    private static final int ITERATIONS = 600_000;
    private static final HexFormat HEX = HexFormat.of();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Path initialFile;
    private final Path verifierFile;
    private final Logger logger;
    private Verifier verifier;

    DashboardPasswords(Path directory, Logger logger) throws IOException, GeneralSecurityException {
        Files.createDirectories(directory);
        this.initialFile = directory.resolve(INITIAL_FILE);
        this.verifierFile = directory.resolve(VERIFIER_FILE);
        this.logger = logger;

        if (Files.notExists(verifierFile)) {
            // A restart can resume provisioning if it occurred between these two writes.
            if (Files.notExists(initialFile)) writePrivate(initialFile, HEX.formatHex(randomBytes(16)));
            String initial = Files.readString(initialFile).strip();
            if (!initial.matches("[0-9a-f]{32}")) throw new IOException("Invalid dashboard bootstrap password file.");
            verifier = new Verifier(new byte[0], sha256(initial));
            writePrivate(verifierFile, "sha256:" + HEX.formatHex(verifier.hash()));
        } else {
            verifier = readVerifier(Files.readString(verifierFile).strip());
        }
        if (!needsChange()) removeInitialFile();
    }

    boolean needsChange() {
        return verifier.salt().length == 0;
    }

    boolean matches(String password) throws GeneralSecurityException {
        byte[] hash = needsChange() ? sha256(password) : derive(password, verifier.salt());
        return MessageDigest.isEqual(verifier.hash(), hash);
    }

    void change(String password) throws IOException, GeneralSecurityException {
        byte[] salt = randomBytes(16);
        byte[] hash = derive(password, salt);
        writePrivate(verifierFile, "pbkdf2-sha256:" + HEX.formatHex(salt) + ":" + HEX.formatHex(hash));
        verifier = new Verifier(salt, hash);
        removeInitialFile();
    }

    static boolean validLength(String password) {
        return password != null && password.length() <= MAX_LENGTH * 2
                && password.codePointCount(0, password.length()) <= MAX_LENGTH;
    }

    static String sessionToken() {
        return HEX.formatHex(randomBytes(32));
    }

    private static Verifier readVerifier(String value) throws IOException {
        if (value.matches("sha256:[0-9a-f]{64}")) {
            return new Verifier(new byte[0], HEX.parseHex(value.substring("sha256:".length())));
        }
        if (value.matches("pbkdf2-sha256:[0-9a-f]{32}:[0-9a-f]{64}")) {
            String[] parts = value.split(":");
            return new Verifier(HEX.parseHex(parts[1]), HEX.parseHex(parts[2]));
        }
        throw new IOException("Invalid dashboard password verifier file.");
    }

    private static byte[] sha256(String password) throws GeneralSecurityException {
        return MessageDigest.getInstance("SHA-256").digest(password.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] derive(String password, byte[] salt) throws GeneralSecurityException {
        var key = new PBEKeySpec(password.toCharArray(), salt, ITERATIONS, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(key).getEncoded();
        } finally {
            key.clearPassword();
        }
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static void writePrivate(Path target, String value) throws IOException {
        Path directory = target.getParent();
        Path temp = Files.getFileStore(directory).supportsFileAttributeView("posix")
                ? Files.createTempFile(directory, "password-", ".tmp", PosixFilePermissions.asFileAttribute(
                        PosixFilePermissions.fromString("rw-------")))
                : Files.createTempFile(directory, "password-", ".tmp");
        try {
            Files.writeString(temp, value + "\n");
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private void removeInitialFile() {
        try {
            Files.deleteIfExists(initialFile);
        } catch (IOException e) {
            logger.warning("Could not remove the obsolete dashboard " + INITIAL_FILE + ". Delete it manually.");
        }
    }

    private record Verifier(byte[] salt, byte[] hash) {}
}
