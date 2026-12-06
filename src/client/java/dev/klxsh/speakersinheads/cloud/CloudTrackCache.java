package dev.klxsh.speakersinheads.cloud;

import dev.klxsh.speakersinheads.audio.AudioStreamFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

final class CloudTrackCache {
    static final int MAX_TRACK = 30_000_000;
    private final Path directory;
    private final long maxBytes;
    private final Map<String, Integer> active = new ConcurrentHashMap<>();
    private boolean cleaned;

    CloudTrackCache(Path directory, long maxBytes) {
        this.directory = directory;
        this.maxBytes = Math.max(MAX_TRACK, maxBytes);
    }

    synchronized Path find(String hash) throws IOException {
        Path file = target(hash);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
        long size = Files.size(file);
        if (size < 4 || size > MAX_TRACK || !hash.equals(hash(file))) return null;
        Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis()));
        active.merge(hash, 1, Integer::sum);
        return file;
    }

    synchronized Path store(String hash, long length, InputStream stream) throws IOException {
        if (length < 4 || length > MAX_TRACK) throw new IOException("Invalid cloud track size");
        Path destination = target(hash);
        Files.createDirectories(directory);
        cleanAbandoned();
        Path temporary = Files.createTempFile(directory, "incoming-", ".part");
        Path ready = temporary.resolveSibling(temporary.getFileName() + ".mp3");
        try {
            MessageDigest digest = sha256();
            long total = 0;
            try (var output = Files.newOutputStream(temporary)) {
                byte[] buffer = new byte[65536];
                for (int read; (read = stream.read(buffer)) != -1;) {
                    total += read;
                    if (total > length || Thread.currentThread().isInterrupted()) throw new IOException("Download interrupted or too long");
                    digest.update(buffer, 0, read);
                    output.write(buffer, 0, read);
                }
            }
            if (total != length || !hash.equals(HexFormat.of().formatHex(digest.digest())))
                throw new IOException("Cloud track integrity check failed");
            Files.move(temporary, ready);
            AudioStreamFactory.probeLocalFile(ready);
            trim(length, destination);
            Files.move(ready, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            active.merge(hash, 1, Integer::sum);
            return destination;
        } finally {
            Files.deleteIfExists(temporary);
            Files.deleteIfExists(ready);
        }
    }

    private void cleanAbandoned() throws IOException {
        if (cleaned) return;
        long before = System.currentTimeMillis() - java.util.concurrent.TimeUnit.HOURS.toMillis(1);
        try (var files = Files.list(directory)) {
            for (Path path : files.filter(entry -> entry.getFileName().toString().matches("incoming-.*\\.part(?:\\.mp3)?")).toList()) {
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                        && Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis() < before)
                    Files.deleteIfExists(path);
            }
        }
        cleaned = true;
    }

    private void trim(long length, Path destination) throws IOException {
        List<Path> files;
        try (var listed = Files.list(directory)) {
            files = listed.filter(path -> path.getFileName().toString().matches("[a-f0-9]{64}\\.mp3"))
                    .filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> !path.equals(destination)).toList();
        }
        long bytes = 0;
        var times = new java.util.HashMap<Path, FileTime>();
        for (Path path : files) {
            bytes += Files.size(path);
            times.put(path, Files.getLastModifiedTime(path));
        }
        for (Path path : files.stream().sorted(Comparator.comparing(times::get)).toList()) {
            if (bytes + length <= maxBytes) return;
            if (!active.containsKey(path.getFileName().toString().substring(0, 64))) {
                long size = Files.size(path);
                if (Files.deleteIfExists(path)) bytes -= size;
            }
        }
        if (bytes + length > maxBytes) throw new IOException("Cloud cache is full; stop a playing track");
    }

    void release(String hash) {
        active.computeIfPresent(hash, (key, readers) -> readers > 1 ? readers - 1 : null);
    }

    static String hash(Path file) throws IOException {
        long size = Files.size(file);
        if (size < 4 || size > MAX_TRACK) throw new IOException("MP3 must be under 30 MB");
        MessageDigest digest = sha256();
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[65536];
            long total = 0;
            for (int read; (read = input.read(buffer)) != -1;) {
                total += read;
                if (total > size || Thread.currentThread().isInterrupted()) throw new IOException("Track changed during hashing");
                digest.update(buffer, 0, read);
            }
            if (total != size) throw new IOException("Track changed during hashing");
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private Path target(String hash) {
        if (hash == null || !hash.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid track hash");
        return directory.resolve(hash + ".mp3");
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException missing) { throw new AssertionError(missing); }
    }
}
