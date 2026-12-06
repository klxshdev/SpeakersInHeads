package dev.klxsh.speakersinheads.protocol;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** One sequential transfer. Caller runs it on its bounded storage executor. */
public final class TrackUpload implements AutoCloseable {
    public static final int MAX_CHUNK = 16_384;
    public static final long MAX_BYTES = 30_000_000;
    private final String hash;
    private final long expected;
    private final Path temporary;
    private final Path destination;
    private final OutputStream output;
    private final MessageDigest digest;
    private final byte[] header = new byte[4];
    private long received;
    private boolean closed;

    public TrackUpload(Path directory, String hash, long expected) throws IOException {
        if (hash == null || !hash.matches("[a-f0-9]{64}") || expected < 4 || expected > MAX_BYTES)
            throw new IllegalArgumentException("Invalid track");
        this.hash = hash;
        this.expected = expected;
        Files.createDirectories(directory);
        destination = directory.resolve(hash + ".mp3");
        temporary = Files.createTempFile(directory, "upload-", ".part");
        try {
            output = Files.newOutputStream(temporary);
        } catch (IOException failure) {
            Files.deleteIfExists(temporary);
            throw failure;
        }
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    public void append(long offset, byte[] bytes) throws IOException {
        if (closed || offset != received || bytes.length < 1 || bytes.length > MAX_CHUNK
                || bytes.length > expected - received) throw new IOException("Invalid upload chunk");
        for (int i = 0; i < bytes.length && received + i < header.length; i++) header[(int) received + i] = bytes[i];
        output.write(bytes);
        digest.update(bytes);
        received += bytes.length;
    }

    public Path finish() throws IOException {
        if (closed) throw new IOException("Upload closed");
        if (received != expected || !hash.equals(HexFormat.of().formatHex(digest.digest())))
            throw new IOException("Track integrity check failed");
        boolean id3 = header[0] == 'I' && header[1] == 'D' && header[2] == '3';
        boolean frame = (header[0] & 255) == 255 && (header[1] & 224) == 224
                && (header[1] & 6) != 0 && (header[2] & 240) != 0 && (header[2] & 240) != 240;
        if (!id3 && !frame) throw new IOException("Unsupported MP3 header");
        output.close();
        Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        closed = true;
        return destination;
    }

    @Override public void close() throws IOException {
        if (closed) return;
        closed = true;
        try { output.close(); } finally { Files.deleteIfExists(temporary); }
    }
}
