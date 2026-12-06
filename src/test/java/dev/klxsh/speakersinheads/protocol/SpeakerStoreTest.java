package dev.klxsh.speakersinheads.protocol;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SpeakerStoreTest {
    @TempDir Path root;
    @Test void rebasesMonotonicAnchorsAcrossRestartWithoutLosingPosition() throws Exception {
        var source = new SpeakerRegistry.Source(UUID.randomUUID(), UUID.randomUUID(), "minecraft:overworld",
                List.of(new SpeakerRegistry.Position(0,64,0)), false, "b".repeat(64), 75, 48,
                new PlaybackTimeline(60_000, 2_000, 1_000, true, true, 4, 3));
        Path file = root.resolve("speakers.bin");
        SpeakerStore.save(file, List.of(source), 5_000);
        var loaded = SpeakerStore.load(file, 100).getFirst();
        assertEquals(6_000, loaded.timeline().positionAt(100));
        assertEquals(6_500, loaded.timeline().positionAt(600));
        assertEquals(source.owner(), loaded.owner());
        assertEquals(source.timeline().timelineRevision(), loaded.timeline().timelineRevision());
    }
}
