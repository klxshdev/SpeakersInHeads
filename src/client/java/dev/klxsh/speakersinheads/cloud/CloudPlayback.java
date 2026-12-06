package dev.klxsh.speakersinheads.cloud;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.klxsh.speakersinheads.audio.SpeakerAudioManager;
import dev.klxsh.speakersinheads.audio.SpatialSettings;
import dev.klxsh.speakersinheads.music.AudioMetadataResolver;
import dev.klxsh.speakersinheads.music.MusicTrack;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import java.io.IOException;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class CloudPlayback {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("SpeakersInHeads-Cloud");
    private static final Path DIRECTORY = FabricLoader.getInstance().getGameDir().resolve("speakersinheads-cloud");
    private static final Path ACCESS = DIRECTORY.resolve("private-room.properties");
    private static final Path PREFERENCES = DIRECTORY.resolve("multiplayer.properties");
    private static final CloudTrackCache CACHE = new CloudTrackCache(DIRECTORY.resolve("mp3"), cacheLimit());
    private static final ThreadPoolExecutor IO = new CloudTransferQueue();
    private static final Map<String, State> STATES = new HashMap<>();
    private static final Map<String, Playing> PLAYING = new HashMap<>();
    private static final Set<String> PENDING = new java.util.HashSet<>();
    private static final Map<String, Long> RETRY = new HashMap<>();
    private static final Map<String, Integer> QUEUE_REJECTIONS = new HashMap<>();
    private static final Set<String> SHARING = new java.util.HashSet<>();
    private static final Map<String, Long> UPLOADS = new HashMap<>();
    private static CloudRelayClient relay;
    private static CloudRelayClient.Access access;
    private static WebSocket socket;
    private static CompletableFuture<WebSocket> connecting;
    private static String server;
    private static long generation;
    private static long nextCheck;
    private static long nextPing;
    private static long clockOffset;
    private static long nextConnect;
    private static int failures;
    private static long diagnosticsAt;
    private static long rttMillis = -1;
    private static long driftSamples;
    private static double maxAbsDrift;
    private static long restarts;
    private static boolean ready;
    private static boolean automaticSharing;
    private static String status = "Local mode";
    private static String invitation = "";
    private static String members = "";
    private static CompletableFuture<Void> preferenceWrites = CompletableFuture.completedFuture(null);
    private static java.util.List<RoomMember> roomMembers = java.util.List.of();
    private static java.util.List<CloudRoom> rooms = java.util.List.of();
    public record CloudRoom(String id, String title, String role, int members) {}

    private CloudPlayback() {}

    public static void initialize() {
        ClientTickEvents.END_CLIENT_TICK.register(CloudPlayback::tick);
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> disconnect());
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            if (client.getCurrentServer() == null) return;
            String address = client.getCurrentServer().ip;
            long version = generation;
            io(version, () -> loadPreferences(address), prefs -> {
                if (prefs.auto() && client.getCurrentServer() != null && address.equalsIgnoreCase(client.getCurrentServer().ip)) {
                    connect("", "Player");
                    automaticSharing = prefs.sharing();
                }
            });
        });
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> { disconnect(); IO.shutdownNow(); });
    }

    public static String status() { return status; }
    public static String members() { return members; }
    public static java.util.List<RoomMember> roomMembers() { return roomMembers; }
    public static String takeInvite() { String copy = invitation; invitation = ""; return copy; }
    public static boolean isAdmin() { return access != null && "admin".equals(access.role()); }
    public static boolean enabled() { return relay != null; }
    public static boolean automaticSharing() { return automaticSharing; }
    public static java.util.List<CloudRoom> rooms() { return rooms; }
    public static String currentServer() {
        var current = Minecraft.getInstance().getCurrentServer();
        return current == null ? "No multiplayer server" : current.ip;
    }
    public static String currentRoom() { return access == null ? "" : access.room(); }
    public static String sharedSources() {
        return STATES.values().stream().filter(state -> !state.removed())
                .map(State::title).limit(3).collect(java.util.stream.Collectors.joining(", "));
    }
    public static boolean connected() { return ready; }
    private static String serverHash(String server) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(digest.digest(server.strip().toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    public static void refreshRooms() {
        if (access == null || relay == null) { status = "Connect with your invitation first"; return; }
        var transport = relay; var identity = access; String hash = serverHash(server);
        io(generation, () -> transport.rooms(identity, hash), list -> {
            rooms = list.stream().map(room -> new CloudRoom(room.id(), room.title(), room.role(), room.members())).toList();
            status = "Rooms updated";
        });
    }
    public static void registerCurrentRoom() {
        if (access == null || relay == null || !isAdmin()) { status = "Only the original room admin can register this room"; return; }
        var transport = relay; var identity = access; String hash = serverHash(server);
        io(generation, () -> transport.createRoom(identity, hash, identity.room(), identity.room()), ignored -> refreshRooms());
    }
    public static void createRoom(String title) {
        if (access == null || relay == null) { status = "Connect with your invitation first"; return; }
        if (title == null || title.isBlank() || title.length() > 48) { status = "Enter a room name (1-48 characters)"; return; }
        var transport = relay; var identity = access; String hash = serverHash(server);
        io(generation, () -> transport.createRoom(identity, hash, title.strip(), null), room -> {
            switchRoom(new CloudRelayClient.Access(room.id(), identity.token(), room.role()));
        });
    }
    public static void selectRoom(CloudRoom room) {
        if (room == null || access == null) return;
        switchRoom(new CloudRelayClient.Access(room.id(), access.token(), room.role()));
    }
    public static void joinInvitation(String invite) {
        if (access == null || relay == null) { status = "Connect to your saved room first"; return; }
        if (!CloudRelayClient.validInvitation(invite)) { status = "Enter a valid invitation code"; return; }
        var transport = relay; var identity = access;
        io(generation, () -> transport.joinRoom(identity, invite), CloudPlayback::switchRoom);
    }
    private static void switchRoom(CloudRelayClient.Access selected) {
        String selectedServer = server;
        disconnect();
        server = selectedServer;
        relay = new CloudRelayClient();
        access = selected;
        io(generation, () -> { saveAccess(selectedServer, selected); return true; }, ignored -> {});
        startSocket();
    }
    public static void toggleAutomaticSharing() {
        if (!ready) { status = "Connect to a room before enabling sharing"; return; }
        automaticSharing = !automaticSharing;
        persistPreferences(server, true, automaticSharing);
        status = automaticSharing ? "Automatic MP3 sharing enabled for this session" : "Automatic sharing disabled";
    }

    public static void connect(String invite, String label) {
        Minecraft client = Minecraft.getInstance();
        if (client.getCurrentServer() == null) { status = "Join your multiplayer server first"; return; }
        if (!invite.isBlank() && !CloudRelayClient.validInvitation(invite)) {
            status = "Paste the 43-character invitation code, not a URL";
            LOGGER.info("Cloud connection rejected: invitation format invalid");
            return;
        }
        disconnect();
        server = client.getCurrentServer().ip;
        String selectedServer = server;
        CloudRelayClient selectedRelay = new CloudRelayClient();
        relay = selectedRelay;
        long version = generation;
        status = "Checking room access";
        io(version, () -> invite.isBlank() ? loadAccess(selectedServer) : selectedRelay.join(invite, label), result -> {
            access = result;
            io(version, () -> { saveAccess(selectedServer, result); return true; }, ignored -> {});
            persistPreferences(selectedServer, true, automaticSharing);
            startSocket();
        });
    }

    public static void localMode() {
        var current = Minecraft.getInstance().getCurrentServer();
        String previousServer = server != null ? server : current == null ? null : current.ip;
        disconnect();
        if (previousServer != null) persistPreferences(previousServer, false, false);
    }

    public static void disconnect() {
        generation++;
        for (String id : Set.copyOf(PLAYING.keySet())) stop(id);
        STATES.clear();
        PENDING.clear();
        RETRY.clear();
        QUEUE_REJECTIONS.clear();
        SHARING.clear();
        UPLOADS.clear();
        ready = false;
        automaticSharing = false;
        if (connecting != null) connecting.cancel(true);
        if (socket != null) socket.abort();
        if (relay != null) relay.close();
        connecting = null;
        socket = null;
        relay = null;
        access = null;
        status = "Local mode";
        members = "";
        roomMembers = java.util.List.of();
        rooms = java.util.List.of();
        invitation = "";
        failures = 0;
        nextCheck = nextPing = nextConnect = clockOffset = 0;
        diagnosticsAt = driftSamples = restarts = 0;
        rttMillis = -1;
        maxAbsDrift = 0;
    }

    private static void startSocket() {
        long version = generation;
        status = "Connecting to room " + access.room();
        var future = relay.connect(access, (ws, payload) -> main(version, () -> {
            try { receive(ws, payload); }
            catch (RuntimeException invalid) { ws.abort(); broken(ws, false); }
        }),
                (ws, code) -> main(version, () -> broken(ws, code == 1008)));
        connecting = future;
        future.whenComplete((ws, error) -> main(version, () -> {
            if (future != connecting) { if (ws != null && ws != socket) ws.abort(); return; }
            connecting = null;
            if (error == null) socket = ws;
            else {
                Throwable cause = error instanceof java.util.concurrent.CompletionException ? error.getCause() : error;
                if (cause instanceof java.net.http.WebSocketHandshakeException handshake
                        && handshake.getResponse().statusCode() == 401) broken(null, true);
                else broken(null, false);
            }
        }));
    }

    private static void broken(WebSocket old, boolean denied) {
        if (socket != null && old != socket) return;
        socket = null;
        ready = false;
        LOGGER.warn("Cloud WebSocket disconnected; access denied: {}", denied);
        if (denied) { disconnect(); status = "Room access was revoked or expired"; return; }
        long delay = 1_000L << Math.min(5, failures++);
        nextConnect = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delay + ThreadLocalRandom.current().nextInt(750));
        status = "Relay disconnected. Reconnecting";
    }

    private static void receive(WebSocket ws, JsonObject value) {
        if (socket != null && socket != ws) return;
        if (value.get("v").getAsInt() != 1) { ws.abort(); broken(ws, true); return; }
        switch (value.get("type").getAsString()) {
            case "snapshot" -> {
                socket = ws;
                ready = true;
                LOGGER.info("Cloud WebSocket connected; room snapshot received");
                failures = 0;
                clockOffset = value.get("now").getAsLong() - nowMillis();
                STATES.clear();
                for (var entry : value.getAsJsonArray("speakers")) accept(State.parse(entry.getAsJsonObject()));
                for (String id : Set.copyOf(PLAYING.keySet())) if (!STATES.containsKey(id)) stop(id);
                status = "Connected to room " + access.room();
                nextPing = 0;
            }
            case "state" -> accept(State.parse(value.getAsJsonObject("speaker")));
            case "pong" -> {
                long now = nowMillis();
                long sent = value.get("sent").getAsLong();
                if (now >= sent && now - sent < 1_000) {
                    rttMillis = now - sent;
                    clockOffset = value.get("now").getAsLong() - (now + sent) / 2;
                }
            }
            case "error" -> {
                status = "Relay: " + value.get("error").getAsString();
                if ("stale_revision".equals(value.get("error").getAsString())) { ws.abort(); broken(ws, false); }
            }
            default -> { }
        }
        nextCheck = 0;
    }

    private static void accept(State state) {
        State previous = STATES.get(state.id());
        if (previous == null || state.revision() > previous.revision()) {
            STATES.put(state.id(), state);
            if (previous != null && state.timelineRevision() == previous.timelineRevision())
                SpeakerAudioManager.setSharedVolume(uuid(state.id()), state.volume() / 100.0f);
            QUEUE_REJECTIONS.remove(state.id());
            RETRY.remove(state.id());
        }
    }

    private static void tick(Minecraft client) {
        if (relay == null || access == null) return;
        if (client.getCurrentServer() == null || !server.equalsIgnoreCase(client.getCurrentServer().ip)) {
            disconnect();
            return;
        }
        long now = System.nanoTime();
        if (dev.klxsh.speakersinheads.ClientPreferences.cloudDiagnostics() && now >= diagnosticsAt) {
            LOGGER.info("Cloud diagnostics: rttMs={} offsetMs={} driftSamples={} maxAbsDriftMs={} restarts={} active={} pending={} queued={}",
                    rttMillis, clockOffset, driftSamples, Math.round(maxAbsDrift * 1000), restarts, PLAYING.size(), PENDING.size(), IO.getQueue().size());
            diagnosticsAt = now + TimeUnit.SECONDS.toNanos(30);
            driftSamples = restarts = 0;
            maxAbsDrift = 0;
        }
        if (socket == null && connecting == null && now >= nextConnect) startSocket();
        if (ready && now >= nextPing) {
            JsonObject ping = envelope("ping");
            ping.addProperty("sent", nowMillis());
            send(ping);
            nextPing = now + TimeUnit.SECONDS.toNanos(25);
        }
        if (client.level == null || client.player == null || now < nextCheck) return;
        nextCheck = now + TimeUnit.MILLISECONDS.toNanos(950);
        String dim = client.level.dimension().identifier().toString();
        for (State stored : STATES.values()) {
            if (stored.removed() || !stored.dimension().equals(dim) || !"playing".equals(stored.mode())) {
                stop(stored.id());
                continue;
            }
            State state = stored.at(nowMillis() + clockOffset);
            if (state == null) { stop(stored.id()); continue; }
            Playing old = PLAYING.get(state.id());
            boolean sameTrack = old != null && old.revision() == state.timelineRevision() && old.hash().equals(state.hash());
            if (state.heads().stream().noneMatch(pos -> pos.distSqr(client.player.blockPosition()) <= (double) state.radius() * state.radius())) {
                stop(state.id());
                continue;
            }
            if (sameTrack) {
                double expected = position(state, old.duration());
                double actual = SpeakerAudioManager.sharedSeconds(uuid(state.id()));
                if (dev.klxsh.speakersinheads.ClientPreferences.cloudDiagnostics() && actual >= 0) {
                    driftSamples++;
                    maxAbsDrift = Math.max(maxAbsDrift, Math.abs(actual - expected));
                }
                if (actual >= 0 && (Math.abs(actual - expected) < 0.75 ||
                        now - old.started() < TimeUnit.SECONDS.toNanos(15) && actual - expected < 0.75)
                        || actual < 0 && old.duration() > 0 && expected >= old.duration())
                    continue;
            }
            if (now < RETRY.getOrDefault(state.id(), 0L) || !PENDING.add(state.id())) continue;
            if (old != null && old.hash().equals(state.hash())) {
                PENDING.remove(state.id());
                apply(client, state, old.path(), old.duration(), false);
            } else {
                long version = generation;
                CloudRelayClient selectedRelay = relay;
                CloudRelayClient.Access selectedAccess = access;
                try {
                    CompletableFuture.supplyAsync(() -> {
                        try {
                            Path file = selectedRelay.get(selectedAccess, state.hash(), CACHE, percent ->
                                    main(version, () -> status = "Downloading shared MP3: " + percent + "%"));
                            return new Download(file, AudioMetadataResolver.getDurationSeconds(file));
                        } catch (InterruptedException error) {
                            Thread.currentThread().interrupt();
                            throw new java.util.concurrent.CompletionException(error);
                        } catch (IOException error) { throw new java.util.concurrent.CompletionException(error); }
                    }, IO).whenComplete((download, problem) -> client.execute(() -> {
                        if (version != generation || STATES.get(state.id()) != stored || client.level == null
                                || !dim.equals(client.level.dimension().identifier().toString())) {
                            if (download != null) CACHE.release(state.hash());
                            if (version == generation) PENDING.remove(state.id());
                            return;
                        }
                        PENDING.remove(state.id());
                        if (problem != null) {
                            RETRY.put(state.id(), System.nanoTime() + TimeUnit.SECONDS.toNanos(20));
                            status = safeError(problem);
                            return;
                        }
                        State latest = stored.at(nowMillis() + clockOffset);
                        if (latest == null || !latest.hash().equals(state.hash())) CACHE.release(state.hash());
                        else {
                            apply(client, latest, download.file(), download.duration(), true);
                            status = "Playing shared MP3";
                        }
                    }));
                    QUEUE_REJECTIONS.remove(state.id());
                } catch (java.util.concurrent.RejectedExecutionException full) {
                    PENDING.remove(state.id());
                    int attempts = QUEUE_REJECTIONS.merge(state.id(), 1, Integer::sum);
                    RETRY.put(state.id(), attempts >= 3 ? Long.MAX_VALUE : now + TimeUnit.SECONDS.toNanos(20));
                    status = attempts >= 3 ? "Cloud queue full; reconnect or update playback" : "Cloud transfer queue is full";
                }
            }
        }
    }

    private static void apply(Minecraft client, State state, Path file, double duration, boolean acquired) {
        Playing old = PLAYING.get(state.id());
        if (old != null) {
            if (dev.klxsh.speakersinheads.ClientPreferences.cloudDiagnostics()) restarts++;
            SpeakerAudioManager.stopShared(uuid(state.id()));
            if (acquired) CACHE.release(old.hash());
        }
        PLAYING.put(state.id(), new Playing(state.timelineRevision(), state.hash(), file, duration, System.nanoTime()));
        double offset = position(state, duration);
        if (duration > 0 && offset >= duration) return;
        MusicTrack track = new MusicTrack(file, state.title(), true);
        if (state.raw().has("stereo")) {
            JsonArray channels = state.raw().getAsJsonArray("stereo");
            JsonArray gains = state.raw().has("stereoGain") ? state.raw().getAsJsonArray("stereoGain") : null;
            SpeakerAudioManager.playSharedPair(track, uuid(state.id()), client.level.dimension().identifier(),
                    block(channels.get(0).getAsJsonArray()), block(channels.get(1).getAsJsonArray()), state.volume() / 100.0f,
                    gains == null ? 1 : gains.get(0).getAsFloat() / 100, gains == null ? 1 : gains.get(1).getAsFloat() / 100, state.radius(), offset, duration);
        } else SpeakerAudioManager.playShared(track, uuid(state.id()),
                client.level.dimension().identifier(), state.heads(), state.volume() / 100.0f, state.radius(), offset);
    }

    private static BlockPos block(JsonArray coords) {
        if (coords.size() != 3) throw new IllegalArgumentException("Invalid speaker coordinate");
        return new BlockPos(coords.get(0).getAsInt(), coords.get(1).getAsInt(), coords.get(2).getAsInt());
    }
    private static JsonArray coordinate(BlockPos pos) {
        JsonArray coords = new JsonArray(); coords.add(pos.getX()); coords.add(pos.getY()); coords.add(pos.getZ()); return coords;
    }

    private static UUID uuid(String value) {
        return UUID.nameUUIDFromBytes(("sih-cloud:" + value).getBytes(StandardCharsets.UTF_8));
    }

    private static double position(State state, double duration) {
        double seconds = (state.offset() + Math.max(0L, nowMillis() + clockOffset - state.anchor())) / 1000.0;
        return state.loop() && duration > 0 ? seconds % duration : seconds;
    }

    private static void stop(String id) {
        Playing old = PLAYING.remove(id);
        if (old != null) {
            SpeakerAudioManager.stopShared(uuid(id));
            CACHE.release(old.hash());
        }
    }

    public static boolean share(BlockPos head, MusicTrack track) {
        return upload(head, track, false);
    }

    public static void append(BlockPos head, MusicTrack track) {
        upload(head, track, true);
    }

    private static boolean upload(BlockPos head, MusicTrack track, boolean append) {
        if (!ready || track == null || !track.fileName().toLowerCase(java.util.Locale.ROOT).endsWith(".mp3")) {
            status = "Connect to a room and select an MP3 first";
            return false;
        }
        Minecraft client = Minecraft.getInstance();
        if (client.level == null) return false;
        String dimension = client.level.dimension().identifier().toString();
        var group = SpeakerAudioManager.getSpeakerGroup(head).orElse(null);
        var pair = group == null ? dev.klxsh.speakersinheads.audio.StereoPairManager.findPairFor(client.level.dimension().identifier(), head).orElse(null) : null;
        Set<BlockPos> heads = group != null ? group.members() : pair != null ? Set.of(pair.leftPos(), pair.rightPos()) : Set.of(head.immutable());
        BlockPos left = pair == null ? null : pair.isSwapped() ? pair.rightPos() : pair.leftPos();
        BlockPos right = pair == null ? null : pair.isSwapped() ? pair.leftPos() : pair.rightPos();
        if (heads.isEmpty() || heads.size() > 16) { status = "Share at most 16 speakers in one group"; return false; }
        State listed = stateAt(head);
        if (append && (listed == null || listed.raw().getAsJsonArray("queue").size() >= 32)) {
            status = "Share a speaker first, or make room in its playlist";
            return false;
        }
        String id = listed == null ? id(dimension, heads) : listed.id();
        long uploadSequence = UPLOADS.merge(id, 1L, Long::sum);
        var selectedRelay = relay;
        var selectedAccess = access;
        String title = track.title().replaceAll("[\\p{Cntrl}]", " ").strip();
        String display = title.isEmpty() ? "Shared MP3" : title.substring(0, Math.min(128, title.length()));
        status = "Verifying or uploading MP3";
        long version = generation;
        io(version, () -> {
            long duration = Math.round(1000.0 * AudioMetadataResolver.getDurationSeconds(track.path()));
            if (duration <= 0 || duration > 86_400_000) throw new IOException("Could not determine MP3 duration");
            return new Uploaded(selectedRelay.upload(selectedAccess, track.path(), percent ->
                    main(version, () -> status = "Uploading shared MP3: " + percent + "%")), duration);
        }, uploaded -> {
            if (!ready || client.level == null || !dimension.equals(client.level.dimension().identifier().toString()) ||
                    UPLOADS.getOrDefault(id, 0L) != uploadSequence) return;
            State previous = STATES.get(id);
            if (append && (previous == null || previous.removed())) return;
            JsonObject update = envelope("speaker");
            update.addProperty("id", id);
            update.addProperty("base", previous == null ? 0 : previous.revision());
            update.addProperty("dimension", dimension);
            JsonArray coords = new JsonArray();
            for (BlockPos coordinate : heads) {
                JsonArray block = new JsonArray();
                block.add(coordinate.getX()); block.add(coordinate.getY()); block.add(coordinate.getZ());
                coords.add(block);
            }
            update.add("heads", coords);
            if (pair != null) {
                JsonArray stereo = new JsonArray(); stereo.add(coordinate(left)); stereo.add(coordinate(right)); update.add("stereo", stereo);
                JsonArray gains = new JsonArray(); gains.add(Math.round(pair.leftVolume() * 100)); gains.add(Math.round(pair.rightVolume() * 100)); update.add("stereoGain", gains);
            }
            JsonArray queue = new JsonArray();
            queue.add(uploaded.hash());
            JsonArray durations = new JsonArray();
            durations.add(uploaded.duration());
            JsonArray titles = new JsonArray();
            titles.add(display);
            update.add("queue", queue);
            update.add("durations", durations);
            update.add("titles", titles);
            update.addProperty("index", 0);
            update.addProperty("title", display);
            update.addProperty("offset", 0);
            update.addProperty("state", "playing");
            update.addProperty("volume", (int) Math.round(100 * (group != null ? group.volume() : pair != null ? pair.pairMasterVolume() : SpeakerAudioManager.headVolume(head))));
            update.addProperty("radius", Math.max(1, Math.min(128, (int) Math.round(SpatialSettings.get().maxDistance()))));
            update.addProperty("loop", dev.klxsh.speakersinheads.music.PlaybackSettings.repeatMode()
                    == dev.klxsh.speakersinheads.music.PlaybackSettings.RepeatMode.REPEAT_ONE);
            if (append) {
                update = previous.commandAt(nowMillis() + clockOffset);
                queue = update.getAsJsonArray("queue");
                if (queue.size() >= 32 || queue.asList().stream().anyMatch(value -> uploaded.hash().equals(value.getAsString()))) {
                    status = "Playlist already contains this MP3 or is full";
                    return;
                }
                queue.add(uploaded.hash());
                update.getAsJsonArray("durations").add(uploaded.duration());
                update.getAsJsonArray("titles").add(display);
            }
            send(update);
            SHARING.add(id);
            status = "Shared " + display;
        });
        return true;
    }

    public static boolean sharedPlay(BlockPos head, MusicTrack track) {
        State state = stateAt(head);
        return ready && (automaticSharing || state != null && SHARING.contains(state.id())) && share(head, track);
    }

    public static String sharedMode(BlockPos head) {
        State state = stateAt(head);
        if (state == null || !ready) return null;
        return switch (state.mode()) {
            case "paused" -> "Paused";
            case "playing" -> "Playing";
            default -> "Stopped";
        };
    }

    public static void settings(BlockPos head, Float volume, Boolean loop) {
        command(head, null, null, volume, loop);
    }

    public static boolean control(BlockPos head, String mode, Double time) {
        if ("stopped".equals(mode)) {
            var client = Minecraft.getInstance();
            if (client.level != null) {
                var dimension = client.level.dimension().identifier();
                var group = SpeakerAudioManager.getSpeakerGroup(head).orElse(null);
                var pair = group == null ? dev.klxsh.speakersinheads.audio.StereoPairManager.findPairFor(dimension, head).orElse(null) : null;
                Set<BlockPos> heads = group != null ? group.members() : pair != null ? Set.of(pair.leftPos(), pair.rightPos()) : Set.of(head.immutable());
                State state = stateAt(head);
                UPLOADS.merge(state == null ? id(dimension.toString(), heads) : state.id(), 1L, Long::sum);
            }
        }
        return command(head, mode, time, null, null);
    }

    private static boolean command(BlockPos head, String mode, Double time, Float volume, Boolean loop) {
        if (!ready) return false;
        State state = stateAt(head);
        if (state == null) return false;
        JsonObject update = state.commandAt(nowMillis() + clockOffset);
        if (mode != null) update.addProperty("state", mode);
        if (volume != null) update.addProperty("volume", Math.round(volume * 100));
        if (loop != null) update.addProperty("loop", loop);
        if (mode == null && time == null) update.addProperty("intent", "settings");
        double seconds = time == null ? update.get("offset").getAsLong() / 1000.0 : time;
        if ("stopped".equals(mode)) seconds = 0;
        update.addProperty("offset", Math.min(86_400_000L, Math.max(0, Math.round(seconds * 1000))));
        send(update);
        return true;
    }

    public static void remove(BlockPos head) {
        State state = stateAt(head);
        if (!ready || state == null) return;
        JsonObject update = envelope("remove");
        update.addProperty("id", state.id());
        update.addProperty("base", state.revision());
        send(update);
        SHARING.remove(state.id());
    }

    private static State stateAt(BlockPos head) {
        var level = Minecraft.getInstance().level;
        if (level == null) return null;
        String dim = level.dimension().identifier().toString();
        return STATES.values().stream().filter(state -> !state.removed() && dim.equals(state.dimension()) && state.heads().contains(head))
                .findFirst().orElse(null);
    }

    private static String id(String dim, Set<BlockPos> heads) {
        return uuid(dim + heads.stream().map(BlockPos::asLong).sorted().toList()).toString();
    }

    public static void refreshMembers() {
        if (access == null) return;
        var transport = relay; var room = access;
        io(generation, () -> transport.members(room), data -> {
            roomMembers = data.getAsJsonArray("members").asList().stream().map(value -> {
                JsonObject member = value.getAsJsonObject();
                return new RoomMember(member.get("id").getAsString(), member.get("label").getAsString(),
                        member.get("role").getAsString());
            }).toList();
            members = roomMembers.stream().map(RoomMember::label).collect(java.util.stream.Collectors.joining(", "));
            status = "Cloud downloads: " + data.get("downloaded").getAsLong() / 1_000_000 + " / "
                    + data.get("downloadLimit").getAsLong() / 1_000_000 + " MB today";
        });
    }

    public static void revoke(RoomMember member) {
        if (!isAdmin() || member == null) return;
        var transport = relay; var room = access;
        io(generation, () -> { transport.revoke(room, member.id()); return true; }, result -> refreshMembers());
    }

    public static void createInvite() {
        if (!isAdmin()) { status = "Only room admins can create invitations"; return; }
        var transport = relay; var room = access;
        io(generation, () -> transport.invite(room), value -> { invitation = value; status = "Invitation ready to copy (1 hour)"; });
    }

    private static JsonObject envelope(String type) {
        JsonObject value = new JsonObject();
        value.addProperty("v", 1);
        value.addProperty("type", type);
        return value;
    }

    private static void send(JsonObject value) {
        WebSocket ws = socket;
        if (ws != null) ws.sendText(value.toString(), true).exceptionally(problem -> {
            long version = generation;
            main(version, () -> broken(ws, false));
            return null;
        });
    }

    private static CloudRelayClient.Access loadAccess(String server) throws IOException {
        if (!Files.isRegularFile(ACCESS)) throw new IOException("Enter a room invitation");
        Properties stored = new Properties();
        try (var reader = Files.newBufferedReader(ACCESS)) { stored.load(reader); }
        if (!server.equalsIgnoreCase(stored.getProperty("server", ""))) throw new IOException("Saved room belongs to another Minecraft server");
        return new CloudRelayClient.Access(stored.getProperty("room"), stored.getProperty("token"), stored.getProperty("role"));
    }

    private record Preferences(boolean auto, boolean sharing) {}
    private static Preferences loadPreferences(String server) throws IOException {
        if (!Files.isRegularFile(PREFERENCES)) return new Preferences(false, false);
        Properties values = new Properties();
        try (var reader = Files.newBufferedReader(PREFERENCES)) { values.load(reader); }
        if (!server.equalsIgnoreCase(values.getProperty("server", ""))) return new Preferences(false, false);
        return new Preferences(Boolean.parseBoolean(values.getProperty("auto", "false")), Boolean.parseBoolean(values.getProperty("sharing", "false")));
    }
    private static void persistPreferences(String address, boolean auto, boolean sharing) {
        if (address == null) return;
        preferenceWrites = preferenceWrites.handle((unused, problem) -> null).thenRunAsync(() -> {
            try {
                Files.createDirectories(DIRECTORY);
                Path temp = Files.createTempFile(DIRECTORY, "multiplayer-", ".part");
                try {
                    Properties values = new Properties();
                    values.setProperty("server", address); values.setProperty("auto", Boolean.toString(auto)); values.setProperty("sharing", Boolean.toString(sharing));
                    try (var writer = Files.newBufferedWriter(temp)) { values.store(writer, null); }
                    Files.move(temp, PREFERENCES, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } finally { Files.deleteIfExists(temp); }
            } catch (IOException problem) { LOGGER.warn("Could not save cloud preferences: {}", problem.getClass().getSimpleName()); }
        }, IO);
    }

    private static void saveAccess(String server, CloudRelayClient.Access value) throws IOException {
        Files.createDirectories(DIRECTORY);
        Path temporary = Files.createTempFile(DIRECTORY, "private-room-", ".part");
        try {
            Properties stored = new Properties();
            stored.setProperty("server", server);
            stored.setProperty("room", value.room());
            stored.setProperty("token", value.token());
            stored.setProperty("role", value.role());
            try (var writer = Files.newBufferedWriter(temporary)) { stored.store(writer, null); }
            Files.move(temporary, ACCESS, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally { Files.deleteIfExists(temporary); }
    }

    @FunctionalInterface private interface Task<T> { T run() throws IOException, InterruptedException; }

    private static <T> void io(long version, Task<T> action, java.util.function.Consumer<T> success) {
        try {
            CompletableFuture.supplyAsync(() -> {
                try { return action.run(); }
                catch (IOException | InterruptedException problem) { throw new java.util.concurrent.CompletionException(problem); }
            }, IO).whenComplete((result, failure) -> main(version, () -> {
                if (failure == null) success.accept(result);
                else {
                    status = safeError(failure);
                    Throwable cause = failure instanceof java.util.concurrent.CompletionException ? failure.getCause() : failure;
                    LOGGER.warn("Cloud operation failed: {}", cause == null ? "unknown" : cause.getClass().getSimpleName());
                }
            }));
        } catch (java.util.concurrent.RejectedExecutionException full) { status = "Cloud transfer queue is full"; }
    }

    private static void main(long version, Runnable action) {
        Minecraft.getInstance().execute(() -> { if (version == generation) action.run(); });
    }

    private static String safeError(Throwable failure) {
        Throwable cause = failure instanceof java.util.concurrent.CompletionException ? failure.getCause() : failure;
        if (cause instanceof IOException && cause.getClass() == IOException.class) return cause.getMessage();
        return "Cloud operation failed";
    }

    private static long cacheLimit() {
        long mib = Long.getLong("sih.cloud.cacheMiB", 256);
        return Math.max(32, Math.min(8192, mib)) * 1024L * 1024L;
    }

    private static long nowMillis() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()); }
    private record Playing(long revision, String hash, Path path, double duration, long started) {}
    private record Download(Path file, double duration) {}
    private record Uploaded(String hash, long duration) {}
    public record RoomMember(String id, String label, String role) {}

    private record State(String id, long revision, boolean removed, String dimension, Set<BlockPos> heads, String hash,
                         String title, String mode, long offset, long anchor, int volume, int radius, boolean loop,
                         JsonObject raw) {
        long timelineRevision() { return raw.has("timelineRevision") ? raw.get("timelineRevision").getAsLong() : revision; }
        private Cursor cursor(long now) {
            JsonArray durations = raw.getAsJsonArray("durations");
            int first = raw.get("index").getAsInt();
            long position = offset + ("playing".equals(mode) ? Math.max(0L, now - anchor) : 0);
            JsonArray hashes = raw.getAsJsonArray("queue");
            for (int i = 0; i < first; i++) position += durations.get(i).getAsLong();
            long total = 0;
            for (var duration : durations) total += duration.getAsLong();
            if (total <= 0 || total > 32L * 86_400_000L) throw new IllegalArgumentException("Invalid playlist duration");
            if (loop) position %= total;
            for (int i = 0; i < hashes.size(); i++) {
                long length = durations.get(i).getAsLong();
                if (position < length) return new Cursor(i, position);
                position -= length;
            }
            return null;
        }

        State at(long now) {
            Cursor cursor = cursor(now);
            if (cursor == null) return null;
            return new State(id, revision, false, dimension, heads,
                    raw.getAsJsonArray("queue").get(cursor.index()).getAsString(),
                    raw.getAsJsonArray("titles").get(cursor.index()).getAsString(),
                    mode, cursor.offset(), now, volume, radius, false, raw);
        }

        JsonObject commandAt(long now) {
            JsonObject update = raw.deepCopy();
            update.addProperty("v", 1);
            update.addProperty("type", "speaker");
            update.addProperty("base", revision);
            Cursor cue = cursor(now);
            update.addProperty("index", cue == null ? 0 : cue.index());
            update.addProperty("offset", cue == null ? 0 : cue.offset());
            if (cue == null) update.addProperty("state", "stopped");
            return update;
        }

        static State parse(JsonObject json) {
            String id = json.get("id").getAsString();
            long revision = json.get("revision").getAsLong();
            if (!id.matches("[a-z0-9_-]{1,48}") || revision < 1) throw new IllegalArgumentException("Invalid speaker");
            if (json.has("removed") && json.get("removed").getAsBoolean())
                return new State(id, revision, true, "", Set.of(), "", "", "stopped", 0, 0, 0, 0, false, json);
            Set<BlockPos> heads = new LinkedHashSet<>();
            for (var head : json.getAsJsonArray("heads")) {
                var coords = head.getAsJsonArray();
                heads.add(new BlockPos(coords.get(0).getAsInt(), coords.get(1).getAsInt(), coords.get(2).getAsInt()));
            }
            if (json.has("stereo")) {
                JsonArray stereo = json.getAsJsonArray("stereo");
                if (stereo.size() != 2 || heads.size() != 2 || !heads.contains(block(stereo.get(0).getAsJsonArray())) ||
                        !heads.contains(block(stereo.get(1).getAsJsonArray())) || block(stereo.get(0).getAsJsonArray()).equals(block(stereo.get(1).getAsJsonArray())))
                    throw new IllegalArgumentException("Invalid stereo channels");
                if (json.has("stereoGain")) {
                    JsonArray gains = json.getAsJsonArray("stereoGain");
                    if (gains.size() != 2 || gains.asList().stream().anyMatch(value -> value.getAsInt() < 0 || value.getAsInt() > 100))
                        throw new IllegalArgumentException("Invalid stereo gain");
                }
            }
            String hash = json.getAsJsonArray("queue").get(json.get("index").getAsInt()).getAsString();
            JsonArray queue = json.getAsJsonArray("queue");
            JsonArray durations = json.getAsJsonArray("durations");
            JsonArray titles = json.getAsJsonArray("titles");
            if (queue.isEmpty() || queue.size() > 32 || durations.size() != queue.size() || titles.size() != queue.size()
                    || durations.asList().stream().anyMatch(value -> value.getAsLong() < 1 || value.getAsLong() > 86_400_000)
                    || queue.asList().stream().anyMatch(value -> !value.getAsString().matches("[a-f0-9]{64}")))
                throw new IllegalArgumentException("Invalid cloud playlist");
            int radius = json.get("radius").getAsInt();
            if (!hash.matches("[a-f0-9]{64}") || heads.isEmpty() || heads.size() > 16 || radius < 1 || radius > 128)
                throw new IllegalArgumentException("Invalid speaker state");
            return new State(id, revision, false, json.get("dimension").getAsString(), Set.copyOf(heads), hash,
                    json.get("title").getAsString(), json.get("state").getAsString(), json.get("offset").getAsLong(),
                    json.get("anchor").getAsLong(), json.get("volume").getAsInt(), radius, json.get("loop").getAsBoolean(), json);
        }
    }

    private record Cursor(int index, long offset) {}
}
