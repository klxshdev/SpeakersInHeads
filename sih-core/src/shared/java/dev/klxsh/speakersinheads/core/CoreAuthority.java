package dev.klxsh.speakersinheads.core;

import dev.klxsh.speakersinheads.protocol.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;
import static dev.klxsh.speakersinheads.protocol.CorePacket.*;

/** Single storage-worker owned authority; deliberately independent of Bukkit for integration tests. */
public final class CoreAuthority implements AutoCloseable {
    public record Access(boolean publish, boolean administer) {}
    private record Upload(String hash, long size, long request, TrackUpload file, long touched, long offset) {}
    private final SpeakerRegistry registry = new SpeakerRegistry(256, 32);
    private final Map<UUID, Access> peers = new HashMap<>();
    private final Map<UUID, Long> commands = new HashMap<>();
    private record Reservation(UUID owner,long operation) {}
    private final Map<UUID,Reservation> reservations=new HashMap<>();
    private final Map<UUID, Upload> uploads = new HashMap<>();
    private final Map<String, Long> tracks = new HashMap<>();
    private record Waiting(UUID player,CorePacket offer) {}
    private final Map<String,List<Waiting>> waiting=new HashMap<>();
    private boolean closing;
    private final Path directory, snapshot;
    private final BiConsumer<UUID, CorePacket> send;
    private final LongSupplier clock;
    private long stored, reserved;
    private boolean dirty;
    private final long storageLimit;

