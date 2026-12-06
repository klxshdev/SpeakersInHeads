package dev.klxsh.speakersinheads.cloud;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;

class CloudTrackCacheTest {
    @TempDir Path root;

    @Test
    void validatesAndStoresOriginalMp3ThenReusesIt() throws Exception {
        var audio = silentMp3();
        var hash = hash(audio);
        var cache = new CloudTrackCache(root, CloudTrackCache.MAX_TRACK);
        Path cached = cache.store(hash, audio.length, new ByteArrayInputStream(audio));
        assertEquals(root.resolve(hash + ".mp3"), cached);
        assertArrayEquals(audio, Files.readAllBytes(cached));
        cache.release(hash);
        assertEquals(cached, cache.find(hash));
        cache.release(hash);
        audio[12] ^= 1;
        Files.write(cached, audio);
        assertNull(cache.find(hash));
    }

    @Test
    void failedTransfersNeverBecomeVisible() throws Exception {
        var audio = silentMp3();
        var cache = new CloudTrackCache(root, CloudTrackCache.MAX_TRACK);
        assertThrows(IOException.class, () -> cache.store("0".repeat(64), audio.length, new ByteArrayInputStream(audio)));
        assertThrows(IOException.class, () -> cache.store(hash(audio), audio.length - 1, new ByteArrayInputStream(audio)));
        assertThrows(IOException.class, () -> cache.store(hash(audio), audio.length + 1, new ByteArrayInputStream(audio)));
        assertThrows(IOException.class, () -> cache.store(hash(audio), CloudTrackCache.MAX_TRACK + 1L, new ByteArrayInputStream(audio)));
        try (var files = Files.list(root)) { assertEquals(0, files.count()); }
        assertThrows(IllegalArgumentException.class, () -> cache.find("../music/hello"));
    }

    private static byte[] silentMp3() {
        var audio = new byte[417 * 6];
        for (int index = 0; index < audio.length; index += 417) {
            audio[index] = (byte) 0xff;
            audio[index + 1] = (byte) 0xfb;
            audio[index + 2] = (byte) 0x90;
            audio[index + 3] = 0x64;
        }
        return audio;
    }

    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
