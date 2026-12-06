package dev.klxsh.speakersinheads.protocol;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Snapshot storage. Capture the list on the server thread, perform I/O in the storage worker. */
public final class SpeakerStore {
    private static final int MAGIC = 0x53494832;
    private SpeakerStore() {}

    public static void save(Path file, List<SpeakerRegistry.Source> sources, long now) throws IOException {
        if (sources.size() > 4096) throw new IOException("Too many sources");
        Files.createDirectories(file.toAbsolutePath().getParent());
        Path temporary = Files.createTempFile(file.toAbsolutePath().getParent(), "speakers-", ".part");
        try {
            try (var out = new DataOutputStream(Files.newOutputStream(temporary))) {
                out.writeInt(MAGIC);
                out.writeInt(sources.size());
                for (var source : sources) {
                    out.writeUTF(source.id().toString()); out.writeUTF(source.owner().toString());
                    out.writeUTF(source.world()); out.writeUTF(source.track());
                    out.writeBoolean(source.stereo()); out.writeInt(source.heads().size());
                    for (var head : source.heads()) { out.writeInt(head.x()); out.writeInt(head.y()); out.writeInt(head.z()); }
                    out.writeInt(source.volume()); out.writeInt(source.radius());
                    var timeline = source.timeline();
                    out.writeLong(timeline.duration()); out.writeLong(timeline.positionAt(now));
                    out.writeBoolean(timeline.playing()); out.writeBoolean(timeline.loop());
                    out.writeLong(timeline.revision()); out.writeLong(timeline.timelineRevision());
                    out.writeUTF(source.title()); out.writeByte(source.leftGain()); out.writeByte(source.rightGain());
                }
            }
            Files.move(temporary, file.toAbsolutePath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }

    public static List<SpeakerRegistry.Source> load(Path file, long now) throws IOException {
        if (!Files.exists(file)) return List.of();
        if (Files.size(file) > 4_000_000) throw new IOException("Speaker snapshot too large");
        try (var in = new DataInputStream(Files.newInputStream(file))) {
            int magic = in.readInt();
            if (magic != MAGIC && magic != 0x53494831) throw new IOException("Unknown speaker snapshot");
            int count = in.readInt();
            if (count < 0 || count > 4096) throw new IOException("Invalid source count");
            List<SpeakerRegistry.Source> sources = new ArrayList<>();
            java.util.Set<UUID> ids = new java.util.HashSet<>();
            for (int i = 0; i < count; i++) {
                UUID id = UUID.fromString(in.readUTF()), owner = UUID.fromString(in.readUTF());
                if (!ids.add(id)) throw new IOException("Duplicate source ID");
                String world = in.readUTF(), track = in.readUTF();
                boolean stereo = in.readBoolean();
                int heads = in.readInt();
                if (heads < 1 || heads > 16) throw new IOException("Invalid head count");
                List<SpeakerRegistry.Position> positions = new ArrayList<>();
                for (int j = 0; j < heads; j++) positions.add(new SpeakerRegistry.Position(in.readInt(), in.readInt(), in.readInt()));
                int volume = in.readInt(), radius = in.readInt();
                var timeline = new PlaybackTimeline(in.readLong(), in.readLong(), now, in.readBoolean(), in.readBoolean(), in.readLong(), in.readLong());
                String title = magic == MAGIC ? in.readUTF() : "Shared MP3";
                int left = magic == MAGIC ? in.readUnsignedByte() : 100, right = magic == MAGIC ? in.readUnsignedByte() : 100;
                sources.add(new SpeakerRegistry.Source(id, owner, world, positions, stereo, track, volume, radius, timeline, title, left, right));
            }
            if (in.read() != -1) throw new IOException("Trailing snapshot data");
            return List.copyOf(sources);
        } catch (IllegalArgumentException malformed) {
            throw new IOException("Invalid speaker snapshot", malformed);
        }
    }
}