    public CoreAuthority(Path root, BiConsumer<UUID, CorePacket> send, LongSupplier clock) throws IOException {
        this(root,send,clock,512L*1024*1024);
    }
    public CoreAuthority(Path root, BiConsumer<UUID, CorePacket> send, LongSupplier clock, long storageLimit) throws IOException {
        if(storageLimit<4 || storageLimit>8_589_934_592L)throw new IllegalArgumentException("Invalid storage quota");
        this.storageLimit=storageLimit;
        this.send = send; this.clock = clock; directory = root.resolve("tracks"); snapshot = root.resolve("speakers.bin");
        Files.createDirectories(directory);
        try (var files = Files.list(directory)) {
            for (Path file : files.toList()) {
                String name = file.getFileName().toString();
                if (name.matches("upload-.*\\.part")) Files.deleteIfExists(file);
                else if (name.matches("[a-f0-9]{64}\\.mp3")) {
                    long size = Files.size(file);
                    if (size >= 4 && size <= TrackUpload.MAX_BYTES) { tracks.put(name.substring(0,64), size); stored += size; }
                }
            }
        }
        registry.restore(SpeakerStore.load(snapshot, clock.getAsLong()));
        // A reservation has no verified media and cannot survive its upload connection.
        for(var source:registry.snapshot())if(source.track().equals("0".repeat(64)) && source.timeline().playing())stopReservation(source.owner(),source.id());
    }
    public void join(UUID player, Access access) {
        peers.put(player, access);
        send.accept(player, of(SNAPSHOT, 0, NONE, 4|8|(access.publish?1:0)|(access.administer?2:0), "begin"));
        for (var source : registry.snapshot()) state(player, source);
        send.accept(player, of(SNAPSHOT, 0, NONE, 0, "end"));
    }
    public void access(UUID player, Access access) { if (peers.containsKey(player)) peers.put(player, access); }
    public void leave(UUID player) {
        peers.remove(player);commands.remove(player);cancelUpload(player);
        for(var group:waiting.values())group.removeIf(w->w.player.equals(player));
        waiting.values().removeIf(List::isEmpty);
        for(var entry:List.copyOf(reservations.entrySet()))if(entry.getValue().owner.equals(player))stopReservation(player,entry.getKey());
    }
    private void stopReservation(UUID player,UUID id) {
        reservations.remove(id);
        var source=registry.get(id);
        if(source!=null && source.track().equals("0".repeat(64)))try{control(player,of(CONTROL,0,id,0,"stop"),new Access(true,true));}catch(IOException impossible){throw new java.io.UncheckedIOException(impossible);}
    }
    public void destroyed(String world, SpeakerRegistry.Position position) {
        for (var source : registry.snapshot()) {
            if (!source.world().equals(world) || !source.heads().contains(position)) continue;
            var remaining = source.heads().stream().filter(p -> !p.equals(position)).toList();
            if (source.stereo() || remaining.isEmpty()) {
                reservations.remove(source.id());
                registry.remove(source.owner(),true,source.id(),source.timeline().revision());
                broadcast(of(REMOVED,0,source.id(),source.timeline().revision()+1,"")); dirty=true;
            } else {
                var next = new SpeakerRegistry.Source(source.id(),source.owner(),world,remaining,false,source.track(),source.volume(),source.radius(),
                        source.timeline().settingsChanged(),source.title(),source.leftGain(),source.rightGain());
                registry.replace(source.owner(),true,source.timeline().revision(),next);changed(next);
            }
        }
    }
    public void expire() {
        long now = clock.getAsLong();
        for (UUID player : List.copyOf(uploads.keySet())) if (now - uploads.get(player).touched > 60_000) cancelUpload(player);
        if (dirty) try { persist(); } catch (IOException failure) { throw new java.io.UncheckedIOException(failure); }
        for(var group:waiting.values())for(var waiter:group)if(peers.containsKey(waiter.player))send.accept(waiter.player,of(WAIT,waiter.offer.request(),waiter.offer.id(),0,waiter.offer.text()));
    }
    private void cancelUpload(UUID player) {
        Upload upload = uploads.remove(player);
        if (upload != null) {
            reserved -= upload.size;try { upload.file.close(); } catch (IOException ignored) {}
            for(var entry:List.copyOf(reservations.entrySet()))if(entry.getValue().owner.equals(player) && entry.getValue().operation==upload.request)stopReservation(player,entry.getKey());
            var group=waiting.remove(upload.hash);
            if(group!=null && !closing)for(var waiter:group)if(peers.containsKey(waiter.player))accept(waiter.player,waiter.offer);
        }
    }
    public void accept(UUID player, CorePacket packet) {
        Access access = peers.get(player);
        if (access == null) return;
        if (packet.kind() == PLAY || packet.kind() == LAYOUT || packet.kind() == CONTROL || packet.kind() == REMOVED || packet.kind()==RESERVE || packet.kind()==COMMIT) {
            if (packet.request() <= commands.getOrDefault(player,0L)) return;
            commands.put(player,packet.request());
        }
        try {
            switch (packet.kind()) {
                case TIME -> send.accept(player, of(TIME, packet.request(), NONE, clock.getAsLong(), ""));
                case SNAPSHOT -> join(player, access);
                case OFFER -> offer(player, packet, access);
                case CHUNK -> chunk(player, packet);
                case CANCEL -> {
                    for(var group:waiting.values())group.removeIf(w->w.player.equals(player) && w.offer.request()==packet.request());
                    waiting.values().removeIf(List::isEmpty);
                    Upload upload = uploads.get(player);
                    if (upload != null && upload.request == packet.request()) cancelUpload(player);
                    var reservation=reservations.get(packet.id());
                    if(reservation!=null && reservation.owner.equals(player) && reservation.operation==packet.request()) {
                        reservations.remove(packet.id());
                        var source=registry.get(packet.id());
                        if(source!=null && source.track().equals("0".repeat(64)))stopReservation(player,source.id());
                    }
                }
                case GET -> download(player, packet);
                case PLAY, LAYOUT, RESERVE, COMMIT -> play(player, packet, access);
                case CONTROL -> control(player, packet, access);
                case REMOVED -> remove(player, packet, access);
                default -> throw new IOException("Unsupported request");
            }
        } catch (IOException | IllegalArgumentException failure) {
            if (packet.kind() == CHUNK && uploads.containsKey(player) && uploads.get(player).request == packet.request()) cancelUpload(player);
            // Messages are fixed diagnostics, never include file paths or credentials.
            send.accept(player, of(ERROR, packet.request(), packet.id(), 0, failure.getMessage() == null ? "Request failed" : safe(failure.getMessage())));
        }
    }
    private static String safe(String text) {
        return text.startsWith("Invalid") || text.startsWith("Track") || text.startsWith("Source")
                || text.startsWith("Permission") || text.startsWith("Upload") || text.startsWith("Storage")
                || text.startsWith("Unsupported") ? text.substring(0, Math.min(160, text.length())) : "Storage operation failed";
    }
    private void offer(UUID player, CorePacket packet, Access access) throws IOException {
        if (!access.publish) throw new IOException("Permission denied: sih.publish");
        if(!packet.id().equals(NONE)){
            var reservation=reservations.get(packet.id());
            if(reservation==null || !reservation.owner.equals(player) || reservation.operation!=packet.request())throw new IOException("Source reservation expired or superseded");
        }
        String hash = packet.text(); long size = packet.value();
        if (!hash.matches("[a-f0-9]{64}") || size < 4 || size > TrackUpload.MAX_BYTES) throw new IOException("Invalid track offer");
        Long existing = tracks.get(hash);
        if (existing != null) {
            if (existing != size) throw new IOException("Track size mismatch");
            send.accept(player, of(READY, packet.request(), NONE, size, hash)); return;
        }
        var current=uploads.get(player);
        if(current!=null && current.request==packet.request() && current.hash.equals(hash) && current.size==size){
            send.accept(player,of(NEED,packet.request(),NONE,current.offset,hash));return;
        }
        cancelUpload(player);
        var same=uploads.values().stream().filter(u->u.hash.equals(hash)).findFirst().orElse(null);
        if(same!=null && !packet.id().equals(NONE)) {
            if(same.size!=size)throw new IOException("Track size mismatch");
            if(waiting.values().stream().mapToInt(List::size).sum()>=32)throw new IOException("Upload waiting queue full");
            var group=waiting.computeIfAbsent(hash,ignored->new ArrayList<>());
            group.removeIf(w->w.player.equals(player));group.add(new Waiting(player,packet));
            send.accept(player,of(WAIT,packet.request(),packet.id(),0,hash));return;
        }
        if (uploads.size() >= 4 || same!=null) throw new IOException("Upload busy; retry later");
        if (stored + reserved + size > storageLimit) throw new IOException("Storage quota reached");
        var file = new TrackUpload(directory, hash, size);
        uploads.put(player, new Upload(hash, size, packet.request(), file, clock.getAsLong(), 0)); reserved += size;
        send.accept(player, of(NEED, packet.request(), NONE, 0, hash));
    }
    private void chunk(UUID player, CorePacket packet) throws IOException {
        Upload upload = uploads.get(player);
        if (upload == null || upload.request != packet.request() || !upload.hash.equals(packet.text())) throw new IOException("Invalid upload session");
        if (packet.value() < upload.offset) {
            send.accept(player, of(ACK, packet.request(), NONE, upload.offset, upload.hash)); return;
        }
        byte[] bytes = packet.data(); upload.file.append(packet.value(), bytes);
        long next = packet.value() + bytes.length;
        if (next == upload.size) {
            upload.file.finish(); uploads.remove(player); reserved -= upload.size;
            tracks.put(upload.hash, upload.size); stored += upload.size;
            send.accept(player, of(READY, packet.request(), NONE, next, upload.hash));
            var group=waiting.remove(upload.hash);
            if(group!=null)for(var waiter:group)if(peers.containsKey(waiter.player))send.accept(waiter.player,of(READY,waiter.offer.request(),waiter.offer.id(),next,upload.hash));
        } else {
            uploads.put(player, new Upload(upload.hash, upload.size, upload.request, upload.file, clock.getAsLong(), next));
            send.accept(player, of(ACK, packet.request(), NONE, next, upload.hash));
        }
    }
    private void download(UUID player, CorePacket packet) throws IOException {
        String hash = packet.text(); Long size = tracks.get(hash);
        if (size == null || registry.snapshot().stream().noneMatch(s -> s.track().equals(hash))) throw new IOException("Track unavailable");
        long offset = packet.value();
        if (offset < 0 || offset >= size || offset % TrackUpload.MAX_CHUNK != 0) throw new IOException("Invalid download offset");
        byte[] bytes = new byte[(int)Math.min(TrackUpload.MAX_CHUNK, size - offset)];
        try (var file = new RandomAccessFile(directory.resolve(hash + ".mp3").toFile(), "r")) {
            file.seek(offset); file.readFully(bytes);
        }
        byte[] chunk = java.nio.ByteBuffer.allocate(bytes.length + 8).putLong(offset).put(bytes).array();
        send.accept(player, new CorePacket(FILE, packet.request(), NONE, size, hash, chunk));
    }
    private void play(UUID player, CorePacket packet, Access access) throws IOException {
        if (!access.publish) throw new IOException("Permission denied: sih.publish");
        var proposed = SpeakerWire.decode(packet.data()); var old = registry.get(proposed.id());
        boolean reserving=packet.kind()==RESERVE;
        if(reserving && !proposed.track().equals("0".repeat(64)))throw new IOException("Invalid reservation track");
        if(packet.kind()==COMMIT) {
            var reservation=reservations.get(proposed.id());
            if(old==null || reservation==null || !reservation.owner.equals(player) || reservation.operation!=packet.value())throw new IOException("Source reservation expired or superseded");
            if(old.timeline().duration()!=proposed.timeline().duration())throw new IOException("Invalid commit duration");
        }
        boolean idle = packet.kind() == LAYOUT && proposed.track().equals("0".repeat(64))
                && !proposed.timeline().playing() && proposed.timeline().offset() == 0;
        boolean pendingLayout=packet.kind()==LAYOUT && old!=null && old.track().equals("0".repeat(64)) && old.track().equals(proposed.track());
        if (!idle && !reserving && !pendingLayout && !tracks.containsKey(proposed.track())) throw new IOException("Track not uploaded");
        if (old != null && !access.administer && !old.owner().equals(player)) throw new IOException("Permission denied: source owner");
        // A head belongs to one source. Never silently replace another owner's source.
        var physical=packet.kind()==COMMIT?old:proposed;
        var overlapping = registry.snapshot().stream().filter(s -> !s.id().equals(proposed.id()) && s.world().equals(physical.world())
                && s.heads().stream().anyMatch(physical.heads()::contains)).toList();
        if (overlapping.stream().anyMatch(s -> !access.administer && !s.owner().equals(player))) throw new IOException("Source position already owned");
        long revision = old == null ? 1 : old.timeline().revision() + 1;
        long now=clock.getAsLong();
        var timeline = (packet.kind() == LAYOUT || packet.kind()==COMMIT) && old != null
                ? old.timeline().settingsChanged()
                : new PlaybackTimeline(proposed.timeline().duration(), reserving?proposed.timeline().offset():0, reserving?Math.clamp(proposed.timeline().anchor(),now-2000,now):now, reserving?proposed.timeline().playing():!idle, proposed.timeline().loop(), revision, revision);
        if (packet.kind() == LAYOUT && (old == null && !idle || old != null && !old.track().equals(proposed.track()))) throw new IOException("Invalid layout update");
        var metadata=packet.kind()==COMMIT?old:proposed;
        var source = new SpeakerRegistry.Source(proposed.id(), old == null ? player : old.owner(), metadata.world(), metadata.heads(), metadata.stereo(),
                proposed.track(), metadata.volume(), metadata.radius(), timeline, proposed.title(), metadata.leftGain(), metadata.rightGain());
        if (!registry.replace(player, access.administer, revision - 1, source)) throw new IOException("Source limit or revision rejected");
        if(reserving) {
            reservations.put(source.id(),new Reservation(player,packet.value()));
            send.accept(player,of(RESERVED,packet.request(),source.id(),timeline.anchor(),""));
        } else if(packet.kind()==COMMIT || packet.kind()==PLAY)reservations.remove(source.id());
        for (var other : overlapping) {
            registry.remove(player, access.administer, other.id(), other.timeline().revision());
            reservations.remove(other.id());
            broadcast(of(REMOVED, 0, other.id(), other.timeline().revision()+1, ""));
        }
        changed(source);
    }
    private void control(UUID player, CorePacket packet, Access access) throws IOException {
        var source = registry.get(packet.id());
        if (!access.publish || source == null || !access.administer && !source.owner().equals(player)) throw new IOException("Permission denied: source owner");
        var old = source.timeline(); long now = clock.getAsLong(); long rev = old.revision() + 1;
        if(packet.text().equals("stop"))reservations.remove(source.id());
        int volume = source.volume(), radius = source.radius();
        PlaybackTimeline timeline = switch (packet.text()) {
            case "pause" -> new PlaybackTimeline(old.duration(), old.positionAt(now), now, false, old.loop(), rev, rev);
            case "resume" -> new PlaybackTimeline(old.duration(), old.positionAt(now), now, true, old.loop(), rev, rev);
            case "stop" -> new PlaybackTimeline(old.duration(), 0, now, false, old.loop(), rev, rev);
            case "seek" -> old.seek(packet.value(), now);
            case "volume" -> { if (packet.value() < 0 || packet.value() > 100) throw new IOException("Invalid volume"); volume = (int)packet.value(); yield old.settingsChanged(); }
            case "radius" -> { if (packet.value() < 1 || packet.value() > 128) throw new IOException("Invalid radius"); radius = (int)packet.value(); yield old.settingsChanged(); }
            case "loop" -> new PlaybackTimeline(old.duration(), old.positionAt(now), now, old.playing(), packet.value() != 0, rev, old.timelineRevision());
            default -> throw new IOException("Invalid control");
        };
        var next = new SpeakerRegistry.Source(source.id(), source.owner(), source.world(), source.heads(), source.stereo(), source.track(), volume, radius, timeline, source.title(), source.leftGain(), source.rightGain());
        if (!registry.replace(player, access.administer, old.revision(), next)) throw new IOException("Source revision rejected");
        changed(next);
    }
    private void remove(UUID player, CorePacket packet, Access access) throws IOException {
        var source = registry.get(packet.id());
        if (!access.publish || source == null || !registry.remove(player, access.administer, source.id(), source.timeline().revision())) throw new IOException("Permission denied: source owner");
        broadcast(of(REMOVED, 0, source.id(), source.timeline().revision()+1, "")); dirty = true;
        reservations.remove(source.id());
    }
    private void changed(SpeakerRegistry.Source source) { broadcast(statePacket(source)); dirty = true; }
    private void state(UUID player, SpeakerRegistry.Source source) { send.accept(player, statePacket(source)); }
    private CorePacket statePacket(SpeakerRegistry.Source source) {
        try { return new CorePacket(STATE, 0, source.id(), clock.getAsLong(), "", SpeakerWire.encode(source)); }
        catch (IOException impossible) { throw new IllegalStateException(impossible); }
    }
    private void broadcast(CorePacket packet) { for (UUID player : peers.keySet()) send.accept(player, packet); }
    public void persist() throws IOException { SpeakerStore.save(snapshot, registry.snapshot(), clock.getAsLong()); dirty = false; }
    @Override public void close() throws IOException {
        closing=true;
        for (UUID player : List.copyOf(uploads.keySet())) cancelUpload(player);
        for(var entry:List.copyOf(reservations.entrySet()))stopReservation(entry.getValue().owner,entry.getKey());
        waiting.clear();
        persist(); peers.clear();
    }
}
