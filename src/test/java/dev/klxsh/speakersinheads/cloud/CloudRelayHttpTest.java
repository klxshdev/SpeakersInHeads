package dev.klxsh.speakersinheads.cloud;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class CloudRelayHttpTest {
    @TempDir Path root;
    @Test void twoClientsTransferAndReuseOriginalBytes() throws Exception {
        var bytes = new byte[417 * 6];
        for (int i = 0; i < bytes.length; i += 417) { bytes[i] = (byte) 255; bytes[i + 1] = (byte) 251; bytes[i + 2] = (byte) 144; bytes[i + 3] = 100; }
        Path input = root.resolve("track.mp3"); Files.write(input, bytes);
        var stored = new AtomicReference<byte[]>(); var uploads = new AtomicInteger(); var downloads = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                String auth = exchange.getRequestHeaders().getFirst("Authorization");
                if (auth == null || !(auth.equals("Bearer " + "a".repeat(43)) || auth.equals("Bearer " + "b".repeat(43)))) { exchange.sendResponseHeaders(401, -1); return; }
                switch (exchange.getRequestMethod()) {
                    case "HEAD" -> exchange.sendResponseHeaders(stored.get() == null ? 404 : 200, -1);
                    case "PUT" -> {
                        if (!"audio/mpeg".equals(exchange.getRequestHeaders().getFirst("Content-Type"))) { exchange.sendResponseHeaders(415, -1); return; }
                        stored.set(exchange.getRequestBody().readAllBytes()); uploads.incrementAndGet();
                        byte[] reply = "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(201, reply.length); exchange.getResponseBody().write(reply);
                    }
                    case "GET" -> { downloads.incrementAndGet(); exchange.sendResponseHeaders(200, stored.get().length); exchange.getResponseBody().write(stored.get()); }
                    default -> exchange.sendResponseHeaders(405, -1);
                }
            } finally { exchange.close(); }
        });
        server.start();
        URI origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        try (var one = new CloudRelayClient(origin); var two = new CloudRelayClient(origin)) {
            var a = new CloudRelayClient.Access("city", "a".repeat(43), "admin");
            var b = new CloudRelayClient.Access("city", "b".repeat(43), "member");
            String hash = one.upload(a, input, ignored -> {});
            assertEquals(hash, two.upload(b, input, ignored -> {}));
            var cache = new CloudTrackCache(root.resolve("cache"), CloudTrackCache.MAX_TRACK);
            assertArrayEquals(bytes, Files.readAllBytes(two.get(b, hash, cache, ignored -> {})));
            cache.release(hash);
            assertArrayEquals(bytes, Files.readAllBytes(two.get(b, hash, cache, ignored -> {})));
            assertEquals(1, uploads.get()); assertEquals(1, downloads.get());
        } finally { server.stop(0); }
        assertThrows(IllegalArgumentException.class, () -> new CloudRelayClient(URI.create("http://example.com:80")));
    }
}
