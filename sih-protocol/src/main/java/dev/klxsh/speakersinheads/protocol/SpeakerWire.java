package dev.klxsh.speakersinheads.protocol;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.UUID;

/** One authoritative source per bounded plugin message. */
public final class SpeakerWire {
    public static final int MAX_BYTES = 4096;
    private static final int VERSION = 2;
    private SpeakerWire() {}

    public static byte[] encode(SpeakerRegistry.Source source) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(VERSION);
            writeUuid(out, source.id());
            writeUuid(out, source.owner());
            out.writeUTF(source.world());
            out.writeUTF(source.track());
            out.writeBoolean(source.stereo());
            out.writeByte(source.heads().size());
            for (var head : source.heads()) {
                out.writeInt(head.x()); out.writeInt(head.y()); out.writeInt(head.z());
            }
            out.writeInt(source.volume()); out.writeInt(source.radius());
            var timeline = source.timeline();
            out.writeLong(timeline.duration()); out.writeLong(timeline.offset()); out.writeLong(timeline.anchor());
            out.writeBoolean(timeline.playing()); out.writeBoolean(timeline.loop());
            out.writeLong(timeline.revision()); out.writeLong(timeline.timelineRevision());
            out.writeUTF(source.title()); out.writeByte(source.leftGain()); out.writeByte(source.rightGain());
        }
        if (bytes.size() > MAX_BYTES) throw new IOException("Source message too large");
        return bytes.toByteArray();
    }

    public static SpeakerRegistry.Source decode(byte[] bytes) throws IOException {
        if (bytes.length > MAX_BYTES) throw new IOException("Source message too large");
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            int version = in.readInt();
            if (version != 1 && version != VERSION) throw new IOException("Unsupported source protocol");
            UUID id = readUuid(in), owner = readUuid(in);
            String world = in.readUTF(), track = in.readUTF();
            boolean stereo = in.readBoolean();
            int count = in.readUnsignedByte();
            if (count < 1 || count > 16) throw new IOException("Invalid source layout");
            var heads = new ArrayList<SpeakerRegistry.Position>(count);
            for (int i = 0; i < count; i++) heads.add(new SpeakerRegistry.Position(in.readInt(), in.readInt(), in.readInt()));
            int volume = in.readInt(), radius = in.readInt();
            var timeline = new PlaybackTimeline(in.readLong(), in.readLong(), in.readLong(),
                    in.readBoolean(), in.readBoolean(), in.readLong(), in.readLong());
            String title = version == 1 ? "Shared MP3" : in.readUTF();
            int left = version == 1 ? 100 : in.readUnsignedByte(), right = version == 1 ? 100 : in.readUnsignedByte();
            if (in.read() != -1) throw new IOException("Trailing source bytes");
            return new SpeakerRegistry.Source(id, owner, world, heads, stereo, track, volume, radius, timeline, title, left, right);
        } catch (IllegalArgumentException malformed) {
            throw new IOException("Invalid source message", malformed);
        }
    }

    private static void writeUuid(DataOutputStream out, UUID id) throws IOException {
        out.writeLong(id.getMostSignificantBits()); out.writeLong(id.getLeastSignificantBits());
    }

    private static UUID readUuid(DataInputStream in) throws IOException {
        return new UUID(in.readLong(), in.readLong());
    }
}
