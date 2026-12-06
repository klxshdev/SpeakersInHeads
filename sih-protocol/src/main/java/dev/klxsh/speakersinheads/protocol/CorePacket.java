package dev.klxsh.speakersinheads.protocol;

import java.io.*;
import java.util.UUID;

/** Fixed, bounded envelope. Request IDs scope replies to a connection operation. */
public record CorePacket(int kind, long request, UUID id, long value, String text, byte[] data) {
    public static final String CHANNEL = "speakersinheads:native";
    public static final int MAX_BYTES = 20_000;
    public static final UUID NONE = new UUID(0, 0);
    public static final int TIME=1, SNAPSHOT=2, STATE=3, REMOVED=4, PLAY=5, CONTROL=6,
            OFFER=7, NEED=8, CHUNK=9, ACK=10, READY=11, GET=12, FILE=13, ERROR=14, LAYOUT=15, CANCEL=16,
            RESERVE=17, RESERVED=18, COMMIT=19, WAIT=20;
    public CorePacket {
        if (kind < 1 || kind > 20 || id == null || text == null || text.length() > 256 || data == null
                || data.length > TrackUpload.MAX_CHUNK + 8) throw new IllegalArgumentException("Invalid native packet");
        data = data.clone();
    }
    @Override public byte[] data() { return data.clone(); }
    public static CorePacket of(int kind, long request, UUID id, long value, String text) {
        return new CorePacket(kind, request, id, value, text, new byte[0]);
    }
    public byte[] encode() {
        try {
            var bytes = new ByteArrayOutputStream(); var out = new DataOutputStream(bytes);
            out.writeByte(1); out.writeByte(kind); out.writeLong(request);
            out.writeLong(id.getMostSignificantBits()); out.writeLong(id.getLeastSignificantBits());
            out.writeLong(value); out.writeUTF(text); out.writeInt(data.length); out.write(data);
            return bytes.toByteArray();
        } catch (IOException impossible) { throw new AssertionError(impossible); }
    }
    public static CorePacket decode(byte[] bytes) {
        if (bytes.length > MAX_BYTES) throw new IllegalArgumentException("Native packet too large");
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readUnsignedByte() != 1) throw new IOException("Native protocol version");
            int kind = in.readUnsignedByte(); long request = in.readLong();
            UUID id = new UUID(in.readLong(), in.readLong()); long value = in.readLong(); String text = in.readUTF();
            int size = in.readInt();
            if (size < 0 || size > TrackUpload.MAX_CHUNK + 8 || size != in.available()) throw new IOException("Native packet length");
            return new CorePacket(kind, request, id, value, text, in.readNBytes(size));
        } catch (IOException failure) { throw new IllegalArgumentException("Malformed native packet", failure); }
    }
}
