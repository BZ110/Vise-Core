package org.albi.core.data;

import java.io.*;
import java.nio.file.*;
import java.util.*;

final class PluginDataCodec {
    private static final int MAGIC = 0x56445331;
    private static final int MAX_BYTES = 64 * 1024 * 1024;

    private PluginDataCodec() {}

    static Map<String, byte[]> snapshot(Data data) throws IOException {
        Map<String, byte[]> records = new TreeMap<>();
        for (var entry : data.getRaw().entrySet()) records.put(entry.getKey(), serialize(entry.getValue()));
        return Collections.unmodifiableMap(records);
    }

    static Data data(Map<String, byte[]> records) throws IOException {
        return data(records, true);
    }

    static Data data(Map<String, byte[]> records, boolean strict) throws IOException {
        Data data = new Data();
        for (var entry : records.entrySet()) {
            data.set(entry.getKey(), deserialize(new ByteArrayInputStream(entry.getValue()), strict));
        }
        return data;
    }

    static byte[] serialize(Object value) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new ObjectOutputStream(bytes)) { output.writeObject(value); }
        if (bytes.size() > MAX_BYTES) throw new IOException("Plugin data exceeds 64 MiB.");
        return bytes.toByteArray();
    }

    static Data legacy(Path file) throws IOException {
        try (var input = Files.newInputStream(file)) {
            Object object = deserialize(input, false);
            if (object instanceof Data data) return data;
            throw new IOException("Invalid data.dat file.");
        }
    }

    static Object value(byte[] bytes) throws IOException {
        return bytes == null ? null : deserialize(new ByteArrayInputStream(bytes), true);
    }

    private static Object deserialize(InputStream bytes, boolean strict) throws IOException {
        try (var input = new ObjectInputStream(bytes)) {
            input.setObjectInputFilter(info -> {
                if (info.depth() > 100 || info.references() > 1_000_000 || info.arrayLength() > MAX_BYTES
                        || info.streamBytes() > MAX_BYTES) return ObjectInputFilter.Status.REJECTED;
                Class<?> type = info.serialClass();
                if (!strict || type == null) return ObjectInputFilter.Status.UNDECIDED;
                while (type.isArray()) type = type.getComponentType();
                String name = type.getName();
                return type.isPrimitive() || name.startsWith("java.lang.") || name.startsWith("java.util.")
                        || name.startsWith("org.albi.core.serializable.") || name.startsWith("org.albi.core.modules.")
                        || type == Data.class || name.startsWith("org.bukkit.")
                        ? ObjectInputFilter.Status.ALLOWED : ObjectInputFilter.Status.REJECTED;
            });
            return input.readObject();
        } catch (ClassNotFoundException e) {
            throw new IOException("A saved plugin data type is unavailable.", e);
        }
    }

    static byte[] pack(Map<String, byte[]> records) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            output.writeInt(MAGIC);
            output.writeInt(records.size());
            for (var entry : new TreeMap<>(records).entrySet()) {
                output.writeUTF(entry.getKey());
                output.writeInt(entry.getValue().length);
                output.write(entry.getValue());
            }
        }
        if (bytes.size() > MAX_BYTES) throw new IOException("Plugin data exceeds 64 MiB.");
        return bytes.toByteArray();
    }

    static Map<String, byte[]> unpack(byte[] bytes) throws IOException {
        if (bytes.length > MAX_BYTES) throw new IOException("Plugin data exceeds 64 MiB.");
        try (var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (input.readInt() != MAGIC) throw new IOException("Unsupported plugin data format.");
            int count = input.readInt();
            if (count < 0 || count > input.available() / 6) throw new IOException("Invalid plugin data record count.");
            Map<String, byte[]> records = new TreeMap<>();
            for (int i = 0; i < count; i++) {
                String key = input.readUTF();
                int size = input.readInt();
                if (size < 0 || size > input.available()) throw new IOException("Invalid plugin data record size.");
                if (records.put(key, input.readNBytes(size)) != null) throw new IOException("Duplicate plugin data record.");
            }
            if (input.available() != 0) throw new IOException("Unexpected trailing bytes in plugin data.");
            return Collections.unmodifiableMap(records);
        }
    }

    static Set<String> changes(Map<String, byte[]> base, Map<String, byte[]> current) {
        Set<String> keys = new TreeSet<>(base.keySet());
        keys.addAll(current.keySet());
        keys.removeIf(key -> Arrays.equals(base.get(key), current.get(key)));
        return keys;
    }

    static void write(Path file, byte[] bytes) throws IOException {
        Files.createDirectories(file.getParent());
        Path temp = Files.createTempFile(file.getParent(), ".vise-data-", ".tmp");
        try {
            Files.write(temp, bytes);
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
