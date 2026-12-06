package dev.klxsh.speakersinheads.protocol;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SpeakerWireTest {
    @Test void preservesStereoChannelsAndRejectsTruncationOrTrailingData() throws Exception {
        var source = new SpeakerRegistry.Source(UUID.randomUUID(), UUID.randomUUID(), "minecraft:overworld",
                List.of(new SpeakerRegistry.Position(4,64,0), new SpeakerRegistry.Position(0,64,0)),
                true, "c".repeat(64), 75, 96, new PlaybackTimeline(60_000, 10_000, 123, true, true, 5, 3));
        byte[] bytes = SpeakerWire.encode(source);
        assertEquals(source, SpeakerWire.decode(bytes));
        for (int length = 0; length < bytes.length; length++) {
            byte[] truncated = Arrays.copyOf(bytes, length);
            assertThrows(IOException.class, () -> SpeakerWire.decode(truncated));
        }
        assertThrows(IOException.class, () -> SpeakerWire.decode(Arrays.copyOf(bytes, bytes.length + 1)));
        assertThrows(IOException.class, () -> SpeakerWire.decode(new byte[SpeakerWire.MAX_BYTES + 1]));
    }
}
