package com.bydhud.app;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.CRC32;

/** Private, disposable day totals. Paths read from disk are lookup keys only. */
final class NavigationDayIndex {
    private static final int FORMAT = 0x48444901;
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private final Map<String, Long> sizes = new HashMap<>();
    private final Map<String, Long> modified = new HashMap<>();
    final String cursor;

    private NavigationDayIndex(String cursor) {
        this.cursor = cursor;
    }

    Long lookup(String day, long stamp) {
        Long recorded = modified.get(day);
        return recorded != null && recorded == stamp ? sizes.get(day) : null;
    }

    static NavigationDayIndex load(File file, Map<String, String> roots) throws IOException {
        byte[] bytes;
        try {
            long length = Files.size(file.toPath());
            if (length < 16 || length > MAX_BYTES) throw new IOException("Invalid day index size: " + length);
            bytes = Files.readAllBytes(file.toPath());
        } catch (NoSuchFileException absent) {
            return null;
        }
        if (bytes.length < 16 || bytes.length > MAX_BYTES) throw new IOException("Day index size changed");
        CRC32 crc = new CRC32();
        crc.update(bytes, 0, bytes.length - 4);
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readInt() != FORMAT) throw new IOException("Unknown day index format");
            if (in.readInt() != roots.size()) return null;
            for (Map.Entry<String, String> root : roots.entrySet()) {
                if (!in.readUTF().equals(root.getKey()) || !in.readUTF().equals(root.getValue())) return null;
            }
            NavigationDayIndex index = new NavigationDayIndex(in.readUTF());
            int count = in.readInt();
            if (count < 0 || count > in.available() / 18) throw new IOException("Invalid day count: " + count);
            for (int i = 0; i < count; i++) {
                String path = in.readUTF();
                long size = in.readLong();
                if (size < 0 || size == Long.MAX_VALUE || index.sizes.put(path, size) != null) {
                    throw new IOException("Invalid or duplicate day total at entry " + i);
                }
                index.modified.put(path, in.readLong());
            }
            if (in.readInt() != (int) crc.getValue() || in.available() != 0) {
                throw new IOException("Day index checksum or length mismatch");
            }
            return index;
        }
    }

    static void save(File file, Map<String, String> roots, String cursor,
            Map<String, Long> stamps, Map<String, Long> directories) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(FORMAT);
            out.writeInt(roots.size());
            for (Map.Entry<String, String> root : roots.entrySet()) {
                out.writeUTF(root.getKey());
                out.writeUTF(root.getValue());
            }
            out.writeUTF(cursor);
            out.writeInt(stamps.size());
            for (Map.Entry<String, Long> day : stamps.entrySet()) {
                out.writeUTF(day.getKey());
                out.writeLong(directories.get(day.getKey()));
                out.writeLong(day.getValue());
                if (bytes.size() > MAX_BYTES - 4) throw new IOException("Day index exceeds size limit");
            }
            CRC32 crc = new CRC32();
            crc.update(bytes.toByteArray());
            out.writeInt((int) crc.getValue());
        }
        AtomicArtifactFile.publish(file, bytes.toByteArray());
    }
}
