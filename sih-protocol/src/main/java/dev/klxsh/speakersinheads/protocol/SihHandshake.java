package dev.klxsh.speakersinheads.protocol;

import java.nio.ByteBuffer;

public record SihHandshake(int version, int kind, long nonce) {
    public static final String CHANNEL = "speakersinheads:core";
    public static final int VERSION = 1;
    public static final int HELLO = 1;
    public static final int WELCOME = 2;
    public static final int BYTES = Integer.BYTES * 2 + Long.BYTES;

    public byte[] encode() {
        return ByteBuffer.allocate(BYTES).putInt(version).putInt(kind).putLong(nonce).array();
    }

    public static SihHandshake decode(byte[] bytes) {
        if (bytes.length != BYTES) throw new IllegalArgumentException("Invalid handshake length");
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        int version = buffer.getInt();
        int kind = buffer.getInt();
        if (version < 1 || (kind != HELLO && kind != WELCOME))
            throw new IllegalArgumentException("Invalid handshake header");
        return new SihHandshake(version, kind, buffer.getLong());
    }
}
