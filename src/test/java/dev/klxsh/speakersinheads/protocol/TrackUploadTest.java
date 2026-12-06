package dev.klxsh.speakersinheads.protocol;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TrackUploadTest {
    @TempDir Path directory;

    @Test void verifiesOriginalBytesAndRejectsDuplicateOrMissingChunks() throws Exception {
        byte[] bytes = {(byte) 255, (byte) 251, (byte) 144, 100, 0, 0};
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        try (var upload = new TrackUpload(directory, hash, bytes.length)) {
            upload.append(0, bytes);
            assertThrows(IOException.class, () -> upload.append(0, bytes));
            assertArrayEquals(bytes, Files.readAllBytes(upload.finish()));
        }
        try (var upload = new TrackUpload(directory, "0".repeat(64), bytes.length)) {
            upload.append(0, bytes);
            assertThrows(IOException.class, upload::finish);
        }
        try (var files = Files.list(directory)) {
            assertEquals(1, files.count());
        }
    }
}
