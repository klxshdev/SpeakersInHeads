package dev.klxsh.speakersinheads.cloud;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class CloudRelayWorkerdTest {
    @TempDir Path root;
    private static JsonObject next(LinkedBlockingQueue<JsonObject> queue, String type) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < end) {
            var value = queue.poll(1, TimeUnit.SECONDS);
            if (value != null && type.equals(value.get("type").getAsString())) return value;
        }
        throw new AssertionError("Timed out waiting for " + type);
    }
    @Test void independentJavaClientsUploadBroadcastAndReconnect() throws Exception {
        Process process = new ProcessBuilder("node", "sih-relay/checks/java-client-fixture.mjs").redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            var output = new java.io.BufferedReader(process.inputReader());
            String line = output.readLine();
            assertNotNull(line, "workerd did not start");
            URI origin = URI.create("http://127.0.0.1:" + Integer.parseInt(line.strip()));
            try (var adminHttp = HttpClient.newHttpClient(); var a = new CloudRelayClient(origin); var b = new CloudRelayClient(origin)) {
                var request = HttpRequest.newBuilder(origin.resolve("/v1/admin/invite"))
                        .header("Authorization", "Bearer " + "a".repeat(43)).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"room\":\"city\",\"role\":\"admin\"}")).build();
                var result = adminHttp.send(request, HttpResponse.BodyHandlers.ofString());
                assertEquals(201, result.statusCode());
                var first = a.join(JsonParser.parseString(result.body()).getAsJsonObject().get("invite").getAsString(), "owner");
                var second = b.join(a.invite(first), "friend");
                var qa = new LinkedBlockingQueue<JsonObject>(); var qb = new LinkedBlockingQueue<JsonObject>();
                var wa = a.connect(first, (socket, value) -> qa.add(value), (socket, code) -> {}).get(10, TimeUnit.SECONDS);
                var wb = b.connect(second, (socket, value) -> qb.add(value), (socket, code) -> {}).get(10, TimeUnit.SECONDS);
                next(qa, "snapshot"); next(qb, "snapshot");
                var audio = new byte[417 * 6];
                for (int i = 0; i < audio.length; i += 417) { audio[i] = (byte)255; audio[i+1] = (byte)251; audio[i+2] = (byte)144; audio[i+3] = 100; }
                Path file = root.resolve("track.mp3"); Files.write(file, audio);
                String hash = a.upload(first, file, ignored -> {});
                var cache = new CloudTrackCache(root.resolve("cache"), CloudTrackCache.MAX_TRACK);
                assertArrayEquals(audio, Files.readAllBytes(b.get(second, hash, cache, ignored -> {})));
                JsonObject play = JsonParser.parseString("{\"v\":1,\"type\":\"speaker\",\"id\":\"town\",\"base\":0,\"dimension\":\"minecraft:overworld\",\"heads\":[[0,64,0],[4,64,4]],\"durations\":[5000],\"titles\":[\"test\"],\"index\":0,\"offset\":1000,\"volume\":100,\"radius\":48,\"loop\":false,\"state\":\"playing\",\"title\":\"test\"}").getAsJsonObject();
                var queue = new com.google.gson.JsonArray(); queue.add(hash); play.add("queue", queue);
                play.add("stereo", JsonParser.parseString("[[4,64,4],[0,64,0]]"));
                wa.sendText(play.toString(), true).get(5, TimeUnit.SECONDS);
                var heard = next(qb, "state").getAsJsonObject("speaker");
                assertEquals("town", heard.get("id").getAsString()); assertEquals(2, heard.getAsJsonArray("heads").size());
                assertEquals(4, heard.getAsJsonArray("stereo").get(0).getAsJsonArray().get(0).getAsInt());
                var settings = heard.deepCopy(); settings.addProperty("v", 1); settings.addProperty("type", "speaker");
                settings.addProperty("base", heard.get("revision").getAsLong()); settings.addProperty("intent", "settings");
                settings.addProperty("volume", 42);
                wa.sendText(settings.toString(), true).get(5, TimeUnit.SECONDS);
                var adjusted = next(qb, "state").getAsJsonObject("speaker");
                assertEquals(heard.get("anchor"), adjusted.get("anchor"));
                assertEquals(heard.get("timelineRevision"), adjusted.get("timelineRevision"));
                assertEquals(42, adjusted.get("volume").getAsInt());
                heard = adjusted;
                JsonObject pause = heard.deepCopy(); pause.addProperty("v", 1); pause.addProperty("type", "speaker");
                pause.addProperty("base", heard.get("revision").getAsLong()); pause.addProperty("state", "paused"); pause.addProperty("offset", 2300);
                wb.sendText(pause.toString(), true).get(5, TimeUnit.SECONDS);
                next(qa, "state");
                next(qa, "state");
                var paused = next(qa, "state").getAsJsonObject("speaker");
                assertEquals("paused", paused.get("state").getAsString()); assertEquals(2300, paused.get("offset").getAsLong());
                assertEquals(4, paused.getAsJsonArray("stereo").get(0).getAsJsonArray().get(0).getAsInt());
                audio[50] = 1; Path another = root.resolve("second.mp3"); Files.write(another, audio);
                String secondHash = b.upload(second, another, ignored -> {});
                var otherPlay = play.deepCopy(); otherPlay.addProperty("id", "other");
                var otherQueue = new com.google.gson.JsonArray(); otherQueue.add(secondHash); otherPlay.add("queue", otherQueue);
                wb.sendText(otherPlay.toString(), true).get(5, TimeUnit.SECONDS);
                assertEquals("other", next(qa, "state").getAsJsonObject("speaker").get("id").getAsString());
                wb.abort();
                var qc = new LinkedBlockingQueue<JsonObject>();
                var rejoined = b.connect(second, (socket, value) -> qc.add(value), (socket, code) -> {}).get(10, TimeUnit.SECONDS);
                var restored = next(qc, "snapshot").getAsJsonArray("speakers");
                assertEquals(2, restored.size());
                rejoined.abort(); wa.abort();
            }
        } finally {
            process.getOutputStream().close();
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly();
        }
    }
}
