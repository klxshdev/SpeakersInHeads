package dev.klxsh.speakersinheads.cloud;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

final class CloudRelayClient implements AutoCloseable {
    private static final String HOST = "sih-relay.iamklxsh.workers.dev";
    private final URI origin;
    CloudRelayClient() { origin = URI.create("https://" + HOST); }
    CloudRelayClient(URI localTestOrigin) {
        if (!"http".equals(localTestOrigin.getScheme()) || !"127.0.0.1".equals(localTestOrigin.getHost())
                || localTestOrigin.getPort() < 1 || !"".equals(localTestOrigin.getRawPath()) || localTestOrigin.getRawQuery() != null
                || localTestOrigin.getUserInfo() != null || localTestOrigin.getFragment() != null) throw new IllegalArgumentException("Test origin must be loopback");
        origin = localTestOrigin;
    }
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(10)).build();
    private final java.util.concurrent.ScheduledExecutorService deadlines =
            Executors.newSingleThreadScheduledExecutor(task -> Thread.ofPlatform().daemon().name("sih-cloud-deadlines").unstarted(task));

    record Access(String room, String token, String role) {
        Access {
            if (room == null || !room.matches("[a-z0-9_-]{1,48}") || token == null
                    || !token.matches("[A-Za-z0-9_-]{43}") || !("admin".equals(role) || "member".equals(role)))
                throw new IllegalArgumentException("Invalid room access");
        }
        @Override public String toString() { return "Room " + room; }
    }

    record Room(String id, String title, String role, int members) {}

    java.util.List<Room> rooms(Access access, String server) throws IOException, InterruptedException {
        var result = json(request("/v2/rooms?server=" + server, access.token()).GET().build(), 200);
        var rooms = new java.util.ArrayList<Room>();
        for (var item : result.getAsJsonArray("rooms")) {
            var room = item.getAsJsonObject();
            rooms.add(new Room(room.get("room").getAsString(), room.get("title").getAsString(), room.get("role").getAsString(), room.get("members").getAsInt()));
        }
        return java.util.List.copyOf(rooms);
    }

    Room createRoom(Access access, String server, String title, String legacyRoom) throws IOException, InterruptedException {
        JsonObject body = new JsonObject();
        body.addProperty("server", server); body.addProperty("title", title);
        if (legacyRoom != null) body.addProperty("room", legacyRoom);
        JsonObject room = json(request("/v2/rooms", access.token()).POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(), 200, 201);
        return new Room(room.get("room").getAsString(), room.get("title").getAsString(), room.get("role").getAsString(), 1);
    }

    Access joinRoom(Access access, String invite) throws IOException, InterruptedException {
        if (!validInvitation(invite)) throw new IOException("Invalid invitation");
        JsonObject body = new JsonObject(); body.addProperty("invite", invite);
        JsonObject joined = json(request("/v2/join", access.token()).POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(), 200);
        return new Access(joined.get("room").getAsString(), access.token(), joined.get("role").getAsString());
    }

    Access join(String invitation, String name) throws IOException, InterruptedException {
        if (!validInvitation(invitation)) throw new IOException("Invalid invitation");
        JsonObject body = new JsonObject();
        body.addProperty("label", name);
        JsonObject joined = json(request("/v1/join", invitation).POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(), 201);
        return new Access(joined.get("room").getAsString(), joined.get("token").getAsString(), joined.get("role").getAsString());
    }

    static boolean validInvitation(String invitation) {
        return invitation != null && invitation.matches("[A-Za-z0-9_-]{43}");
    }

    JsonObject members(Access access) throws IOException, InterruptedException {
        return json(request(room(access) + "/members", access.token()).GET().build(), 200);
    }

    String invite(Access access) throws IOException, InterruptedException {
        return json(request(room(access) + "/invite", access.token()).POST(HttpRequest.BodyPublishers.ofString("{}")).build(), 201)
                .get("invite").getAsString();
    }

    void revoke(Access access, String member) throws IOException, InterruptedException {
        JsonObject value = new JsonObject();
        value.addProperty("id", member);
        json(request(room(access) + "/members", access.token()).method("DELETE",
                HttpRequest.BodyPublishers.ofString(value.toString())).build(), 200);
    }

    String upload(Access access, Path file, java.util.function.IntConsumer progress) throws IOException, InterruptedException {
        String hash = CloudTrackCache.hash(file);
        String path = room(access) + "/tracks/" + hash;
        HttpResponse<Void> view = http.send(request(path, access.token()).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.discarding());
        if (view.statusCode() == 200) return hash;
        if (view.statusCode() != 404) throw problem(view.statusCode());
        var source = HttpRequest.BodyPublishers.ofFile(file);
        var publisher = HttpRequest.BodyPublishers.fromPublisher(subscriber -> source.subscribe(new java.util.concurrent.Flow.Subscriber<>() {
            private long sent;
            private int last = -1;
            @Override public void onSubscribe(java.util.concurrent.Flow.Subscription subscription) { subscriber.onSubscribe(subscription); }
            @Override public void onNext(java.nio.ByteBuffer data) {
                sent += data.remaining();
                last = report(sent, source.contentLength(), last, progress);
                subscriber.onNext(data);
            }
            @Override public void onError(Throwable problem) { subscriber.onError(problem); }
            @Override public void onComplete() { subscriber.onComplete(); }
        }), source.contentLength());
        json(request(path, access.token()).setHeader("Content-Type", "audio/mpeg").PUT(publisher).build(), 200, 201);
        return hash;
    }

    Path get(Access access, String hash, CloudTrackCache cache, java.util.function.IntConsumer progress)
            throws IOException, InterruptedException {
        if (!hash.matches("[a-f0-9]{64}")) throw new IOException("Invalid track hash");
        Path hit = cache.find(hash);
        if (hit != null) return hit;
        HttpResponse<java.io.InputStream> downloaded = http.send(
                request(room(access) + "/tracks/" + hash, access.token()).GET().build(),
                HttpResponse.BodyHandlers.ofInputStream());
        try (var stream = downloaded.body()) {
            if (downloaded.statusCode() != 200) throw problem(downloaded.statusCode());
            long size = downloaded.headers().firstValueAsLong("content-length").orElse(-1);
            var deadline = deadlines.schedule(() -> {
                try { stream.close(); } catch (IOException ignored) { }
            }, 60, TimeUnit.SECONDS);
            try {
                return cache.store(hash, size, new java.io.FilterInputStream(stream) {
                    private long received;
                    private int last = -1;
                    @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                        int read = in.read(buffer, offset, length);
                        if (read > 0) {
                            received += read;
                            last = report(received, size, last, progress);
                        }
                        return read;
                    }
                });
            }
            finally { deadline.cancel(false); }
        }
    }

    private static int report(long bytes, long total, int last, java.util.function.IntConsumer progress) {
        if (total <= 0) return last;
        int current = (int) Math.min(100, bytes * 100 / total);
        if (current == 100 || current / 10 > last / 10) {
            progress.accept(current);
            return current;
        }
        return last;
    }

    CompletableFuture<WebSocket> connect(Access access, BiConsumer<WebSocket, JsonObject> message,
                                          BiConsumer<WebSocket, Integer> closed) {
        return http.newWebSocketBuilder().header("Authorization", "Bearer " + access.token())
                .connectTimeout(Duration.ofSeconds(10)).buildAsync(URI.create(("https".equals(origin.getScheme()) ? "wss://" : "ws://") + origin.getAuthority() + room(access) + "/socket"),
                        new WebSocket.Listener() {
                            private final StringBuilder pending = new StringBuilder();
                            @Override public void onOpen(WebSocket socket) { socket.request(1); }
                            @Override public java.util.concurrent.CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
                                if (pending.length() + data.length() > 512_000) {
                                    socket.abort();
                                    closed.accept(socket, 1009);
                                    return null;
                                }
                                pending.append(data);
                                if (last) {
                                    try { message.accept(socket, JsonParser.parseString(pending.toString()).getAsJsonObject()); }
                                    catch (RuntimeException ignored) { socket.abort(); closed.accept(socket, 1002); return null; }
                                    finally { pending.setLength(0); }
                                }
                                socket.request(1);
                                return null;
                            }
                            @Override public java.util.concurrent.CompletionStage<?> onClose(WebSocket socket, int status, String reason) {
                                closed.accept(socket, status);
                                return null;
                            }
                            @Override public void onError(WebSocket socket, Throwable error) { closed.accept(socket, 1006); }
                        });
    }

    private JsonObject json(HttpRequest request, int... allowed) throws IOException, InterruptedException {
        var result = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (var stream = result.body()) {
            if (java.util.Arrays.stream(allowed).noneMatch(code -> code == result.statusCode())) throw problem(result.statusCode());
            byte[] bytes = stream.readNBytes(32769);
            if (bytes.length > 32768) throw new IOException("Relay response too large");
            return JsonParser.parseString(new String(bytes, java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    private static IOException problem(int code) {
        return new IOException(switch (code) {
            case 401, 403 -> "Room access was denied";
            case 409 -> "This track is already uploading; retry shortly";
            case 422 -> "Relay rejected the MP3 or is cleaning up a failed upload";
            case 429 -> "Relay quota or request limit reached";
            default -> "Cloud request failed (" + code + ")";
        });
    }

    private static String room(Access access) { return "/v1/rooms/" + access.room(); }
    private HttpRequest.Builder request(String path, String token) {
        return HttpRequest.newBuilder(origin.resolve(path)).timeout(Duration.ofSeconds(75))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json");
    }
    @Override public void close() {
        http.shutdownNow();
        deadlines.shutdownNow();
    }
}
