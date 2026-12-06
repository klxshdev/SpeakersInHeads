package dev.klxsh.speakersinheads.protocol;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SihHandshakeTest {
    @Test
    void matchesTheRawBytesSentOverPluginMessaging() {
        var hello = new SihHandshake(1, SihHandshake.HELLO, 0x0102030405060708L);
        byte[] expected = {0, 0, 0, 1, 0, 0, 0, 1, 1, 2, 3, 4, 5, 6, 7, 8};
        assertArrayEquals(expected, hello.encode());
        assertEquals(hello, SihHandshake.decode(expected));
    }

    @Test
    void rejectsTruncatedOversizedAndUnknownMessages() {
        assertThrows(IllegalArgumentException.class, () -> SihHandshake.decode(new byte[15]));
        assertThrows(IllegalArgumentException.class, () -> SihHandshake.decode(new byte[17]));
        byte[] unknown = new SihHandshake(1, 99, 0).encode();
        assertThrows(IllegalArgumentException.class, () -> SihHandshake.decode(unknown));
    }
}
